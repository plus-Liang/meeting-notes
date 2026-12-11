package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.config.AgentInternalProperties;
import com.meetingnotes.scene.Scene;
import com.meetingnotes.web.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P5-C1/P5-C2：内网 Agent 接口的**独立鉴权过滤器**（守 {@code /api/v1/internal/**}）。
 *
 * <p>边界（写死，验收逐条对照）：
 * <ol>
 *   <li>token 未配置 → 所有 internal 请求 503 {@code AGENT_INTERNAL_DISABLED}（不 half-work）；</li>
 *   <li>来源 IP 必须命中 {@code AGENT_ALLOWED_CIDRS}（默认 10/8、172.16/12 与本机回环）:
 *       缺失/不在网段 → 403 {@code AGENT_FORBIDDEN}（公网与宿主机来源在这里被挡）；</li>
 *   <li>{@code X-Agent-Token} 缺失 → 401 {@code AGENT_TOKEN_REQUIRED}；错误 → 403
 *       {@code AGENT_FORBIDDEN}；比较用 {@link MessageDigest#isEqual}（常量时间）；</li>
 *   <li>{@code X-User-Id} 必须存在且是合法正整数（缺失/非法 → 400 {@code INVALID_PARAM}），
 *       用户必须存在、任务必须属于该 user（否则 404 {@code TASK_NOT_FOUND}，不泄露存在性）；</li>
 *   <li>P5-C2：{@code POST /api/v1/internal/agent/chat} 复用同一道 token/CIDR/X-User-Id 闸，
 *       鉴权后读 JSON body 交 {@link AgentLlmController}；body 里的 {@code user_id} 必须与
 *       {@code X-User-Id} 一致（否则 400）；</li>
 *   <li>P5-C6：{@code POST /api/v1/internal/agent/candidates}（存候选）与
 *       {@code POST /api/v1/internal/agent/todos}（人工确认后幂等写回）复用同一道闸，
 *       body 里的 {@code user_id} 必须与 {@code X-User-Id} 一致；**其它 internal 路径仍只接受 GET**；</li>
 *   <li>P6-C1：{@code GET /api/v1/internal/agent/materials?scene=&limit=} 复用同一道闸，只回本用户 DONE 材料；</li>
 *   <li>只作用于 {@code /api/v1/internal/**}，**短路**在公开过滤器链之前：internal 请求不会流进
 *       {@code ApiTokenFilter}（公开面零改动、零放行名单），公开端点也不经过本过滤器；</li>
 *   <li>token/Key/对话正文不进日志/异常/响应（本类所有日志与错误文案都不含这些内容）。</li>
 * </ol>
 * <p>@Order(HIGHEST_PRECEDENCE + 20)：在 {@code RequestIdFilter}（+10）之后（401/403 日志也带 requestId），
 * 且早于默认顺序的 {@code ApiTokenFilter}。因为本过滤器对 internal 请求直接写响应、不调 {@code chain.doFilter}，
 * internal 请求在容器过滤链上到此为止——这正是"独立于 ApiTokenFilter"的落地方式。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AgentAuthFilter extends OncePerRequestFilter {

    static final String PREFIX = "/api/v1/internal/";
    static final String TOKEN_HEADER = "X-Agent-Token";
    static final String USER_HEADER = "X-User-Id";

    static final String CODE_TOKEN_REQUIRED = "AGENT_TOKEN_REQUIRED";
    static final String CODE_FORBIDDEN = "AGENT_FORBIDDEN";
    static final String CODE_DISABLED = "AGENT_INTERNAL_DISABLED";
    static final String CODE_INVALID_PARAM = "INVALID_PARAM";
    static final String CODE_ENDPOINT_NOT_FOUND = "NOT_FOUND";
    static final String CODE_METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    static final String CODE_INTERNAL_ERROR = "INTERNAL_ERROR";
    /** chat 请求体上限（20×8000 字符的硬上限之外再兜一层，防被当通用代理灌大 body）。 */
    static final int MAX_CHAT_BODY_BYTES = 1_000_000;
    private static final Logger log = LoggerFactory.getLogger(AgentAuthFilter.class);

    private static final Pattern CHAT = Pattern.compile("^/api/v1/internal/agent/chat$");
    /** P5-C6：B → A 存候选行动项（POST）。 */
    private static final Pattern CANDIDATES = Pattern.compile("^/api/v1/internal/agent/candidates$");
    /** P5-C6：服务间人工确认后的待办写回（POST，幂等）。 */
    private static final Pattern TODOS = Pattern.compile("^/api/v1/internal/agent/todos$");
    private static final Pattern TASK = Pattern.compile("^/api/v1/internal/agent/tasks/([^/]+)$");
    private static final Pattern RESULT = Pattern.compile("^/api/v1/internal/agent/tasks/([^/]+)/result$");
    private static final Pattern SIBLINGS = Pattern.compile("^/api/v1/internal/agent/tasks/([^/]+)/siblings$");
    /** P6-C1：本用户 DONE 材料列表（GET，scene/limit 可选）。 */
    private static final Pattern MATERIALS = Pattern.compile("^/api/v1/internal/agent/materials$");
    /** 数字 ID 形状：≤19 位（Long.MAX 是 19 位；19 位超上界由 parseLong 兜住 → 400，K-76）。 */
    private static final Pattern ID_DIGITS = Pattern.compile("^\\d{1,19}$");

    private final AgentInternalProperties properties;
    private final AgentInternalController controller;
    private final AgentLlmController llmController;
    private final AgentTodoController todoController;
    private final ObjectMapper mapper;

    public AgentAuthFilter(AgentInternalProperties properties,
                           AgentInternalController controller,
                           AgentLlmController llmController,
                           AgentTodoController todoController,
                           ObjectMapper mapper) {
        this.properties = properties;
        this.controller = controller;
        this.llmController = llmController;
        this.todoController = todoController;
        this.mapper = mapper;
    }

    /** 只守 internal 前缀；公开端点（含 /api/v1/** 其余路径）一律不经过本过滤器。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith(PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            authenticateAndDispatch(request, response);
        } catch (ApiException e) {
            writeError(response, e.getStatus(), e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            log.error("internal agent 请求处理失败", e); // 不用 System.out；异常信息不含 token（本类从不写入）
            writeError(response, 500, CODE_INTERNAL_ERROR, "服务器内部错误");
        }
    }

    private void authenticateAndDispatch(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!properties.isEnabled()) {
            writeError(response, 503, CODE_DISABLED, "内网 Agent 接口未启用");
            return;
        }
        // 先判来源网段：公网/宿主机来源一律 403，且不因 token 是否存在而改变（不泄露 token 校验结果）
        if (!properties.isAllowed(request.getRemoteAddr())) {
            writeError(response, 403, CODE_FORBIDDEN, "来源不在允许网段内");
            return;
        }
        String token = request.getHeader(TOKEN_HEADER);
        if (token == null || token.isEmpty()) {
            writeError(response, 401, CODE_TOKEN_REQUIRED, "缺少 X-Agent-Token");
            return;
        }
        if (!constantTimeEquals(properties.token(), token)) {
            writeError(response, 403, CODE_FORBIDDEN, "X-Agent-Token 无效");
            return;
        }
        boolean chat = CHAT.matcher(request.getRequestURI()).matches();
        boolean candidates = CANDIDATES.matcher(request.getRequestURI()).matches();
        boolean todos = TODOS.matcher(request.getRequestURI()).matches();
        if (chat || candidates || todos) {
            if (!"POST".equalsIgnoreCase(request.getMethod())) {
                writeError(response, 405, CODE_METHOD_NOT_ALLOWED, "该 internal 接口只接受 POST");
                return;
            }
        } else if (!"GET".equalsIgnoreCase(request.getMethod())) {
            writeError(response, 405, CODE_METHOD_NOT_ALLOWED, "internal 只读接口只接受 GET");
            return;
        }
        long userId = parseUserId(request.getHeader(USER_HEADER));
        controller.requireUser(userId);
        if (chat) {
            writeJson(response, 200, llmController.chat(userId, readJsonBody(request)));
            return;
        }
        if (candidates) {
            writeJson(response, 200, todoController.storeCandidates(userId, readJsonBody(request)));
            return;
        }
        if (todos) {
            writeJson(response, 200, todoController.writeTodosInternal(userId, readJsonBody(request)));
            return;
        }
        dispatch(request, response, userId);
    }

    /** 读 JSON body（上限 {@value #MAX_CHAT_BODY_BYTES} 字节）；空体/坏 JSON → 400，不泄露解析细节。 */
    private JsonNode readJsonBody(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_CHAT_BODY_BYTES) {
            throw new ApiException(400, CODE_INVALID_PARAM, "请求体过大");
        }
        byte[] bytes = request.getInputStream().readNBytes(MAX_CHAT_BODY_BYTES + 1);
        if (bytes.length == 0) {
            throw new ApiException(400, CODE_INVALID_PARAM, "请求体不能为空");
        }
        if (bytes.length > MAX_CHAT_BODY_BYTES) {
            throw new ApiException(400, CODE_INVALID_PARAM, "请求体过大");
        }
        try {
            JsonNode body = mapper.readTree(bytes);
            if (body == null) {
                throw new ApiException(400, CODE_INVALID_PARAM, "请求体不能为空");
            }
            return body;
        } catch (IOException e) {
            throw new ApiException(400, CODE_INVALID_PARAM, "请求体不是合法 JSON");
        }
    }

    private void dispatch(HttpServletRequest request, HttpServletResponse response, long userId) throws IOException {
        String uri = request.getRequestURI();
        Matcher matcher = TASK.matcher(uri);
        if (matcher.matches()) {
            writeJson(response, 200, controller.task(parseId(matcher.group(1), "任务 id"), userId));
            return;
        }
        matcher = RESULT.matcher(uri);
        if (matcher.matches()) {
            writeJson(response, 200, controller.result(parseId(matcher.group(1), "任务 id"), userId));
            return;
        }
        matcher = SIBLINGS.matcher(uri);
        if (matcher.matches()) {
            int limit = parseSiblingsLimit(request.getParameter("limit"));
            writeJson(response, 200, controller.siblings(parseId(matcher.group(1), "任务 id"), userId, limit));
            return;
        }
        matcher = MATERIALS.matcher(uri);
        if (matcher.matches()) {
            writeJson(response, 200, controller.materials(userId,
                    parseMaterialsScene(request.getParameter("scene")),
                    parseMaterialsLimit(request.getParameter("limit"))));
            return;
        }
        writeError(response, 404, CODE_ENDPOINT_NOT_FOUND, "内部端点不存在");
    }

    private static long parseUserId(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new ApiException(400, CODE_INVALID_PARAM, "缺少 X-User-Id");
        }
        return parseId(raw, "X-User-Id");
    }

    /** 纯数字且 ≤19 位才解析；0/超长/非数字 → 400（绝不让 NumberFormatException 冒泡成 500）。 */
    private static long parseId(String raw, String name) {
        if (raw == null || !ID_DIGITS.matcher(raw).matches()) {
            throw new ApiException(400, CODE_INVALID_PARAM, name + " 必须是正整数");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ApiException(400, CODE_INVALID_PARAM, name + " 必须是正整数");
        }
    }

    /** limit 缺省 5；只接受 1..5 的整数，其余（0/6/负数/非数字/超长）→ 400。 */
    private static int parseSiblingsLimit(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentInternalController.DEFAULT_SIBLINGS_LIMIT;
        }
        if (!raw.matches("\\d{1,9}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..5 的整数");
        }
        int limit = Integer.parseInt(raw);
        if (limit < 1 || limit > AgentInternalController.DEFAULT_SIBLINGS_LIMIT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..5 的整数");
        }
        return limit;
    }

    /** P6-C1 materials：scene 缺省/空白 = 全部；否则只认 4 个场景（大小写不敏感），非法 → 400。 */
    private static String parseMaterialsScene(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Scene scene = Scene.fromApi(raw);
        if (scene == null) {
            throw new ApiException(400, CODE_INVALID_PARAM, "scene 只支持 meeting/course/shortvideo/generic");
        }
        return scene.code();
    }

    /** P6-C1 materials：limit 缺省 20；只接受 1..100 的整数，其余 → 400。 */
    private static int parseMaterialsLimit(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentInternalController.DEFAULT_MATERIALS_LIMIT;
        }
        if (!raw.matches("\\d{1,3}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..100 的整数");
        }
        int limit = Integer.parseInt(raw);
        if (limit < 1 || limit > AgentInternalController.MAX_MATERIALS_LIMIT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..100 的整数");
        }
        return limit;
    }

    /** 常量时间比较（长度不同立即假，内容比较不短路）；不打印、不回显 token。 */
    static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    private void writeJson(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        mapper.writeValue(response.getWriter(), body);
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        writeJson(response, status, new ErrorResponse(code, message));
    }
}
