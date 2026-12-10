package com.meetingnotes.task;

import com.meetingnotes.ai.QuizPrompts;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.key.ByokUnavailableException;
import com.meetingnotes.key.UserKeyModelProvider;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import com.meetingnotes.usage.Pricing;
import com.meetingnotes.usage.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * P3-C2 / D-269：自测题**按需**生成（默认不出题）。POST /api/v1/tasks/{id}/quiz 调用一次。
 *
 * <p>门禁（写死）：
 * <ul>
 *   <li>任务必须存在/本人/DONE 且 task_result 有内容（summary 或 transcript 非空），否则 404/409/400；</li>
 *   <li>{@code task.llm_model IS NULL} = 纯离线任务 → 400 {@code INVALID_PARAM}「纯离线任务无法生成自测题」；</li>
 *   <li>LLM 不可用（离线模式 / 无 ChatModel / 调用失败 / 输出不可用）→ 503 {@code MODEL_UNAVAILABLE}；</li>
 *   <li>每次调用**单独**写一条 {@code usage_record(kind='llm', source='quiz')}：单价/金额走 P1 的
 *       {@link Pricing} 与 model_catalog 写入时快照，模型 = 实际请求的 {@code task.llm_model}（不降档、不合并进 source='task'）；</li>
 *   <li>只有解析出 3 道（题干+答案）才写 {@code task_result.quiz}；任何失败路径都不覆盖已有 quiz。</li>
 * </ul>
 *
 * <p><b>P4-C3b BYOK</b>：调用前按 task 归属查用户 deepseek active Key——有就**只**用用户 Key 生成
 * （模型名仍是 task.llm_model 的 bare 名，Scope 用完即关），该行 {@code funded_by='user'}；
 * 用户 Key 调用失败/解密失败 → 503 {@code BYOK_UNAVAILABLE}（固定文案、无 cause），
 * **不回退平台 Key**；无 Key 才保持平台 Key + {@code funded_by='platform'}（原行为）。
 *
 * <p>提示词/解析/落库 JSON 组装在 {@link QuizPrompts}（纯函数，便于单测）。
 */
@Service
public class QuizService {

    private static final Logger log = LoggerFactory.getLogger(QuizService.class);

    static final String OFFLINE_MESSAGE = "纯离线任务无法生成自测题";
    static final String UNAVAILABLE_MESSAGE = "当前部署没有可用的云端模型，暂时无法生成自测题";
    static final String BAD_OUTPUT_MESSAGE = "模型没有返回可用的自测题，请稍后重试";

    static final String SELECT_TASK = """
            SELECT t.user_id, t.status, t.llm_model,
                   r.transcript, r.summary, r.keypoints::text AS keypoints, r.scene_output::text AS scene_output
            FROM task t
            LEFT JOIN task_result r ON r.task_id = t.id
            WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
            """;
    static final String UPDATE_QUIZ = "UPDATE task_result SET quiz = ?::jsonb WHERE task_id = ?";
    static final String INSERT_QUIZ_USAGE = """
            INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out,
                                      unit_price_in, unit_price_out, amount_cny, funded_by, estimated, source)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    /** 任务行 + 生成素材（schema 列按 JSONB 原文读）。 */
    record TaskMaterial(long userId, String status, String llmModel, String transcript,
                        String summary, String keypoints, String sceneOutput) {
        boolean hasContent() {
            return notBlank(transcript) || notBlank(summary);
        }
    }

    /** 对外响应/落库同构的元素：题干 + 答案 + 可选解析。 */
    public record Question(String question, String answer, String explanation) {
    }

    public record QuizResponse(long taskId, List<Question> questions) {
    }

    /** 一次调用的计量（调用失败时 prompt 估算、completion=0、estimated=true）。 */
    private record Meter(long promptTokens, long completionTokens, boolean estimated) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ChatModel> cloudModel;
    private final ModelCatalogRepository catalog;
    private final boolean offlineMode;
    private final UserKeyModelProvider byok; // null = 单测直调，恒平台路径

    public QuizService(JdbcTemplate jdbc,
                       @Qualifier("openAiChatModel") ObjectProvider<ChatModel> cloudModel,
                       ModelCatalogRepository catalog,
                       @Value("${app.offline-mode:true}") boolean offlineMode,
                       UserKeyModelProvider byok) {
        this.jdbc = jdbc;
        this.cloudModel = cloudModel;
        this.catalog = catalog;
        this.offlineMode = offlineMode;
        this.byok = byok;
    }

    /** 生成并落库；失败抛 {@link ApiException}（调用方据此返回 400/404/409/503）。 */
    public QuizResponse generate(long userId, long taskId) {
        TaskMaterial task = load(userId, taskId);
        if (task == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        if (!"DONE".equals(task.status())) {
            throw new ApiException(409, "TASK_BUSY", "任务未完成（" + task.status() + "），只有 DONE 任务可以生成自测题");
        }
        if (task.llmModel() == null || task.llmModel().isBlank()) {
            throw new ApiException(400, "INVALID_PARAM", OFFLINE_MESSAGE);
        }
        if (!task.hasContent()) {
            throw new ApiException(400, "INVALID_PARAM", "该任务没有可用的转写/摘要内容，无法生成自测题");
        }
        String modelName = bareModel(task.llmModel());
        if (offlineMode) {
            throw new ApiException(503, "MODEL_UNAVAILABLE", UNAVAILABLE_MESSAGE);
        }
        // P4-C3b：有 active 用户 Key → 只走用户 Key（一次性作用域，用完即关；失败不回退平台 Key）
        try (UserKeyModelProvider.Scope user = byok == null ? null : byok.openForTask(taskId)) {
            ChatModel model = user == null ? cloudModel.getIfAvailable() : user.model();
            if (model == null || modelName.isBlank()) {
                throw new ApiException(503, "MODEL_UNAVAILABLE", UNAVAILABLE_MESSAGE);
            }
            boolean userFunded = user != null;
            String promptText = QuizPrompts.build(task.summary(), task.keypoints(), task.sceneOutput(), task.transcript());
            ChatResponse response;
            try {
                response = model.call(new Prompt(promptText, OpenAiChatOptions.builder()
                        .model(modelName)
                        .temperature(0.3)
                        .build()));
            } catch (RuntimeException e) {
                if (userFunded) {
                    log.warn("用户 Key 自测题调用失败（不回退平台 Key，返回 503 BYOK_UNAVAILABLE）：task={}，{}",
                            taskId, e.getClass().getSimpleName());
                    throw new ByokUnavailableException();
                }
                log.warn("自测题 LLM 调用失败（model={}，task={}）：{}", modelName, taskId, e.toString());
                recordUsage(task, taskId, modelName, new Meter(TokenEstimator.estimate(promptText), 0L, true), false);
                throw new ApiException(503, "MODEL_UNAVAILABLE", UNAVAILABLE_MESSAGE);
            }
            recordUsage(task, taskId, modelName, meterOf(promptText, response), userFunded);
            List<QuizPrompts.ParsedQuestion> questions = QuizPrompts.parse(contentOf(response));
            if (questions.size() < QuizPrompts.QUESTION_COUNT) {
                log.warn("自测题输出不可用（task={}，有效题 {} 道），保留已有 quiz；原始输出截 200 字：{}",
                        taskId, questions.size(), abbreviate(contentOf(response)));
                throw new ApiException(503, "MODEL_UNAVAILABLE", BAD_OUTPUT_MESSAGE);
            }
            List<QuizPrompts.ParsedQuestion> selected = questions.subList(0, QuizPrompts.QUESTION_COUNT);
            jdbc.update(UPDATE_QUIZ, QuizPrompts.toJson(selected), taskId);
            log.info("自测题已生成：task={}，{} 题，model={}，funded_by={}", taskId, selected.size(), modelName,
                    userFunded ? "user" : "platform");
            return new QuizResponse(taskId, toQuestions(selected));
        }
    }

    private List<Question> toQuestions(List<QuizPrompts.ParsedQuestion> parsed) {
        List<Question> questions = new ArrayList<>();
        for (QuizPrompts.ParsedQuestion question : parsed) {
            questions.add(new Question(question.question(), question.answer(), question.explanation()));
        }
        return questions;
    }

    private TaskMaterial load(long userId, long taskId) {
        return jdbc.query(SELECT_TASK,
                rs -> rs.next() ? new TaskMaterial(
                        rs.getLong("user_id"), rs.getString("status"), trimToNull(rs.getString("llm_model")),
                        rs.getString("transcript"), rs.getString("summary"),
                        rs.getString("keypoints"), rs.getString("scene_output")) : null,
                taskId, userId);
    }

    private Meter meterOf(String promptText, ChatResponse response) {
        Usage usage = usageOf(response);
        if (usage != null && usage.getPromptTokens() != null && usage.getCompletionTokens() != null
                && usage.getPromptTokens() >= 0 && usage.getCompletionTokens() >= 0
                && (usage.getPromptTokens() > 0 || usage.getCompletionTokens() > 0)) {
            return new Meter(usage.getPromptTokens(), usage.getCompletionTokens(), false);
        }
        return new Meter(TokenEstimator.estimate(promptText),
                TokenEstimator.estimate(contentOf(response)), true);
    }

    /** 每次调用单独记账：catalog 精确匹配实际模型；缺行/缺单价只 WARN（记账是旁路）。
     *  funded_by 跟随出资方：用用户自带 Key → user（金额照记、平台成本/预算排除），否则 platform。 */
    private void recordUsage(TaskMaterial task, long taskId, String modelName, Meter meter, boolean userFunded) {
        CatalogRow row = findLlmRow(modelName);
        if (row == null || !row.hasLlmPrice()) {
            log.warn("自测题用量未记账：model_catalog 找不到 llm 行或缺少单价（model={}，task={}）", modelName, taskId);
            return;
        }
        BigDecimal unitsIn = BigDecimal.valueOf(meter.promptTokens());
        BigDecimal unitsOut = BigDecimal.valueOf(meter.completionTokens());
        BigDecimal priceIn = Pricing.llmUnitPrice(row.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(row.priceOutPerM());
        BigDecimal amount = Pricing.amount(unitsIn, priceIn, unitsOut, priceOut);
        try {
            jdbc.update(INSERT_QUIZ_USAGE,
                    taskId, task.userId(), row.provider(), row.model(), "llm",
                    unitsIn, unitsOut, priceIn, priceOut, amount, userFunded ? "user" : "platform",
                    meter.estimated(), "quiz");
            log.info("自测题用量已记账：provider/model={}/{}，{}+{} tok，{} 元（funded_by={}，estimated={}）",
                    row.provider(), row.model(), unitsIn, unitsOut, amount,
                    userFunded ? "user" : "platform", meter.estimated());
        } catch (RuntimeException e) {
            log.warn("自测题 usage_record 写入失败（不影响生成结果）：{}", e.toString());
        }
    }

    /** 精确按模型名匹配 catalog 行（不回落最低价——那会把 pro 记成 flash 的价）。 */
    private CatalogRow findLlmRow(String modelName) {
        List<CatalogRow> rows = catalog.load("llm");
        if (rows == null || modelName == null) {
            return null;
        }
        return rows.stream().filter(row -> modelName.equalsIgnoreCase(row.model())).findFirst().orElse(null);
    }

    private static Usage usageOf(ChatResponse response) {
        try {
            return response == null || response.getMetadata() == null ? null : response.getMetadata().getUsage();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String contentOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    /** {@code provider/model} → {@code model}；裸模型名原样返回。 */
    static String bareModel(String selector) {
        if (selector == null) {
            return "";
        }
        String trimmed = selector.trim();
        int slash = trimmed.lastIndexOf('/');
        return slash >= 0 && slash < trimmed.length() - 1 ? trimmed.substring(slash + 1) : trimmed;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "null";
        }
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    private static boolean notBlank(String text) {
        return text != null && !text.isBlank();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
