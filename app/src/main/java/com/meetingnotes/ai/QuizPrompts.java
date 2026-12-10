package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * P3-C2 / D-269：自测题提示词、输出解析与落库 JSON 组装（纯函数，无 DB / 无 Spring）。
 *
 * <p>口径写死：
 * <ul>
 *   <li>一次 3 题，题干 + 答案必填、解析可选；答案必须来自材料，不得编造（与结构化同一条反编造纪律）；</li>
 *   <li>材料 = 摘要 + 要点 + 场景结构化结果 + 转写节选；空字段不占提示词，转写截断保护预算；</li>
 *   <li>解析容错散文/```json 围栏（复用 {@link JsonExtractor}）；坏 JSON / 非对象 / 非数组 → 空列表，
 *       由调用方按「输出不可用」处理，**不覆盖已有 quiz**；</li>
 *   <li>落库形状 {@code {"questions":[{"question","answer","explanation"?}]}}。</li>
 * </ul>
 */
public final class QuizPrompts {

    private static final Logger log = LoggerFactory.getLogger(QuizPrompts.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一次生成的题数（任务卡写死）。 */
    public static final int QUESTION_COUNT = 3;
    /** 喂给模型的转写上限（结构化结果优先，转写只做补充）。 */
    public static final int MAX_TRANSCRIPT_CHARS = 6000;
    private static final int MAX_KEYPOINTS_CHARS = 2000;
    private static final int MAX_SCENE_OUTPUT_CHARS = 3000;

    private static final String PROMPT_HEAD = """
            你是自测题出题助手。请根据下面的材料生成 3 道自测题，只输出**一个**严格的 JSON 对象
            （不要输出任何其它文字或代码块标记）：
            {"questions": [{"question": "题干", "answer": "答案", "explanation": "可选解析"}]}
            要求：
            1. 正好 3 题，覆盖材料里的核心知识点；
            2. question 与 answer 都必须来自材料，不得编造；答案要具体、可核对；
            3. explanation 可选：有依据就写清依据，没有就省略该字段；
            4. 除 JSON 外不要输出任何文字。
            材料：
            """;

    /** 解析后的单题（与落库/响应结构同构）。 */
    public record ParsedQuestion(String question, String answer, String explanation) {
    }

    private QuizPrompts() {
    }

    /** 材料 = 摘要 + 要点 + 场景结构化结果 + 转写节选；空字段不占提示词。 */
    public static String build(String summary, String keypoints, String sceneOutput, String transcript) {
        StringBuilder material = new StringBuilder();
        if (notBlank(summary)) {
            material.append("摘要：").append(summary.trim()).append('\n');
        }
        if (notBlank(keypoints)) {
            material.append("要点（JSON）：").append(limit(keypoints, MAX_KEYPOINTS_CHARS)).append('\n');
        }
        if (notBlank(sceneOutput)) {
            material.append("场景结构化结果（JSON）：").append(limit(sceneOutput, MAX_SCENE_OUTPUT_CHARS)).append('\n');
        }
        if (notBlank(transcript)) {
            material.append("转写全文（节选）：\n").append(limit(transcript, MAX_TRANSCRIPT_CHARS));
        }
        return PROMPT_HEAD + material;
    }

    /** 解析模型输出（容错围栏/散文）：只收题干+答案都非空的题；坏 JSON → 空列表。 */
    public static List<ParsedQuestion> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            String candidate = JsonExtractor.extract(raw);
            JsonNode root = candidate == null ? null : MAPPER.readTree(candidate);
            if (root == null || !root.isObject()) {
                return List.of();
            }
            JsonNode array = root.path("questions");
            if (!array.isArray()) {
                array = root.path("quiz").path("questions");
            }
            if (!array.isArray()) {
                return List.of();
            }
            List<ParsedQuestion> questions = new ArrayList<>();
            for (JsonNode item : array) {
                String question = text(item, "question");
                String answer = text(item, "answer");
                if (question != null && answer != null) {
                    questions.add(new ParsedQuestion(question, answer, text(item, "explanation")));
                }
            }
            return questions;
        } catch (Exception e) {
            log.warn("自测题输出不是合法 JSON：{}", e.toString());
            return List.of();
        }
    }

    /** 落库/响应 JSON：{"questions":[{question,answer,explanation?}]}。 */
    public static String toJson(List<ParsedQuestion> questions) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode array = root.putArray("questions");
        for (ParsedQuestion question : questions) {
            ObjectNode item = array.addObject();
            item.put("question", question.question());
            item.put("answer", question.answer());
            if (question.explanation() != null) {
                item.put("explanation", question.explanation());
            }
        }
        try {
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("自测题序列化失败", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            return null;
        }
        return value.asText().trim();
    }

    private static String limit(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "\n……（后文省略）";
    }

    private static boolean notBlank(String text) {
        return text != null && !text.isBlank();
    }
}