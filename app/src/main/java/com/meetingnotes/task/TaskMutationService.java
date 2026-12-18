package com.meetingnotes.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.meetingnotes.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * T3.5 写端点服务层：改词回流。纯 DB 操作（无 AI 依赖），事务内完成。
 *
 * <p>jsonb 铁律（契约定死）：keywords 一律**读出 → Java 侧结构化改写 → 序列化 → 参数化写回**；
 * 禁止用 SQL {@code replace()} 改 jsonb（right_text 含引号/反斜杠时会产出非法 JSON 或改到键名）。
 * transcript/summary 虽是纯文本列，也统一走 Java 侧替换——替换计数（口径 e）与替换动作同源，不会数改不一致。
 *
 * <p>替换顺序（口径 a）：corrections 按 wrong_text 长度降序逐条应用（防"章总"/"章总经理"重叠二次替换），
 * 每条只扫一遍，不做循环替换。
 */
@Service
public class TaskMutationService {

    /** 文本长度上限（wrong_text/right_text 同列 VARCHAR(128)，留余量按 100 卡）。 */
    static final int MAX_TEXT_CHARS = 100;
    /** 单次改词条数上限。 */
    static final int MAX_CORRECTIONS = 50;

    private final JdbcTemplate jdbc;
    private final GlossaryRepository glossaryRepository;
    private final ObjectMapper mapper = new ObjectMapper();

    public TaskMutationService(JdbcTemplate jdbc, GlossaryRepository glossaryRepository) {
        this.jdbc = jdbc;
        this.glossaryRepository = glossaryRepository;
    }

    /** 一条改词（wrong → right；均 trim 后非空、≤100 字、不相等，校验在 {@link #validateCorrections}）。 */
    public record Correction(String wrongText, String rightText) {
    }

    record TaskTexts(String transcript, String summary, String keywordsRaw) {
    }

    /** 替换结果：三处新文本 + 分段计数（口径 e）。keywords 为库内 null 时保持 null。 */
    record ReplaceOutcome(String transcript, String summary, String keywordsJson,
                          int transcriptHits, int summaryHits, int keywordElementHits) {
    }

    public record CorrectionOutcome(long taskId, int replacedCount, List<GlossaryRepository.Entry> glossary) {
    }

    /** 改词回流（事务）：替换本任务文本 → glossary upsert（每条都写，含 replaced=0 的条目——口径 c）。 */
    @Transactional
    public CorrectionOutcome applyCorrections(long taskId, long userId, List<Correction> corrections) {
        validateCorrections(corrections);
        requireTask(taskId, userId);
        TaskTexts texts = loadTexts(taskId);
        ReplaceOutcome outcome = applyAll(texts, corrections);
        jdbc.update("""
                UPDATE task_result SET transcript = ?, summary = ?, keywords = ?::jsonb
                WHERE task_id = ?
                """, outcome.transcript(), outcome.summary(), outcome.keywordsJson(), taskId);
        List<GlossaryRepository.Entry> entries = new ArrayList<>();
        for (Correction correction : corrections) {
            entries.add(glossaryRepository.upsert(userId, correction.wrongText(), correction.rightText()));
        }
        int replacedCount = outcome.transcriptHits() + outcome.summaryHits() + outcome.keywordElementHits();
        return new CorrectionOutcome(taskId, replacedCount, entries);
    }

    // ---- 校验 ----

    private void validateCorrections(List<Correction> corrections) {
        if (corrections == null || corrections.isEmpty()) {
            throw new ApiException(400, "INVALID_PARAM", "corrections 不能为空");
        }
        if (corrections.size() > MAX_CORRECTIONS) {
            throw new ApiException(400, "INVALID_PARAM", "单次最多 " + MAX_CORRECTIONS + " 条改词");
        }
        for (Correction c : corrections) {
            String wrong = c.wrongText() == null ? "" : c.wrongText().trim();
            String right = c.rightText() == null ? "" : c.rightText().trim();
            if (wrong.isEmpty() || right.isEmpty()) {
                throw new ApiException(400, "INVALID_PARAM", "wrong_text/right_text 不能为空");
            }
            if (wrong.length() > MAX_TEXT_CHARS || right.length() > MAX_TEXT_CHARS) {
                throw new ApiException(400, "INVALID_PARAM", "wrong_text/right_text 不能超过 " + MAX_TEXT_CHARS + " 字");
            }
            if (wrong.equals(right)) {
                throw new ApiException(400, "INVALID_PARAM", "wrong_text 不能与 right_text 相同");
            }
        }
    }

    private void requireTask(long taskId, long userId) {
        // T4.96/C7-4：回收站任务不可变更（改词）——deleted_at IS NULL，命中即 404（口径与详情一致）
        List<Long> ids = jdbc.queryForList("SELECT id FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                Long.class, taskId, userId);
        if (ids.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
    }

    private TaskTexts loadTexts(long taskId) {
        List<TaskTexts> rows = jdbc.query("""
                SELECT transcript, summary, keywords::text AS keywords
                FROM task_result WHERE task_id = ?
                """, (rs, i) -> new TaskTexts(rs.getString("transcript"), rs.getString("summary"),
                rs.getString("keywords")), taskId);
        if (rows.isEmpty()) {
            throw new ApiException(400, "INVALID_PARAM", "任务没有可修改的结果数据");
        }
        TaskTexts texts = rows.get(0);
        if (texts.transcript() == null || texts.transcript().isBlank()) {
            throw new ApiException(400, "INVALID_PARAM", "任务没有可替换的转写文本");
        }
        return texts;
    }

    // ---- 纯替换逻辑（package-private 供单测；无 DB 依赖） ----

    static ReplaceOutcome applyAll(TaskTexts texts, List<Correction> corrections) {
        List<Correction> ordered = corrections.stream()
                .sorted(Comparator.comparingInt((Correction c) -> c.wrongText().length()).reversed())
                .toList();
        String transcript = texts.transcript();
        String summary = texts.summary();
        JsonNode keywords = parseOrNull(texts.keywordsRaw());
        int transcriptHits = 0;
        int summaryHits = 0;
        int keywordHits = 0;
        for (Correction c : ordered) {
            String wrong = c.wrongText();
            String right = c.rightText();
            transcriptHits += countOccurrences(transcript, wrong);
            transcript = transcript.replace(wrong, right);
            if (summary != null) {
                summaryHits += countOccurrences(summary, wrong);
                summary = summary.replace(wrong, right);
            }
            if (keywords != null && keywords.isArray()) {
                ArrayNode array = (ArrayNode) keywords;
                for (int i = 0; i < array.size(); i++) {
                    JsonNode element = array.get(i);
                    if (element.isTextual() && element.asText().contains(wrong)) {
                        keywordHits++;
                        array.set(i, TextNode.valueOf(element.asText().replace(wrong, right)));
                    }
                }
            }
        }
        return new ReplaceOutcome(transcript, summary,
                keywords == null ? null : keywords.toString(),
                transcriptHits, summaryHits, keywordHits);
    }

    private static JsonNode parseOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return new ObjectMapper().readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /** 非重叠出现次数（与 String.replace 的单遍语义一致，计数口径 e）。 */
    static int countOccurrences(String text, String word) {
        if (text == null || word.isEmpty()) {
            return 0;
        }
        int count = 0;
        int index = 0;
        while ((index = text.indexOf(word, index)) >= 0) {
            count++;
            index += word.length();
        }
        return count;
    }
}