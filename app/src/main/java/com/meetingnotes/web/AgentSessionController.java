package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.QuotaGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * P6-C2（t3）：Agent 页的**公开代理面** {@code /api/v1/agent/sessions}（契约 §3.3）。
 *
 * <p>浏览器只认 A：三个端点全部走既有 {@code ApiTokenFilter}（{@code /api/v1/**} 默认 Bearer，
 * 本卡**不加任何豁免**），身份只从 {@link UserContext}（登录令牌）取，请求体里的身份字段一律拒绝。
 * B（insight-agent）继续只绑内网，由 {@link AgentProxyClient} 用服务间令牌转发。
 *
 * <p>端点与状态码（冻结）：
 * <ul>
 *   <li>{@code POST /api/v1/agent/sessions} —— 新会话 / 进行中 202；已存在终态 200（{@code reused=true}）；</li>
 *   <li>{@code GET /api/v1/agent/sessions/{id}} —— 200；跨用户 404（归属由 B 按 user_id 过滤）；</li>
 *   <li>{@code POST /api/v1/agent/sessions/{id}/retry} —— 202（新 {@code session_id}，{@code attempt+1}）。</li>
 * </ul>
 *
 * <p>就近失败（A 有库，能及早拦的都在这一跳拦掉，契约 §2 预检顺序）：
 * 输入白名单 → 材料归属/未软删 → 材料 {@code DONE} → 免费额度 {@code remaining >= 1} → 代理可用性。
 * 额度口径与页面展示**同源**：都取 {@link QuotaGuard#status} 的 {@code agent_calls_month}
 * （即 {@code GET /api/v1/quota} 的同一个数字），避免「页面显示还剩额度而调用被拒」。
 *
 * <p>响应：{@code AgentSessionView}（B 白名单重建 + {@code message}）再填**实时** {@code quota}；
 * 三个端点都带 {@code Cache-Control: no-store}（会话数据不进任何缓存）。
 * 429 {@code AGENT_BUSY} 额外带标准 {@code Retry-After} 头（B 透传的秒数；本仓 429 一律带该头的既有纪律）。
 */
@RestController
@RequestMapping("/api/v1/agent/sessions")
public class AgentSessionController {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionController.class);

    /** 请求体上限（契约 §3.3：POST ≤8KB）；超限直接 400，不进 JSON 解析。 */
    static final long MAX_BODY_BYTES = 8192L;

    /** 材料预检：一次查询拿归属 + 状态（软删的当作不存在，不泄露存在性）。 */
    static final String SELECT_TASK = "SELECT user_id, status FROM task WHERE id = ? AND deleted_at IS NULL";

    /** 会话 id 形状（B 生成 32 位 hex）；形状不符按「不存在」处理，不把野串转发给 B。 */
    static final String SESSION_ID_PATTERN = "^[0-9a-fA-F]{32}$";

    static final String RETRY_AFTER_HEADER = "Retry-After";

    private final AgentProxyClient proxy;
    private final QuotaGuard quotaGuard;
    private final JdbcTemplate jdbc;

    public AgentSessionController(AgentProxyClient proxy, QuotaGuard quotaGuard, JdbcTemplate jdbc) {
        this.proxy = proxy;
        this.quotaGuard = quotaGuard;
        this.jdbc = jdbc;
    }

    /** 发起会话（幂等由 B 判定）。 */
    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        ValidatedInput input = validate(body);
        /* P3a：集合形态先解析成 material_ids，再走 P0 多选同一条路径（≤5 条、全部 DONE）。 */
        List<Long> materialIds = null;
        if (input.collection()) {
            materialIds = resolveCollection(input.collectionId(), userId);
            requireOwnedDone(materialIds, userId);
        } else if (input.multi()) {
            materialIds = input.materialIds();
            requireOwnedDone(materialIds, userId);
        } else {
            OwnedTask task = ownedTask(input.taskId(), userId);
            if (!AgentSessionContract.TASK_STATUS_DONE.equals(task.status())) {
                log.info("agent session 被拒：user={} task={} 未完成（status={}）",
                        userId, input.taskId(), task.status());
                throw new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                        AgentSessionContract.MSG_TASK_NOT_DONE);
            }
        }
        AgentSessionView.Quota quota = quotaOf(userId);
        ensureQuota(quota);
        try {
            AgentSessionView view = (materialIds != null
                    ? proxy.createMulti(userId, materialIds, input.question())
                    : proxy.create(userId, input.taskId(), input.goal())).withQuota(quota);
            return respond(view, createStatus(view));
        } catch (AgentProxyClient.BusyException e) {
            return busy(e);
        }
    }

    /** 轮询/读取：{@code session_id} 必须属于当前用户（跨用户由 B 过滤成 404）。 */
    @GetMapping("/{sessionId}")
    public ResponseEntity<?> get(@PathVariable String sessionId) {
        long userId = UserContext.current();
        String id = requireSessionId(sessionId);
        AgentSessionView.Quota quota = quotaOf(userId);
        return respond(proxy.get(userId, id).withQuota(quota), 200);
    }

    /**
     * P1a 回答历史：登录用户隔离由 B 按 {@code user_id} 完成；A 只解析 limit 并白名单重建。
     *
     * <p>只读，不检查额度（看历史不是一次新的 Agent 调用）。
     */
    @GetMapping
    public ResponseEntity<?> list(@RequestParam(name = "limit", required = false) String limit) {
        long userId = UserContext.current();
        int parsed = parseLimit(limit);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(proxy.list(userId, parsed));
    }

    /**
     * P1a 合并两条回答：A 只做**结构性**校验（恰好两条、形状合法、不同、可选问题），
     * 归属与 {@code succeeded} 状态由 B 判定（A 不存会话，不能越权猜）。
     *
     * <p>合并是确定性只读操作：不占额度、不建会话、不写回待办。
     */
    @PostMapping("/merge")
    public ResponseEntity<?> merge(@RequestBody(required = false) JsonNode body,
                                   HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        MergeInput input = validateMerge(body);
        try {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(proxy.merge(userId, input.sessionIds(), input.question()));
        } catch (AgentProxyClient.BusyException e) {
            return busy(e);
        }
    }

    /** 重试：仅 {@code status=failed}（B 判定）；重试前**重新**预检额度（§5.4，失败不退额度）。 */
    @PostMapping("/{sessionId}/retry")
    public ResponseEntity<?> retry(@PathVariable String sessionId) {
        long userId = UserContext.current();
        String id = requireSessionId(sessionId);
        AgentSessionView.Quota quota = quotaOf(userId);
        ensureQuota(quota);
        try {
            return respond(proxy.retry(userId, id).withQuota(quota), 202);
        } catch (AgentProxyClient.BusyException e) {
            return busy(e);
        }
    }

    /* ---------------- 预检：输入 ---------------- */

    /** 校验后的入参：单材料（taskId+goal）、多选（materialIds+question）或集合（collectionId+question），三选一。 */
    private record ValidatedInput(Long taskId, List<Long> materialIds, Long collectionId,
                                  String question, String goal) {

        boolean multi() {
            return materialIds != null;
        }

        boolean collection() {
            return collectionId != null;
        }
    }

    /** P1a 合并入参：恰好两条会话 id（已小写）+ 可选问题（空白按未传）。 */
    private record MergeInput(List<String> sessionIds, String question) {
    }

    private int parseLimit(String limit) {
        String text = limit == null ? "" : limit.trim();
        if (text.isEmpty()) {
            return AgentSessionContract.MAX_HISTORY_LIMIT;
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
        if (value < 1 || value > AgentSessionContract.MAX_HISTORY_LIMIT) {
            throw invalid("limit 必须在 1.." + AgentSessionContract.MAX_HISTORY_LIMIT + " 之间");
        }
        return value;
    }

    /**
     * P1a 合并请求体白名单：只认 {@code session_ids} + 可选的 {@code question}。
     * 出现其它键（含 {@code user_id}）、不是恰好两条、同一条、形状不符 → 400。
     */
    private MergeInput validateMerge(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSessionContract.MERGE_INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        List<String> sessionIds = parseMergeSessionIds(body.get("session_ids"));
        String question = null;
        JsonNode questionNode = body.get("question");
        if (questionNode != null && !questionNode.isNull()) {
            if (!questionNode.isTextual()) {
                throw invalid("question 必须是字符串");
            }
            String text = questionNode.asText().trim();
            if (!text.isEmpty()) {
                if (text.length() > AgentSessionContract.MAX_QUESTION_CHARS) {
                    throw invalid("question 超过 " + AgentSessionContract.MAX_QUESTION_CHARS + " 字符");
                }
                question = text;
            }
        }
        return new MergeInput(sessionIds, question);
    }

    private List<String> parseMergeSessionIds(JsonNode node) {
        if (node == null || !node.isArray()
                || node.size() != AgentSessionContract.MERGE_SESSIONS) {
            throw invalid("session_ids 必须恰好 " + AgentSessionContract.MERGE_SESSIONS + " 条");
        }
        List<String> ids = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw invalid("session_ids 的每一项必须是会话 id");
            }
            String id = item.asText().trim().toLowerCase(Locale.ROOT);
            if (!id.matches(SESSION_ID_PATTERN)) {
                throw invalid("session_ids 的每一项必须是 32 位会话 id");
            }
            if (ids.contains(id)) {
                throw invalid("session_ids 不能是同一条会话");
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    /**
     * 请求体白名单校验：单材料只认 {@code task_id} + {@code goal}；多选只认
     * {@code material_ids} + {@code question}（+ 可省略的 {@code goal=ask}）；集合只认
     * {@code collection_id} + {@code question}（+ 可省略的 {@code goal=ask}）。三种形态混用 → 400。
     * 出现任何其它键（含 {@code user_id}）→ 400。
     */
    private ValidatedInput validate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!AgentSessionContract.ALLOWED_INPUT_KEYS.contains(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        boolean hasTask = body.has("task_id");
        boolean hasMaterials = body.has("material_ids");
        boolean hasCollection = body.has("collection_id");
        int modes = (hasTask ? 1 : 0) + (hasMaterials ? 1 : 0) + (hasCollection ? 1 : 0);
        if (modes > 1) {
            throw invalid("task_id、material_ids、collection_id 只能三选一");
        }
        if (hasCollection) {
            return validateCollection(body);
        }
        if (hasMaterials) {
            return validateMulti(body);
        }
        if (body.has("question")) {
            throw invalid("单材料模式不接受 question");
        }
        long taskId = parseTaskId(body.get("task_id"));
        String goal = parseGoal(body.get("goal"));
        return new ValidatedInput(taskId, null, null, null, goal);
    }

    /** 多选形态：material_ids（1..5、去重、正整数）+ question（非空、≤500）+ goal 固定 ask。 */
    private ValidatedInput validateMulti(JsonNode body) {
        List<Long> materialIds = parseMaterialIds(body.get("material_ids"));
        String question = parseQuestion(body.get("question"));
        JsonNode goalNode = body.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            String goal = goalNode.isTextual() ? goalNode.asText().trim() : "";
            if (!AgentSessionContract.GOAL_ASK.equals(goal)) {
                throw invalid("多选模式的 goal 只支持 ask");
            }
        }
        return new ValidatedInput(null, materialIds, null, question, AgentSessionContract.GOAL_ASK);
    }

    /**
     * P3a 集合形态：{@code collection_id}（正整数）+ {@code question}（非空、≤500）+ goal 固定 ask。
     * 成员解析放在 {@link #resolveCollection}（先归属 404、再空集合 409）。
     */
    private ValidatedInput validateCollection(JsonNode body) {
        long collectionId = parseCollectionId(body.get("collection_id"));
        String question = parseQuestion(body.get("question"));
        JsonNode goalNode = body.get("goal");
        if (goalNode != null && !goalNode.isNull()) {
            String goal = goalNode.isTextual() ? goalNode.asText().trim() : "";
            if (!AgentSessionContract.GOAL_ASK.equals(goal)) {
                throw invalid("集合模式的 goal 只支持 ask");
            }
        }
        return new ValidatedInput(null, null, collectionId, question, AgentSessionContract.GOAL_ASK);
    }

    private long parseCollectionId(JsonNode node) {
        if (node == null || node.isNull()) {
            throw invalid("collection_id 缺失");
        }
        long value;
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            value = node.asLong();
        } else if (node.isTextual() && node.asText().trim().matches("\\d{1,18}")) {
            value = Long.parseLong(node.asText().trim());
        } else {
            throw invalid("collection_id 必须是正整数");
        }
        if (value <= 0) {
            throw invalid("collection_id 必须是正整数");
        }
        return value;
    }

    private List<Long> parseMaterialIds(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw invalid("material_ids 必须是数组");
        }
        if (node.size() < 1 || node.size() > AgentSessionContract.MAX_MATERIALS) {
            throw invalid("material_ids 必须为 1.." + AgentSessionContract.MAX_MATERIALS + " 条");
        }
        List<Long> ids = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            long value;
            if (item != null && item.isIntegralNumber() && item.canConvertToLong()) {
                value = item.asLong();
            } else if (item != null && item.isTextual()
                    && item.asText().trim().matches("\\d{1,18}")) {
                value = Long.parseLong(item.asText().trim());
            } else {
                throw invalid("material_ids 的每一项必须是正整数");
            }
            if (value <= 0) {
                throw invalid("material_ids 的每一项必须是正整数");
            }
            if (ids.contains(value)) {
                throw invalid("material_ids 不能重复");
            }
            ids.add(value);
        }
        return List.copyOf(ids);
    }

    private String parseQuestion(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw invalid("question 缺失");
        }
        String question = node.asText().trim();
        if (question.isEmpty()) {
            throw invalid("question 不能为空");
        }
        if (question.length() > AgentSessionContract.MAX_QUESTION_CHARS) {
            throw invalid("question 超过 " + AgentSessionContract.MAX_QUESTION_CHARS + " 字符");
        }
        return question;
    }

    private long parseTaskId(JsonNode node) {
        if (node == null || node.isNull()) {
            throw invalid("task_id 缺失");
        }
        long value;
        if (node.isIntegralNumber() && node.canConvertToLong()) {
            value = node.asLong();
        } else if (node.isTextual() && node.asText().trim().matches("\\d{1,18}")) {
            value = Long.parseLong(node.asText().trim());
        } else {
            throw invalid("task_id 必须是正整数");
        }
        if (value <= 0) {
            throw invalid("task_id 必须是正整数");
        }
        return value;
    }

    private String parseGoal(JsonNode node) {
        String goal = node != null && node.isTextual() ? node.asText().trim() : "";
        if (goal.isEmpty()) {
            throw invalid("goal 缺失");
        }
        if (!AgentSessionContract.GOALS.contains(goal)) {
            log.info("agent session 被拒：goal 不在白名单（{}）", abbreviate(goal));
            throw new ApiException(400, AgentSessionContract.CODE_UNSUPPORTED_GOAL,
                    AgentSessionContract.MSG_UNSUPPORTED_GOAL);
        }
        return goal;
    }

    /**
     * 请求体超限（契约 §3.3 冻结 8KB）。诚实声明：Spring 已在进入方法前用消息转换器解析了 body，
     * 这里拦的是「超过 8KB 的请求」而不是内存分配；容器自身的 maxPostSize 仍是更外层的兜底。
     */
    private void ensureBodySize(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw invalid("请求体超过 8KB 上限");
        }
    }

    /* ---------------- 预检：材料归属与状态 ---------------- */

    private record OwnedTask(long userId, String status) {
    }

    /** 材料必须存在、未软删、属于当前用户；否则 404（不泄露他人材料是否存在）。 */
    private OwnedTask ownedTask(long taskId, long userId) {
        List<OwnedTask> rows = jdbc.query(SELECT_TASK,
                (rs, index) -> new OwnedTask(rs.getLong("user_id"), rs.getString("status")), taskId);
        if (rows.isEmpty() || rows.get(0).userId() != userId) {
            log.info("agent session 被拒：user={} task={} 不存在或不属于该用户", userId, taskId);
            throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                    AgentSessionContract.MSG_TASK_NOT_FOUND);
        }
        return rows.get(0);
    }

    /**
     * P0 多选预检：1..5 条**全部**存在、未软删、属于当前用户（任一不满足 → 404，不泄露存在性），
     * 且全部 {@code DONE}（任一未完成 → 409，口径与单材料一致）。
     *
     * <p>一次 {@code IN (...)} 查询拿齐，避免 N 次往返；参数全部走占位符（id 是 Long，但纪律不变）。
     */
    private void requireOwnedDone(List<Long> materialIds, long userId) {
        String placeholders = String.join(",", Collections.nCopies(materialIds.size(), "?"));
        Map<Long, OwnedTask> found = new HashMap<>();
        List<Object[]> rows = jdbc.query(
                "SELECT id, user_id, status FROM task WHERE id IN (" + placeholders + ")"
                        + " AND deleted_at IS NULL",
                (rs, index) -> new Object[]{
                        rs.getLong("id"), rs.getLong("user_id"), rs.getString("status")},
                materialIds.toArray());
        for (Object[] row : rows) {
            found.put((Long) row[0], new OwnedTask((Long) row[1], (String) row[2]));
        }
        for (Long id : materialIds) {
            OwnedTask task = found.get(id);
            if (task == null || task.userId() != userId) {
                log.info("agent session 被拒：user={} 多选材料 {} 不存在或不属于该用户", userId, id);
                throw new ApiException(404, AgentSessionContract.CODE_TASK_NOT_FOUND,
                        AgentSessionContract.MSG_TASK_NOT_FOUND);
            }
            if (!AgentSessionContract.TASK_STATUS_DONE.equals(task.status())) {
                log.info("agent session 被拒：user={} 多选材料 {} 未完成（status={}）",
                        userId, id, task.status());
                throw new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                        AgentSessionContract.MSG_TASK_NOT_DONE);
            }
        }
    }

    /* ---------------- 预检：笔记集成员解析（P3a） ---------------- */

    /**
     * 集合 → material_ids：先判归属（不存在/非本人/已软删 → 404，不泄露存在性），
     * 再取集合内**最近加入的 5 条仍 DONE 且未软删**的材料（与多选上限同口径）。
     * 集合存在但当前没有可用成员 → 409 {@code COLLECTION_EMPTY}（不是 404：用户确实有这个集合）。
     */
    private List<Long> resolveCollection(long collectionId, long userId) {
        if (!CollectionStore.owned(jdbc, userId, collectionId)) {
            log.info("agent session 被拒：user={} collection={} 不存在或不属于该用户", userId, collectionId);
            throw new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                    CollectionContract.MSG_COLLECTION_NOT_FOUND);
        }
        List<Long> ids = CollectionStore.recentDoneTaskIds(
                jdbc, userId, collectionId, CollectionContract.AGENT_MATERIALS);
        if (ids.isEmpty()) {
            log.info("agent session 被拒：user={} collection={} 没有可用 DONE 材料", userId, collectionId);
            throw new ApiException(409, CollectionContract.CODE_COLLECTION_EMPTY,
                    CollectionContract.MSG_COLLECTION_EMPTY);
        }
        return List.copyOf(ids);
    }

    /* ---------------- 预检：额度（与 /api/v1/quota 同源） ---------------- */

    private AgentSessionView.Quota quotaOf(long userId) {
        QuotaGuard.AgentMeter meter = quotaGuard.status(userId).agentCallsMonth();
        return new AgentSessionView.Quota(meter.used(), meter.limit(), meter.remaining());
    }

    /** 上限为 null（ADMIN/byok/subscription/配置≤0）= 不限；否则 {@code remaining >= 1} 才放行。 */
    private void ensureQuota(AgentSessionView.Quota quota) {
        if (quota.remaining() != null && quota.remaining() < 1L) {
            log.info("agent session 被拒：额度已用尽（used={} limit={}）", quota.used(), quota.limit());
            throw new ApiException(429, AgentSessionContract.CODE_AGENT_QUOTA_EXCEEDED,
                    AgentSessionContract.quotaMessage(quota.limit()));
        }
    }

    /* ---------------- 响应装配 ---------------- */

    /** 新会话 / 进行中 → 202；复用且已终态 → 200（契约 §3.3）。 */
    private static int createStatus(AgentSessionView view) {
        boolean terminal = AgentSessionContract.STATUS_SUCCEEDED.equals(view.status())
                || AgentSessionContract.STATUS_FAILED.equals(view.status());
        return Boolean.TRUE.equals(view.reused()) && terminal ? 200 : 202;
    }

    /** 会话 id 形状校验：不符按「不存在」处理（不当成 400，也不把野串转发给 B）。 */
    private String requireSessionId(String sessionId) {
        String id = sessionId == null ? "" : sessionId.trim();
        if (!id.matches(SESSION_ID_PATTERN)) {
            throw new ApiException(404, AgentSessionContract.CODE_SESSION_NOT_FOUND,
                    AgentSessionContract.MSG_SESSION_NOT_FOUND);
        }
        return id.toLowerCase(Locale.ROOT);
    }

    private ResponseEntity<AgentSessionView> respond(AgentSessionView view, int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(view);
    }

    /** 429 AGENT_BUSY：body 仍是统一 {@code {code,message}}，等待秒数走标准 {@code Retry-After} 头。 */
    private ResponseEntity<ErrorResponse> busy(AgentProxyClient.BusyException e) {
        return ResponseEntity.status(429)
                .header(RETRY_AFTER_HEADER, String.valueOf(e.retryAfterSeconds()))
                .cacheControl(CacheControl.noStore())
                .body(new ErrorResponse(e.getCode(), e.getMessage()));
    }

    /* ---------------- 工具 ---------------- */

    /** 400 INVALID_PARAM：对外固定文案，具体原因只进日志（截断，不反射用户输入全文）。 */
    private ApiException invalid(String reason) {
        log.info("agent session 请求不合法：{}", reason);
        return new ApiException(400, AgentSessionContract.CODE_INVALID_PARAM,
                AgentSessionContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}