package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/**
 * P2b：汇总卡的**公开读写面** {@code /api/v1/agent/summaries}。
 *
 * <p>与既有代理面同一身份口径：只走 {@code ApiTokenFilter}（登录 Bearer），userId 只从
 * {@link UserContext} 取，请求体里的 {@code user_id} / {@code summary} / {@code action_items}
 * 一律 400——**产物内容只从 B 的已完成会话快照读取**（{@link AgentProxyClient#get} 后经
 * {@link AgentSessionView} 白名单重建），不信任前端。
 *
 * <p>端点（本卡新增，不改任何既有端点）：
 * <ul>
 *   <li>{@code POST /api/v1/agent/summaries} body {@code {session_id, title?}} → 201 详情；</li>
 *   <li>{@code GET /api/v1/agent/summaries?limit=20} → {@code {items:[...]}}（软删不返回）；</li>
 *   <li>{@code GET /api/v1/agent/summaries/{id}} → 详情（非本人/已删/不存在 → 404）；</li>
 *   <li>{@code DELETE /api/v1/agent/summaries/{id}} → {@code {deleted:true}}（软删，不物理删）。</li>
 * </ul>
 *
 * <p>保存**不占 Agent 额度、不写 task/task_result、不自动写回待办**；候选行动项的
 * {@code confirmation} 落库前由 {@link AgentSummaryCardStore} 强制为 {@code pending}。
 * 合并结果没有 {@code session_id} → 400 {@code SUMMARY_MERGE_UNSUPPORTED} + 明确提示。
 * 四个端点全部 {@code Cache-Control: no-store}（用户数据不进缓存）。
 */
@RestController
@RequestMapping("/api/v1/agent/summaries")
public class AgentSummaryCardController {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryCardController.class);

    /** 请求体上限（与代理面同口径 8KB）；超限 400，不进业务解析。 */
    static final long MAX_BODY_BYTES = 8192L;

    private final AgentProxyClient proxy;
    private final AgentSummaryCardStore store;

    public AgentSummaryCardController(AgentProxyClient proxy, AgentSummaryCardStore store) {
        this.proxy = proxy;
        this.store = store;
    }

    /* ---------------- 保存 ---------------- */

    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) JsonNode body,
                                    HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        CreateInput input = validateCreate(body);

        /* 只读自己会话：B 按 user_id 过滤，跨用户/不存在 → 404（沿用代理面固定文案）。 */
        AgentSessionView session = proxy.get(userId, input.sessionId());
        if (!AgentSessionContract.STATUS_SUCCEEDED.equals(session.status())) {
            log.info("保存汇总卡被拒：user={} session={} 状态={}（只收 succeeded）",
                    userId, input.sessionId(), session.status());
            throw new ApiException(409, AgentSummaryCardContract.CODE_SESSION_NOT_SUCCEEDED,
                    AgentSummaryCardContract.MSG_SESSION_NOT_SUCCEEDED);
        }
        AgentSessionView.Artifact artifact = session.artifact();
        if (artifact == null) {
            throw empty();
        }

        List<AgentSessionView.ActionItem> items = artifact.actionItems() == null
                ? List.of() : List.copyOf(artifact.actionItems());
        List<AgentSessionView.Source> sources = clipSources(artifact.sources());
        List<String> notes = cleanNotes(artifact.notes());
        String summary = cleanSummary(artifact.summary());
        if (summary.isEmpty() && items.isEmpty() && sources.isEmpty() && notes.isEmpty()) {
            throw empty();
        }
        String title = input.title().isEmpty()
                ? AgentSummaryCardContract.deriveTitle(summary)
                : input.title();

        AgentSummaryCardView card = store.create(new AgentSummaryCardStore.Draft(
                userId, title, summary, items, sources, notes));
        log.info("汇总卡已保存：user={} session={} card={} items={} sources={}",
                userId, input.sessionId(), card.id(), items.size(), sources.size());
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(card);
    }

    /* ---------------- 列表 / 详情 / 软删 ---------------- */

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(name = "limit", required = false) String limit) {
        long userId = UserContext.current();
        int parsed = parseLimit(limit);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(store.list(userId, parsed));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> get(@PathVariable("id") String id) {
        long userId = UserContext.current();
        long cardId = parseCardId(id);
        AgentSummaryCardView card = store.find(userId, cardId).orElseThrow(this::notFound);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(card);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable("id") String id) {
        long userId = UserContext.current();
        long cardId = parseCardId(id);
        if (!store.softDelete(userId, cardId)) {
            throw notFound();
        }
        log.info("汇总卡已软删：user={} card={}", userId, cardId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new AgentSummaryCardView.Deleted(true));
    }

    /* ---------------- 输入校验 ---------------- */

    /** 校验后的入参：{@code title} 已归一化（空 = 保存时由 summary 生成）。 */
    private record CreateInput(String sessionId, String title) {
    }

    /**
     * 请求体白名单：只认 {@code session_id} + 可选 {@code title}。
     *
     * <p>顺序（写死，测试按此断言）：
     * ① 非对象/未知键 → 400 INVALID_PARAM（前端传 summary/action_items 在这里被拒）；
     * ② title 类型/长度 → 400；
     * ③ 缺 {@code session_id}（合并结果就是这样）→ 400 SUMMARY_MERGE_UNSUPPORTED + 明确提示；
     * ④ session_id 形状不符 → 404 SESSION_NOT_FOUND（按「不存在」处理，不把野串转发给 B）。
     */
    private CreateInput validateCreate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSummaryCardContract.CREATE_INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        JsonNode titleNode = body.get("title");
        if (titleNode != null && !titleNode.isNull() && !titleNode.isTextual()) {
            throw invalid("title 必须是字符串");
        }
        String title = AgentSummaryCardContract.normalizeTitle(
                titleNode == null || titleNode.isNull() ? null : titleNode.asText());
        if (title.length() > AgentSummaryCardContract.MAX_TITLE_CHARS) {
            log.info("保存汇总卡被拒：title 超长（{} 字符）", title.length());
            throw new ApiException(400, AgentSummaryCardContract.CODE_INVALID_PARAM,
                    "标题最多 " + AgentSummaryCardContract.MAX_TITLE_CHARS + " 个字符");
        }

        JsonNode sessionNode = body.get("session_id");
        if (sessionNode == null || sessionNode.isNull()) {
            throw new ApiException(400, AgentSummaryCardContract.CODE_MERGE_UNSUPPORTED,
                    AgentSummaryCardContract.MSG_MERGE_UNSUPPORTED);
        }
        if (!sessionNode.isTextual()) {
            throw invalid("session_id 必须是字符串");
        }
        String sessionId = sessionNode.asText().trim().toLowerCase(Locale.ROOT);
        if (!sessionId.matches(AgentSummaryCardContract.SESSION_ID_PATTERN)) {
            throw sessionNotFound();
        }
        return new CreateInput(sessionId, title);
    }

    /** limit 默认/上限同回答历史（20）；越界或非正整数 → 400。 */
    private int parseLimit(String limit) {
        String text = limit == null ? "" : limit.trim();
        if (text.isEmpty()) {
            return AgentSummaryCardContract.MAX_LIST_LIMIT;
        }
        if (!text.matches("\\d{1,3}")) {
            throw invalid("limit 必须是正整数");
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw invalid("limit 必须是正整数");
        }
        if (value < 1 || value > AgentSummaryCardContract.MAX_LIST_LIMIT) {
            throw invalid("limit 必须在 1.." + AgentSummaryCardContract.MAX_LIST_LIMIT + " 之间");
        }
        return value;
    }

    /** 形状不符按「不存在」处理（不打 400，避免暴露内部 id 规则）。 */
    private long parseCardId(String id) {
        String text = id == null ? "" : id.trim();
        if (!text.matches("\\d{1,18}")) {
            throw notFound();
        }
        long value = Long.parseLong(text);
        if (value <= 0) {
            throw notFound();
        }
        return value;
    }

    /* ---------------- 白名单裁剪 ---------------- */

    private static String cleanSummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return "";
        }
        return AgentSummaryCardContract.clip(summary.trim(), AgentSummaryCardContract.MAX_SUMMARY_CHARS);
    }

    private static List<String> cleanNotes(List<String> notes) {
        if (notes == null || notes.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String note : notes) {
            if (note != null && !note.isBlank()) {
                out.add(AgentSummaryCardContract.clip(note.trim(),
                        AgentSummaryCardContract.MAX_NOTE_CHARS));
            }
        }
        return List.copyOf(out);
    }

    /** 来源最多 12 条（与代理视图一致）；保序、只留结构和白名单字段。 */
    private static List<AgentSessionView.Source> clipSources(List<AgentSessionView.Source> sources) {
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        return List.copyOf(sources.subList(0,
                Math.min(sources.size(), AgentSummaryCardContract.MAX_SOURCES)));
    }

    /* ---------------- 响应装配 / 工具 ---------------- */

    private ApiException empty() {
        return new ApiException(409, AgentSummaryCardContract.CODE_EMPTY,
                AgentSummaryCardContract.MSG_EMPTY);
    }

    private ApiException notFound() {
        return new ApiException(404, AgentSummaryCardContract.CODE_NOT_FOUND,
                AgentSummaryCardContract.MSG_NOT_FOUND);
    }

    private ApiException sessionNotFound() {
        return new ApiException(404, AgentSessionContract.CODE_SESSION_NOT_FOUND,
                AgentSessionContract.MSG_SESSION_NOT_FOUND);
    }

    /** 400 INVALID_PARAM：对外固定文案，具体原因只进日志（截断）。 */
    private ApiException invalid(String reason) {
        log.info("汇总卡请求不合法：{}", reason);
        return new ApiException(400, AgentSummaryCardContract.CODE_INVALID_PARAM,
                AgentSummaryCardContract.MSG_INVALID_PARAM);
    }

    private void ensureBodySize(HttpServletRequest request) {
        if (request != null && request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw invalid("请求体超过 8KB 上限");
        }
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}