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

import java.util.List;
import java.util.Locale;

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
 * 请求体校验在 {@link AgentSessionRequestValidator}，库侧预检在 {@link AgentSessionPreflight}。
 */
@RestController
@RequestMapping("/api/v1/agent/sessions")
public class AgentSessionController {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionController.class);

    /** 请求体上限（契约 §3.3：POST ≤8KB）；超限直接 400，不进 JSON 解析。 */
    static final long MAX_BODY_BYTES = 8192L;

    /** 会话 id 形状（B 生成 32 位 hex）；形状不符按「不存在」处理，不把野串转发给 B。 */
    static final String SESSION_ID_PATTERN = "^[0-9a-fA-F]{32}$";

    static final String RETRY_AFTER_HEADER = "Retry-After";

    private final AgentProxyClient proxy;
    private final AgentSessionPreflight preflight;

    public AgentSessionController(AgentProxyClient proxy, QuotaGuard quotaGuard, JdbcTemplate jdbc) {
        this.proxy = proxy;
        this.preflight = new AgentSessionPreflight(jdbc, quotaGuard);
    }

    /** 发起会话（幂等由 B 判定）。 */
    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) JsonNode body, HttpServletRequest request) {
        long userId = UserContext.current();
        ensureBodySize(request);
        AgentSessionRequestValidator.ValidatedInput input = AgentSessionRequestValidator.validate(body);
        /* P3a：集合形态先解析成 material_ids，再走 P0 多选同一条路径（≤5 条、全部 DONE）。 */
        List<Long> materialIds = null;
        boolean autoMode = input.auto();
        if (input.collection()) {
            materialIds = preflight.resolveCollection(input.collectionId(), userId);
            preflight.requireOwnedDone(materialIds, userId);
        } else if (input.multi()) {
            materialIds = input.materialIds();
            preflight.requireOwnedDone(materialIds, userId);
        } else if (!autoMode) {
            AgentSessionPreflight.OwnedTask task = preflight.ownedTask(input.taskId(), userId);
            if (!AgentSessionContract.TASK_STATUS_DONE.equals(task.status())) {
                log.info("agent session 被拒：user={} task={} 未完成（status={}）",
                        userId, input.taskId(), task.status());
                throw new ApiException(409, AgentSessionContract.CODE_TASK_NOT_DONE,
                        AgentSessionContract.MSG_TASK_NOT_DONE);
            }
        }
        AgentSessionView.Quota quota = preflight.quotaOf(userId);
        preflight.ensureQuota(quota);
        try {
            // D-376：没有会话 id 时仍走旧签名（行为与旧版逐字节一致，测试桩不受影响）。
            boolean hasConversation = input.conversationId() != null;
            AgentSessionView view = (materialIds != null
                    ? (input.collection()
                        ? (hasConversation
                            ? proxy.createMulti(userId, materialIds, input.question(), input.conversationId())
                            : proxy.createMulti(userId, materialIds, input.question()))
                        : proxy.createAutoHints(userId, input.question(), materialIds,
                            input.conversationId()))
                    : autoMode
                        ? proxy.createAuto(userId, input.question(), input.conversationId())
                    : (hasConversation
                        ? proxy.create(userId, input.taskId(), input.goal(), input.conversationId())
                        : proxy.create(userId, input.taskId(), input.goal())))
                    .withQuota(quota);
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
        AgentSessionView.Quota quota = preflight.quotaOf(userId);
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
        int parsed = AgentSessionRequestValidator.parseLimit(limit);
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
        AgentSessionRequestValidator.MergeInput input = AgentSessionRequestValidator.validateMerge(body);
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
        AgentSessionView.Quota quota = preflight.quotaOf(userId);
        preflight.ensureQuota(quota);
        try {
            return respond(proxy.retry(userId, id).withQuota(quota), 202);
        } catch (AgentProxyClient.BusyException e) {
            return busy(e);
        }
    }

    /* ---------------- 请求闸 / 响应装配 ---------------- */

    /**
     * 请求体超限（契约 §3.3 冻结 8KB）。诚实声明：Spring 已在进入方法前用消息转换器解析了 body，
     * 这里拦的是「超过 8KB 的请求」而不是内存分配；容器自身的 maxPostSize 仍是更外层的兜底。
     */
    private void ensureBodySize(HttpServletRequest request) {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw invalid("请求体超过 8KB 上限");
        }
    }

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
}
