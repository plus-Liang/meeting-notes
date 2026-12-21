package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.key.ByokMasterKey;
import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.quota.QuotaWindow;
import com.meetingnotes.quota.BudgetGate;
import com.meetingnotes.usage.AgentUsageRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * P5-C2：A 侧**内部 LLM 代理**（{@code POST /api/v1/internal/agent/chat}）的校验与编排。
 *
 * <p>B（insight-agent）不持 Key、不直连模型：它把对话消息发到这里，A 负责选 Key、调模型、记账。
 * 请求先由 {@link AgentAuthFilter} 完成 token + CIDR + X-User-Id 鉴权（复用 P5-C1 的同一道闸），
 * 再调本类；本类**不进入公开 MVC**，也不碰 {@code ApiTokenFilter}。
 *
 * <p>口径（写死，验收逐条对照）：
 * <ol>
 *   <li>任务归属：{@code task_id} 必须存在、未软删、且属于 {@code X-User-Id}，否则 404 {@code TASK_NOT_FOUND}；</li>
 *   <li>免费额度（2026-12 拍板：任务 + chat **共享** 30 次总池，不是两类各 30）：
 *       {@code plan='free'} 且非 ADMIN，本月【任务级 Agent 用量
 *       {@code COUNT(DISTINCT task_id) WHERE kind='llm' AND source<>'agent'}
 *       + chat 调用 {@code COUNT(*) WHERE source='agent'}】≥ {@code FREE_AGENT_CALLS_PER_MONTH}
 *       （默认 30）→ 429 {@code AGENT_QUOTA_EXCEEDED}；**调用前检查**，失败不写 usage；
 *       byok/subscription/ADMIN 不限；上限 ≤0 不限；</li>
 *   <li>Key 路由：用户对 deepseek 有 active Key → 只用 P4-C3b 的一次性用户 Key 模型（不缓存、用完即弃），
 *       失败 → 503 {@code BYOK_UNAVAILABLE} 固定文案，**绝不回退平台 Key**；无 Key → 平台
 *       {@code openAiChatModel}，模型取 {@code spring.ai.openai.chat.options.model}（空则任务默认）；</li>
 *   <li>记账：**仅调用成功**写 1 行 {@code usage_record(source='agent', kind='llm')}，units 取真实 usage，
 *       缺失按字符估算并 {@code estimated=true}，单价取 catalog 快照；失败/4xx 不写；</li>
 *   <li>安全：token/Key/用户消息正文不进日志与响应；不把 A 变成无约束通用代理
 *       （task 归属 + 月 30 次（任务+对话合计）+ max_tokens 8192 + temperature 0.7 + messages 20×8000）；
 *       {@code max_tokens} 上限由 {@link AgentChatRequest} 校验（2026-12-11 用户批准从 4096 放宽到 8192，
 *       避免推理 token 占满额度导致 JSON 截断）。</li>
 * </ol>
 */
@Component
public class AgentLlmController {

    private static final Logger log = LoggerFactory.getLogger(AgentLlmController.class);

    static final String CODE_AGENT_QUOTA = "AGENT_QUOTA_EXCEEDED";
    static final String CODE_MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    static final String MODEL_UNAVAILABLE_MESSAGE = "当前部署没有可用的云端模型，暂时无法调用";
    static final String PLAN_FREE = "free";
    static final String ROLE_ADMIN = "ADMIN";

    static final String SELECT_TASK = "SELECT user_id, llm_model FROM task WHERE id = ? AND deleted_at IS NULL";
    static final String SELECT_ACCOUNT = "SELECT plan, role FROM app_user WHERE id = ?";
    static final String SELECT_ACTIVE_USER_KEY = "SELECT COUNT(*) FROM user_model_key"
            + " WHERE user_id = ? AND provider = 'deepseek' AND status = 'active'";
    /**
     * 免费额度计数口径（2026-12 拍板：任务 + chat **共享** 30 次总池，不是两类各 30）：
     * <ul>
     *   <li>任务级 = {@code COUNT(DISTINCT task_id) WHERE kind='llm' AND source<>'agent'}
     *       —— P4 的任务级 Agent 用量；排除 {@code source='agent'}，否则 chat 行会被再算成任务；</li>
     *   <li>chat = {@code COUNT(*) WHERE source='agent'} —— C2 每次成功调用恰好 1 行。</li>
     * </ul>
     * 两项都限定 {@code user_id} + 本月窗口（{@link QuotaWindow#at}，Asia/Shanghai 月初）。
     */
    static final String COUNT_TOTAL_AGENT_CALLS = "SELECT "
            + "(SELECT COUNT(DISTINCT task_id) FROM usage_record"
            + " WHERE kind = 'llm' AND source <> 'agent' AND user_id = ? AND created_at >= ?)"
            + " + (SELECT COUNT(*) FROM usage_record"
            + " WHERE source = 'agent' AND user_id = ? AND created_at >= ?)";

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ChatModel> platformModel;
    private final UserKeyModelProvider byok;
    private final ByokMasterKey masterKey;
    private final AgentUsageRecorder usageRecorder;
    private final String defaultModel;
    private final boolean offlineMode;
    private final long agentCallsPerMonth;
    private final Clock clock;
    /** D-423：免费额度（平台成本）用尽时拒绝平台出资的 Agent；测试直调可为 null。 */
    private BudgetGate budgetGate;

    /** Spring 构造：时钟固定 Asia/Shanghai（与 P4 的额度窗口同口径）。 */
    @Autowired
    public AgentLlmController(JdbcTemplate jdbc,
                              @Qualifier("openAiChatModel") ObjectProvider<ChatModel> platformModel,
                              UserKeyModelProvider byok,
                              ByokMasterKey masterKey,
                              AgentUsageRecorder usageRecorder,
                              @Value("${spring.ai.openai.chat.options.model:}") String defaultModel,
                              @Value("${app.offline-mode:true}") boolean offlineMode,
                              @Value("${FREE_AGENT_CALLS_PER_MONTH:30}") long agentCallsPerMonth) {
        this(jdbc, platformModel, byok, masterKey, usageRecorder, defaultModel, offlineMode,
                agentCallsPerMonth, Clock.system(QuotaWindow.ZONE));
    }

    /** 测试构造：可注入固定时钟（钉本月/跨月边界）。 */
    AgentLlmController(JdbcTemplate jdbc, ObjectProvider<ChatModel> platformModel,
                       UserKeyModelProvider byok, ByokMasterKey masterKey, AgentUsageRecorder usageRecorder,
                       String defaultModel, boolean offlineMode, long agentCallsPerMonth, Clock clock) {
        this.jdbc = jdbc;
        this.platformModel = platformModel;
        this.byok = byok;
        this.masterKey = masterKey;
        this.usageRecorder = usageRecorder;
        this.defaultModel = defaultModel == null ? "" : defaultModel.trim();
        this.offlineMode = offlineMode;
        this.agentCallsPerMonth = agentCallsPerMonth;
        this.clock = clock;
    }

    /** Spring 注入（测试直调不注入 → 只按旧次数额度）。 */
    @Autowired(required = false)
    void setBudgetGate(BudgetGate budgetGate) {
        this.budgetGate = budgetGate;
    }

    /** 对外响应（Jackson 全局 snake_case：funded_by / prompt_tokens / completion_tokens / total_tokens）。 */
    public record UsageView(long promptTokens, long completionTokens, long totalTokens) {
    }

    public record ChatResponseView(String content, String model, UsageView usage, String fundedBy) {
    }

    /** 账户套餐/角色（免费额度判定用）。 */
    private record Account(String plan, String role) {
    }

    /**
     * 处理一次 internal chat：校验 → 任务归属 → 额度 → 选 Key/模型 → 调用 → 记账 → 响应。
     *
     * @throws ApiException 400 {@code INVALID_PARAM} / 404 {@code TASK_NOT_FOUND} /
     *                      429 {@code AGENT_QUOTA_EXCEEDED} / 503 {@code BYOK_UNAVAILABLE} /
     *                      503 {@code MODEL_UNAVAILABLE}
     */
    public ChatResponseView chat(long headerUserId, JsonNode body) {
        AgentChatRequest.Parsed request = AgentChatRequest.parse(body, headerUserId);
        String taskModel = ownedTaskModel(request.taskId(), headerUserId);
        boolean userFunded = hasActiveUserKey(headerUserId);
        if (userFunded) {
            // 用用户自己的 Key：不占免费额度、也不看 Agent 次数
        } else {
            checkQuota(headerUserId);
            if (budgetGate != null && budgetGate.exhausted(headerUserId)) {
                throw new ApiException(429, CODE_AGENT_QUOTA,
                        "免费额度已用完（平台承担的 AI 成本）；配置自己的 Key 后可继续使用 Agent");
            }
        }
        String modelName = resolveModel(taskModel);
        if (offlineMode) {
            throw new ApiException(503, CODE_MODEL_UNAVAILABLE, MODEL_UNAVAILABLE_MESSAGE);
        }
        try (UserKeyModelProvider.Scope scope = userFunded ? openUserKeyScope(request.taskId()) : null) {
            ChatModel model = userFunded ? scope.model() : platformModel.getIfAvailable();
            if (model == null) {
                throw new ApiException(503, CODE_MODEL_UNAVAILABLE, MODEL_UNAVAILABLE_MESSAGE);
            }
            ChatResponse response = callModel(model, modelName, request, userFunded);
            ChatResponseView first = recordAndView(request, headerUserId, response, modelName, userFunded);
            if (first.content() != null && !first.content().isBlank()) {
                return first;
            }
            // D-389：模型偶发返回空内容（实测 3 次里 2 次），空回答会让调用方误判"相关性"/>
            // "无结果"。这里在 A 侧就地重试一次（所有调用方受益），两次都空才原样返回空内容，
            // 由调用方自己的兜底决定；每次调用都按实际 usage 记账，不做"重试不计数"。
            log.warn("agent chat 空回答，重试一次：task={} user_id={} model={}",
                    request.taskId(), headerUserId, modelName);
            ChatResponse retry = callModel(model, modelName, request, userFunded);
            return recordAndView(request, headerUserId, retry, modelName, userFunded);
        }
    }

    /** 记一次 usage 并组装返回视图（首次调用与重试共用，保证每次模型调用都有一条账）。 */
    private ChatResponseView recordAndView(AgentChatRequest.Parsed request, long headerUserId,
                                           ChatResponse response, String modelName, boolean userFunded) {
        String actualModel = AgentChatSupport.actualModel(response, modelName);
        AgentChatSupport.Meter meter = AgentChatSupport.meterOf(request.messages(), response);
        usageRecorder.record(new AgentUsageRecorder.AgentCallUsage(
                request.taskId(), headerUserId, actualModel,
                meter.promptTokens(), meter.completionTokens(), meter.estimated(), userFunded));
        log.info("agent chat 完成：task={} user_id={} model={} funded_by={} tokens={}+{} estimated={}",
                request.taskId(), headerUserId, actualModel, userFunded ? "user" : "platform",
                meter.promptTokens(), meter.completionTokens(), meter.estimated());
        return new ChatResponseView(AgentChatSupport.contentOf(response), actualModel,
                new UsageView(meter.promptTokens(), meter.completionTokens(),
                        meter.promptTokens() + meter.completionTokens()),
                userFunded ? "user" : "platform");
    }

    /* ---------------- 归属 / 额度 ---------------- */

    /** 任务必须属于该用户且未软删，否则 404（与 P5-C1 同码，不泄露存在性）；返回任务默认模型（可空）。 */
    private String ownedTaskModel(long taskId, long userId) {
        List<OwnedTask> rows = jdbc.query(SELECT_TASK,
                (rs, i) -> new OwnedTask(rs.getLong("user_id"), rs.getString("llm_model")), taskId);
        if (rows.isEmpty() || rows.get(0).userId() != userId) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        return rows.get(0).llmModel();
    }

    private record OwnedTask(long userId, String llmModel) {
    }

    /**
     * 调用前预检：free 且非 ADMIN，本月【任务级 Agent 用量 + chat 调用】合计 ≥ 上限 → 429；
     * 其它套餐/ADMIN/上限≤0 不限。调用失败不写 usage，因此本检查就是「已发生调用」的准绳。
     */
    private void checkQuota(long userId) {
        if (agentCallsPerMonth <= 0) {
            return;
        }
        List<Account> accounts = jdbc.query(SELECT_ACCOUNT,
                (rs, i) -> new Account(rs.getString("plan"), rs.getString("role")), userId);
        if (accounts.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务不存在");
        }
        Account account = accounts.get(0);
        if (ROLE_ADMIN.equalsIgnoreCase(account.role()) || !PLAN_FREE.equals(account.plan())) {
            return;
        }
        Long used = jdbc.queryForObject(COUNT_TOTAL_AGENT_CALLS, Long.class,
                userId, QuotaWindow.at(clock).monthStart(), userId, QuotaWindow.at(clock).monthStart());
        long usedCalls = used == null ? 0L : used;
        if (usedCalls >= agentCallsPerMonth) {
            throw new ApiException(429, CODE_AGENT_QUOTA, "本月 Agent 已用 " + usedCalls + "/" + agentCallsPerMonth
                    + " 次（任务+对话合计，免费额度），本次调用被拒绝；下月 1 日（Asia/Shanghai）重置");
        }
    }

    /* ---------------- Key / 模型 ---------------- */

    /** 平台模型 = 现有配置；配置为空时回退任务默认（bare 名）；都为空 → 503。 */
    private String resolveModel(String taskModel) {
        if (!defaultModel.isEmpty()) {
            return defaultModel;
        }
        String bare = AgentChatSupport.bareModel(taskModel);
        if (!bare.isEmpty()) {
            return bare;
        }
        throw new ApiException(503, CODE_MODEL_UNAVAILABLE, MODEL_UNAVAILABLE_MESSAGE);
    }

    private boolean hasActiveUserKey(long userId) {
        Integer count = jdbc.queryForObject(SELECT_ACTIVE_USER_KEY, Integer.class, userId);
        return count != null && count > 0;
    }

    /** 有 active Key 就**必须**拿到用户 Key 模型：构建失败/主密钥禁用 → 503 BYOK_UNAVAILABLE，绝不回退平台。 */
    private UserKeyModelProvider.Scope openUserKeyScope(long taskId) {
        if (!masterKey.enabled()) {
            throw new ByokUnavailableException();
        }
        UserKeyModelProvider.Scope scope = byok.openForTask(taskId);
        if (scope == null) {
            throw new ByokUnavailableException();
        }
        return scope;
    }

    /* ---------------- 调用 / 计量 ---------------- */

    private ChatResponse callModel(ChatModel model, String modelName,
                                   AgentChatRequest.Parsed request, boolean userFunded) {
        Prompt prompt = new Prompt(AgentChatSupport.toMessages(request.messages()), OpenAiChatOptions.builder()
                .model(modelName)
                .maxTokens(request.maxTokens())
                .temperature(request.temperature())
                .build());
        try {
            return model.call(prompt);
        } catch (RuntimeException e) {
            if (userFunded) {
                log.warn("agent 用户 Key 调用失败（不回退平台 Key，返回 503 BYOK_UNAVAILABLE）：task={}，{}",
                        request.taskId(), e.getClass().getSimpleName());
                throw new ByokUnavailableException();
            }
            log.warn("agent 平台模型调用失败（不写 usage）：task={}，{}", request.taskId(), e.toString());
            throw new ApiException(503, CODE_MODEL_UNAVAILABLE, MODEL_UNAVAILABLE_MESSAGE);
        }
    }
}
