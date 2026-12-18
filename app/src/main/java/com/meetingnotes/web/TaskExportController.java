package com.meetingnotes.web;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 导出 Markdown（T3.7 / US-2；T3.9 从 {@link TaskController} 整体抽出；T4.17 增「要点」节；
 * T4.18 增 include 选择）：节顺序固定（摘要/关键词/要点/转写），只输出被选中的节。
 * include 合法值固定 4 个；未知值 → 400 INVALID_PARAM（消息列合法值）；省略 → 默认
 * 全部四节 summary,keywords,keypoints,transcript；include 为空/全空 → 400。
 * format 目前只支持 md；任务不存在 → 404；无内容（未 DONE/transcript 空）→ 400。
 *
 * <p>T4.27：单条渲染抽为 {@link #render}（静态、无状态），{@link TaskZipExportController} 的
 * zip 端点复用同一实现，保证 zip 内 md 与单条导出**逐字节一致**。
 */
@RestController
@RequestMapping("/api/v1")
public class TaskExportController {


    /** include 合法值（固定节序）；由 {@link TaskMarkdownExporter} 的节常量派生，防两处漂移。 */
    private static final List<String> VALID_INCLUDE = List.of(TaskMarkdownExporter.SECTION_SUMMARY,
            TaskMarkdownExporter.SECTION_KEYWORDS, TaskMarkdownExporter.SECTION_KEYPOINTS,
            TaskMarkdownExporter.SECTION_TRANSCRIPT);

    private final JdbcTemplate jdbc;
    /** F-10：导出解析用的单例 ObjectMapper（此前每行 new，属技术债）。 */
    private final ObjectMapper mapper;

    public TaskExportController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    @GetMapping("/tasks/{id}/export")
    public ResponseEntity<String> export(@PathVariable("id") long id,
                                         @RequestParam(name = "format", required = false) String format,
                                         @RequestParam(name = "include", required = false) String include) {
        if ("srt".equals(format)) {
            return exportSrt(id);
        }
        if (!"md".equals(format)) {
            throw new ApiException(400, "INVALID_PARAM", "format 只支持 md / srt");
        }
        RenderedExport rendered = render(id, UserContext.current(), jdbc, mapper, parseInclude(include));
        if (rendered.skipReason() != null) {
            throw exportError(id, rendered.skipReason());
        }
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                .header("Content-Disposition", contentDisposition(id, rendered.displayName()))
                .body(rendered.markdown());
    }

    /**
     * 字幕导出（D-399）：用转写分段（{@code segments}：start/end/text）生成 SubRip。
     *
     * <p>文本粘贴导入的材料没有时间轴 → 400 并说明原因（不伪造时间轴）；任务不存在/非本人 → 404。
     */
    private ResponseEntity<String> exportSrt(long id) {
        List<SrtRow> rows = jdbc.query("""
                SELECT t.status, r.segments::text AS segments, t.display_name
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """, (rs, i) -> new SrtRow(rs.getString("status"), rs.getString("segments"),
                rs.getString("display_name")), id, UserContext.current());
        if (rows.isEmpty()) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + id + " 不存在");
        }
        SrtRow row = rows.get(0);
        if (!"DONE".equals(row.status())) {
            throw new ApiException(400, "INVALID_PARAM", "任务还没有完成，暂时不能导出字幕");
        }
        if (row.segments() == null || row.segments().isBlank()) {
            throw new ApiException(400, "INVALID_PARAM",
                    "这份材料没有时间轴（文本粘贴导入的没有分段），无法导出字幕；可以改导 Markdown/文本");
        }
        String srt;
        try {
            srt = TaskSrtExporter.export(mapper.readTree(row.segments()));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "INVALID_PARAM", "这份材料的转写分段没有可用文本，无法导出字幕");
        } catch (Exception e) {
            throw new ApiException(400, "INVALID_PARAM", "这份材料的转写分段格式异常，无法导出字幕");
        }
        return ResponseEntity.ok()
                .contentType(new MediaType("application", "x-subrip", StandardCharsets.UTF_8))
                .header("Content-Disposition", contentDisposition(id, row.displayName(), "srt"))
                .body(srt);
    }

    /**
     * 单条导出 Content-Disposition（T4.43）：有展示名 → {@code filename}（纯 ASCII 时）+
     * {@code filename*}（RFC 5987 UTF-8 百分号编码，中文文件名可落盘）；无展示名 → 维持
     * {@code task-<id>.md} 原口径。文件名安全化见 {@link TaskZipExportController#sanitizeExportBase}。
     */
    static String contentDisposition(long id, String displayName) {
        return contentDisposition(id, displayName, "md");
    }

    /** 带扩展名的 Content-Disposition（md / srt 共用同一套安全化与 RFC 5987 编码）。 */
    static String contentDisposition(long id, String displayName, String extension) {
        String base = TaskZipExportController.sanitizeExportBase(displayName);
        if (base == null) {
            return "attachment; filename=\"task-" + id + "." + extension + "\"";
        }
        String encoded = java.net.URLEncoder.encode(base, StandardCharsets.UTF_8)
                .replace("+", "%20");
        boolean asciiSafe = base.matches("[\\x20-\\x7E]+") && !base.contains("\"") && !base.contains("\\");
        String fallback = asciiSafe ? base : "task-" + id;
        return "attachment; filename=\"" + fallback + "." + extension + "\"; filename*=UTF-8''"
                + encoded + "." + extension;
    }

    /** 单条渲染结果：markdown 非空 = 成功（entryName 为 zip 条目名）；否则 skipReason ∈ NOT_FOUND / NO_CONTENT。
     *  T4.43：displayName 随行返回（单条导出 Content-Disposition 优先用它）。 */
    record RenderedExport(String markdown, String entryName, String skipReason, String displayName) {
    }

    /** 字幕导出行：status + segments（JSON 文本）+ display_name。 */
    record SrtRow(String status, String segments, String displayName) {
    }

    /** 导出行（T4.27 提升为类级：zip 测试可构造；source_uri 供 zip 条目名；T4.43 增 display_name）。
     *  display_name 是 task 列（用户展示名，T4.43/V9），与 source_uri 溯源无关。 */
    record ExportRow(String status, String transcript, String summary,
                     String keywords, String keypoints,
                     String transcriptPunctuated, String sourceUri, String displayName) {
    }

    /**
     * T4.27：单条导出渲染——单条端点与 zip 端点**共用同一实现**，保证 zip 内 md 与单条导出逐字节一致。
     * skipReason：NOT_FOUND（不存在/非本人）/ NO_CONTENT（未 DONE 或 transcript 空）。
     */
    static RenderedExport render(long id, long userId, JdbcTemplate jdbc, ObjectMapper mapper, Set<String> sections) {
        List<ExportRow> rows = jdbc.query("""
                SELECT t.status,
                       CASE WHEN t.status = 'DONE' THEN r.transcript END AS transcript,
                       r.summary, r.keywords::text AS keywords,
                       r.keypoints::text AS keypoints, r.transcript_punctuated, t.source_uri,
                       t.display_name
                FROM task t
                LEFT JOIN task_result r ON r.task_id = t.id
                WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL
                """, (rs, i) -> new ExportRow(rs.getString("status"), rs.getString("transcript"),
                rs.getString("summary"), rs.getString("keywords"),
                rs.getString("keypoints"), rs.getString("transcript_punctuated"), rs.getString("source_uri"),
                rs.getString("display_name")),
                id, userId);
        if (rows.isEmpty()) {
            return new RenderedExport(null, null, "NOT_FOUND", null);
        }
        ExportRow row = rows.get(0);
        if (row.transcript() == null || row.transcript().isBlank()) {
            return new RenderedExport(null, null, "NO_CONTENT", null);
        }
        List<String> keywords = null;
        List<KeypointView> keypoints = null;
        try {
            if (row.keywords() != null && !row.keywords().isBlank()) {
                keywords = mapper.readValue(row.keywords(), new TypeReference<List<String>>() { });
            }
            JsonNode kpNode = row.keypoints() == null || row.keypoints().isBlank()
                    ? null : mapper.readTree(row.keypoints());
            if (kpNode != null && kpNode.isArray()) {
                keypoints = KeypointView.listFrom(kpNode);
            }
        } catch (Exception e) {
            keywords = null;
            keypoints = null;
        }
        String markdown = TaskMarkdownExporter.export(sections, row.summary(), keywords, keypoints,
                transcriptForExport(row.transcriptPunctuated(), row.transcript()));
        return new RenderedExport(markdown,
                TaskZipExportController.zipEntryName(id, row.sourceUri(), row.displayName()),
                null, row.displayName());
    }

    private static ApiException exportError(long id, String skipReason) {
        if ("NOT_FOUND".equals(skipReason)) {
            return new ApiException(404, "TASK_NOT_FOUND", "任务 " + id + " 不存在");
        }
        return new ApiException(400, "INVALID_PARAM", "任务没有可导出的内容（未完成或无转写文本）");
    }

    /**
     * include 解析（T4.18）：参数**省略**（null） → 默认全部四节；
     * **传了但为空/全空（逗号/空白）** → 400；未知值 → 400（消息列合法值）。
     * 返回按**固定节序**排列的选择集。
     */
    static Set<String> parseInclude(String include) {
        if (include == null) {
            return new LinkedHashSet<>(List.of(TaskMarkdownExporter.SECTION_SUMMARY,
                    TaskMarkdownExporter.SECTION_KEYWORDS, TaskMarkdownExporter.SECTION_KEYPOINTS,
                    TaskMarkdownExporter.SECTION_TRANSCRIPT));
        }
        Set<String> picked = new LinkedHashSet<>();
        for (String part : include.split(",")) {
            String value = part.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (!VALID_INCLUDE.contains(value)) {
                throw new ApiException(400, "INVALID_PARAM",
                        "include 只允许 " + String.join(",", VALID_INCLUDE));
            }
            picked.add(value);
        }
        if (picked.isEmpty()) {
            throw new ApiException(400, "INVALID_PARAM",
                    "include 不能为空，合法值：" + String.join(",", VALID_INCLUDE));
        }
        Set<String> ordered = new LinkedHashSet<>();
        for (String key : VALID_INCLUDE) {
            if (picked.contains(key)) {
                ordered.add(key);
            }
        }
        return ordered;
    }

    /**
     * 导出转写节文本（T4.18）：有 AI 标点文本则按句换行（。！？!? 切句、保留标点在句尾）；
     * 无则原样返回原始转写。空 → 空串（节内写（无）由导出器处理）。
     */
    static String transcriptForExport(String punctuated, String raw) {
        String source = punctuated != null && !punctuated.isBlank() ? punctuated : raw;
        if (source == null || source.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            current.append(c);
            if ("。！？!?".indexOf(c) >= 0) {
                appendSentence(out, current);
            }
        }
        if (!current.isEmpty()) {
            appendSentence(out, current);
        }
        return out.toString().trim();
    }

    private static void appendSentence(StringBuilder out, StringBuilder sentence) {
        String trimmed = sentence.toString().trim();
        if (!trimmed.isEmpty()) {
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(trimmed);
        }
        sentence.setLength(0);
    }
}
