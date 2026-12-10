package com.meetingnotes.scene;

import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import com.meetingnotes.usage.Pricing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * P3-C1 场景识别编排（转写完成、结构化之前调用）：规则优先 → 规则分不足时一次小 LLM 分类 → 落 task.scene。
 *
 * <p>门禁（写死）：
 * <ul>
 *   <li>规则分 ≥ 0.8：直接定场景，**不调 LLM、不记账**；</li>
 *   <li>否则只有「任务选了 LLM（task.llm_model 非空）+ 非离线模式 + 云模型 Bean 存在（或 BYOK 路由可用）」
 *       才调一次分类；空 Key / OFFLINE_MODE=true / task.llm_model=NULL 一律不调，规则分不足直接 generic
 *       （confidence 取规则分）；</li>
 *   <li>调了 LLM 就记一条 {@code usage_record(kind='llm', source='scene')}，单价/金额走 P1 的
 *       {@link Pricing} 口径与 model_catalog 快照——**不写进** worker 的任务计量行，避免重复计费；</li>
 *   <li>任何异常只 WARN 并返回 false：任务照常完成，scene 留 NULL（前端兜底「通用」）。</li>
 * </ul>
 *
 * <p><b>P4-C3b BYOK</b>：分类前按 task 归属查用户是否对 deepseek 有 active Key——有就**只**用用户 Key 分类
 * （模型名仍是 task.llm_model 的 bare 名），该行 {@code funded_by='user'}；用户 Key 调用失败/解密失败 →
 * 抛 {@link ByokUnavailableException}（任务按 {@code BYOK_UNAVAILABLE} 失败），**绝不静默回退平台 Key**，
 * 也不把异常吞成 generic。没有 active Key 时保持平台 Key + {@code funded_by='platform'}（原行为）。
 *
 * <p>为什么不复用 {@code UsageMeter}：它是 worker 任务级累加器，会把分类 token 合并进
 * {@code source='task'} 的结构化行，导致「场景分类费用」在对账时不可见，也破坏 D-269 的独立记账口径。
 */
@Service
public class SceneRecognitionService {

    private static final Logger log = LoggerFactory.getLogger(SceneRecognitionService.class);

    static final String SELECT_TASK = "SELECT user_id, duration_sec, llm_model FROM task WHERE id = ?";
    static final String UPDATE_SCENE = "UPDATE task SET scene = ?, scene_confidence = ? WHERE id = ?";
    static final String INSERT_SCENE_USAGE = """
            INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out,
                                      unit_price_in, unit_price_out, amount_cny, funded_by, estimated, source)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    /** 任务归属 + 规则输入（duration_sec 可空；llm_model NULL = 纯离线）。 */
    record TaskSceneRow(long userId, Integer durationSec, String llmModel) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ChatModel> cloudModel;
    private final ModelCatalogRepository catalog;
    private final SceneLlmClassifier classifier;
    private final boolean offlineMode;
    private final UserKeyModelProvider byok; // null = 单测直调，恒平台路径

    public SceneRecognitionService(JdbcTemplate jdbc,
                                   @Qualifier("openAiChatModel") ObjectProvider<ChatModel> cloudModel,
                                   ModelCatalogRepository catalog,
                                   @Value("${app.offline-mode:true}") boolean offlineMode,
                                   UserKeyModelProvider byok) {
        this.jdbc = jdbc;
        this.cloudModel = cloudModel;
        this.catalog = catalog;
        this.offlineMode = offlineMode;
        this.byok = byok;
        this.classifier = new SceneLlmClassifier(cloudModel);
    }

    /**
     * 识别并落库。返回 false = 未写（任务行不存在/异常），调用方不得据此让任务失败。
     *
     * @param transcript 转写全文（PASTE 任务同样适用）
     * @throws ByokUnavailableException 用户 Key 分类失败/解密失败（任务按 BYOK_UNAVAILABLE 失败，不吞）
     */
    public boolean recognize(long taskId, String transcript) {
        try {
            TaskSceneRow task = loadTask(taskId);
            if (task == null) {
                log.warn("场景识别跳过：任务 {} 不存在", taskId);
                return false;
            }
            SceneDecision rules = SceneRuleEngine.classify(transcript, task.durationSec());
            boolean llmCalled = false;
            SceneDecision llmDecision = null;
            if (rules.confidence() < SceneDecision.DIRECT_THRESHOLD && canCallLlm(task)) {
                SceneLlmClassifier.Outcome outcome = classifyAndRecord(taskId, task, transcript);
                if (outcome != null) {
                    llmCalled = true;
                    llmDecision = outcome.decision();
                }
            }
            SceneDecision decision = SceneDecision.resolve(rules, llmDecision);
            jdbc.update(UPDATE_SCENE, decision.scene().code(), decision.confidence(), taskId);
            log.info("场景识别：task={} → {}（{}%，来源：{}，依据：{}）", taskId, decision.scene().code(),
                    decision.confidence(), llmCalled ? "规则+LLM" : "规则", decision.reason());
            return true;
        } catch (ByokUnavailableException e) {
            throw e; // P4-C3b：用户 Key 硬失败，任务按 BYOK_UNAVAILABLE 失败（不降级、不回退平台）
        } catch (RuntimeException e) {
            log.warn("场景识别失败（不影响任务完成）：task={}，{}", taskId, e.toString());
            return false;
        }
    }

    /**
     * 一次分类调用 + 记账：有 active 用户 Key 时只走用户 Key（Scope 用完即关，不跨请求）；
     * 用户 Key 调用异常 → BYOK_UNAVAILABLE；无 Key → 平台 Key + funded_by=platform。
     */
    private SceneLlmClassifier.Outcome classifyAndRecord(long taskId, TaskSceneRow task, String transcript) {
        try (UserKeyModelProvider.Scope user = byok == null ? null : byok.openForTask(taskId)) {
            ChatModel userModel = user == null ? null : user.model();
            if (userModel != null) {
                // 分类器内部会吞异常（旁路语义），用捕获包装区分「Call 失败」与「输出不可用」
                FailureCapturingModel capture = new FailureCapturingModel(userModel);
                SceneLlmClassifier.Outcome outcome = new SceneLlmClassifier(new SingleModelProvider(capture))
                        .classify(task.llmModel(), transcript, task.durationSec());
                if (capture.failure() != null) {
                    log.warn("用户 Key 场景分类调用失败（不回退平台 Key，任务按 BYOK_UNAVAILABLE 失败）：task={}，{}",
                            taskId, capture.failure().getClass().getSimpleName());
                    throw new ByokUnavailableException();
                }
                if (outcome != null) {
                    recordUsage(taskId, task, task.llmModel(), outcome, true);
                }
                return outcome;
            }
            SceneLlmClassifier.Outcome outcome = classifier.classify(task.llmModel(), transcript, task.durationSec());
            if (outcome != null) {
                recordUsage(taskId, task, task.llmModel(), outcome, false);
            }
            return outcome;
        }
    }

    /** 离线/空 Key/纯离线任务一律不发起分类调用（规则分不足 → generic）；BYOK 可用时不依赖平台 Bean。 */
    private boolean canCallLlm(TaskSceneRow task) {
        return !offlineMode && task.llmModel() != null && (byok != null || cloudModel.getIfAvailable() != null);
    }

    private TaskSceneRow loadTask(long taskId) {
        return jdbc.query(SELECT_TASK,
                rs -> rs.next() ? new TaskSceneRow(
                        rs.getLong("user_id"),
                        nullableInt(rs.getObject("duration_sec")),
                        trimToNull(rs.getString("llm_model"))) : null,
                taskId);
    }

    /** 记一条 source='scene' 的分类用量；目录缺行/写库失败只 WARN（记账是旁路）。 */
    private void recordUsage(long taskId, TaskSceneRow task, String modelSelector,
                             SceneLlmClassifier.Outcome outcome, boolean userFunded) {
        CatalogRow row = findLlmRow(modelSelector);
        if (row == null || !row.hasLlmPrice()) {
            log.warn("场景分类用量未记账：model_catalog 找不到 llm 行或缺少单价（selector={}，task 用户 {}）",
                    modelSelector, task.userId());
            return;
        }
        BigDecimal unitsIn = BigDecimal.valueOf(outcome.promptTokens());
        BigDecimal unitsOut = BigDecimal.valueOf(outcome.completionTokens());
        BigDecimal priceIn = Pricing.llmUnitPrice(row.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(row.priceOutPerM());
        BigDecimal amount = Pricing.amount(unitsIn, priceIn, unitsOut, priceOut);
        try {
            jdbc.update(INSERT_SCENE_USAGE,
                    taskId, task.userId(), row.provider(), row.model(), "llm",
                    unitsIn, unitsOut, priceIn, priceOut, amount, userFunded ? "user" : "platform",
                    outcome.estimated(), "scene");
            log.info("场景分类用量已记账：provider/model={}/{}，{}+{} tok，{} 元（funded_by={}，estimated={}）",
                    row.provider(), row.model(), unitsIn, unitsOut, amount,
                    userFunded ? "user" : "platform", outcome.estimated());
        } catch (RuntimeException e) {
            log.warn("场景分类 usage_record 写入失败（不影响任务）：{}", e.toString());
        }
    }

    /** 精确按模型名匹配 catalog 行（不像 CatalogMatcher 那样回退最低价——回退会把 pro 记成 flash 的价）。 */
    private CatalogRow findLlmRow(String modelSelector) {
        String bare = SceneLlmClassifier.bareModel(modelSelector);
        if (bare.isEmpty()) {
            return null;
        }
        List<CatalogRow> rows = catalog.load("llm");
        if (rows == null) {
            return null;
        }
        return rows.stream().filter(row -> bare.equalsIgnoreCase(row.model())).findFirst().orElse(null);
    }

    private static Integer nullableInt(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 单个模型的 ObjectProvider 适配（{@link SceneLlmClassifier} 的构造契约）；不缓存、不跨请求。 */
    private record SingleModelProvider(ChatModel model) implements ObjectProvider<ChatModel> {
        @Override public ChatModel getObject(Object... args) { return model; }
        @Override public ChatModel getIfAvailable() { return model; }
        @Override public ChatModel getIfUnique() { return model; }
        @Override public ChatModel getObject() { return model; }
    }

    /** 捕获模型异常：分类器内部会吞异常，外层据此判定「用户 Key 调用失败」并让任务失败。 */
    private static final class FailureCapturingModel implements ChatModel {

        private final ChatModel delegate;
        private RuntimeException failure;

        FailureCapturingModel(ChatModel delegate) {
            this.delegate = delegate;
        }

        RuntimeException failure() {
            return failure;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            try {
                return delegate.call(prompt);
            } catch (RuntimeException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public reactor.core.publisher.Flux<ChatResponse> stream(Prompt prompt) {
            return delegate.stream(prompt);
        }
    }
}
