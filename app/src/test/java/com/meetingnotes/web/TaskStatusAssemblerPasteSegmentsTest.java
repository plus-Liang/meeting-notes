package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-DETAIL：任务详情（{@code GET /api/v1/tasks/{id}}）对 PASTE 任务的 segments 派生。
 *
 * <p>卡面口径（全部锁定）：
 * <ul>
 *   <li>PASTE 文本「张三：…\n李四：…」→ 详情 segments 每段有 speaker/line/text，start/end 为 null；</li>
 *   <li>无说话人前缀的行 → speaker=null（不猜）；line 仍是原文 1-based 行号；</li>
 *   <li>空 transcript（null/空白）与 {@code segments=[]} 三态清楚：null 保持 null、[] 保持 []，不派生；</li>
 *   <li>派生只进响应、不写库（task_result.segments 仍为 NULL）；</li>
 *   <li>音频任务已有 segments 原样返回（start/end 数值不变，speaker/line 为 null）；</li>
 *   <li>响应里除既有顶层 transcript 外，派生段不额外回传 transcript/raw_text 原文。</li>
 * </ul>
 *
 * <p>H2 夹具与 {@link TaskStatusAgentCandidatesTest} 同口径（jsonb 列建 TEXT），验证 SQL 方向与装配；
 * 真 PostgreSQL + HTTP 的响应示例由真实 PASTE 任务 944 的只读调用覆盖。
 */
class TaskStatusAssemblerPasteSegmentsTest {

    private static final String URL = "jdbc:h2:mem:taskstatuspaste;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long USER = 1L;

    private static final String PASTE_TRANSCRIPT = "张三：预算要冻结到年底\n李四：延迟因为供应商";

    private JdbcTemplate jdbc;
    private TaskStatusAssembler assembler;
    private ObjectMapper snaky;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        for (String ddl : schema()) {
            jdbc.execute(ddl);
        }
        assembler = new TaskStatusAssembler(jdbc, new ObjectMapper());
        snaky = JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
    }

    @Test
    void pasteDetailDerivesSpeakerAndLineWithoutFakeTimes() throws Exception {
        long id = insertTask("PASTE", "DONE", PASTE_TRANSCRIPT, null);

        TaskStatusResponse response = assembler.assemble(id, USER);
        JsonNode json = snaky.readTree(snaky.writeValueAsString(response));
        JsonNode segments = json.path("segments");

        assertTrue(segments.isArray() && segments.size() == 2, "PASTE 两行 → 两段： " + segments);
        assertSegment(segments.get(0), null, null, "预算要冻结到年底", "张三", 1);
        assertSegment(segments.get(1), null, null, "延迟因为供应商", "李四", 2);
        assertEquals("张三", response.segments().get(0).speaker(), "派生段说话人");
        assertEquals(1, response.segments().get(0).line().intValue(), "line 是原文 1-based 行号");
        assertNull(response.segments().get(0).start(), "PASTE 无时间轴 → start 必须是 null（不编）");
        assertNull(response.segments().get(0).end(), "PASTE 无时间轴 → end 必须是 null（不编）");
        assertFalse(json.toString().contains("\"raw_text\""), "派生不得把正文原文另起字段：" + json);

        String storedSegments = jdbc.queryForObject(
                "SELECT segments FROM task_result WHERE task_id = ?", String.class, id);
        assertNull(storedSegments, "派生只在响应里，绝不写回 task_result.segments");
    }

    @Test
    void lineWithoutSpeakerPrefixKeepsSpeakerNull() {
        long id = insertTask("PASTE", "DONE", "这是一段没有说话人的正文\n张三：收到", null);

        TaskStatusResponse response = assembler.assemble(id, USER);
        List<TaskStatusResponse.SegmentView> segments = response.segments();

        assertEquals(2, segments.size());
        assertNull(segments.get(0).speaker(), "无「前缀：」的行不猜说话人 → null");
        assertEquals("这是一段没有说话人的正文", segments.get(0).text());
        assertEquals(1, segments.get(0).line().intValue(), "无前缀行也占原文行号");
        assertEquals("张三", segments.get(1).speaker());
        assertEquals(2, segments.get(1).line().intValue());
    }

    @Test
    void emptyTranscriptAndEmptySegmentsKeepTheirDistinctThreeStates() throws Exception {
        long nulls = insertTask("PASTE", "DONE", null, null);
        long blanks = insertTask("PASTE", "DONE", "   \n\t", null);
        long emptyArray = insertTask("AUDIO", "DONE", "", "[]");

        assertTrue(jsonOf(nulls).path("segments").isNull(), "transcript=null 且无段 → segments=null（旧任务/无段）");
        assertTrue(jsonOf(blanks).path("segments").isNull(), "空白 transcript 不派生 → segments=null");
        JsonNode empty = jsonOf(emptyArray).path("segments");
        assertTrue(empty.isArray() && empty.isEmpty(), "静音音频 segments=[] 保持空数组，不派生");
        List<TaskStatusResponse.SegmentView> emptyStored = assembler.segments("[]", "");
        assertTrue(emptyStored != null && emptyStored.isEmpty(), "空数组 + 空转写 → 仍是 []（不是 null）");
    }

    @Test
    void emptyStoredSegmentsWithTranscriptDerives() {
        long id = insertTask("PASTE", "DONE", PASTE_TRANSCRIPT, "[]");

        List<TaskStatusResponse.SegmentView> segments = assembler.assemble(id, USER).segments();

        assertEquals(2, segments.size(), "库列是空数组但 transcript 非空 → 仍派生（brief 的 null/空口径）");
        assertEquals("张三", segments.get(0).speaker());
    }

    @Test
    void audioSegmentsMappingDoesNotRegress() throws Exception {
        String audio = "[{\"start\":0.12,\"end\":3.45,\"text\":\"大家好，我们开始。\"}]";
        long id = insertTask("AUDIO", "DONE", PASTE_TRANSCRIPT, audio);

        JsonNode segments = jsonOf(id).path("segments");

        assertEquals(1, segments.size(), "已有 segments 原样返回，不派生、不追加");
        assertSegment(segments.get(0), 0.12, 3.45, "大家好，我们开始。", null, null);
        assertEquals(List.of("start", "end", "text", "speaker", "line"), keys(segments.get(0)),
                "元素键只增 speaker/line，键序 start/end/text/speaker/line");
        assertTrue(segments.get(0).get("speaker").isNull(), "音频任务不伪造 speaker");
        assertTrue(segments.get(0).get("line").isNull(), "音频任务不伪造 line");
    }

    @Test
    void brokenStoredSegmentsDegradeToNullThenDeriveFromTranscript() {
        long broken = insertTask("PASTE", "DONE", PASTE_TRANSCRIPT, "{坏 JSON");
        long brokenWithoutTranscript = insertTask("PASTE", "DONE", null, "{坏 JSON");

        assertEquals(2, assembler.assemble(broken, USER).segments().size(),
                "坏 JSON 降级 null 后按 transcript 派生（不 500）");
        assertNull(assembler.assemble(brokenWithoutTranscript, USER).segments(),
                "坏 JSON + 空 transcript → null（旧降级口径不变）");
    }

    @Test
    void runningTaskHasNoTranscriptAndNoDerivedSegments() throws Exception {
        // SQL 只在 DONE 时选 transcript：RUNNING 任务即便库里有转写，也不能派生（不提前暴露）
        long id = insertTask("PASTE", "RUNNING", PASTE_TRANSCRIPT, null);

        assertTrue(jsonOf(id).path("segments").isNull(), "非 DONE → transcript 不返回，segments 也不派生");
    }

    /* ---------------- 断言与夹具 ---------------- */

    private JsonNode jsonOf(long id) throws Exception {
        return snaky.readTree(snaky.writeValueAsString(assembler.assemble(id, USER)));
    }

    private static void assertSegment(JsonNode seg, Double start, Double end,
                                      String text, String speaker, Integer line) {
        JsonNode startNode = seg.get("start");
        JsonNode endNode = seg.get("end");
        if (start == null) {
            assertTrue(startNode.isNull(), "start 必须是 null（不编时间）： " + seg);
        } else {
            assertEquals(start, startNode.asDouble(), 1e-9, "音频 start 数值不回归");
        }
        if (end == null) {
            assertTrue(endNode.isNull(), "end 必须是 null（不编时间）： " + seg);
        } else {
            assertEquals(end, endNode.asDouble(), 1e-9, "音频 end 数值不回归");
        }
        assertEquals(text, seg.get("text").asText());
        if (speaker == null) {
            assertTrue(seg.get("speaker").isNull(), "speaker 未知 → null（不伪造）");
        } else {
            assertEquals(speaker, seg.get("speaker").asText());
        }
        if (line == null) {
            assertTrue(seg.get("line").isNull(), "line 未知 → null（不伪造）");
        } else {
            assertEquals(line, seg.get("line").asInt());
        }
        assertFalse(seg.has("transcript"), "段内不得再带 transcript 原文");
    }

    private static List<String> keys(JsonNode node) {
        List<String> keys = new ArrayList<>();
        Iterator<String> it = node.fieldNames();
        it.forEachRemaining(keys::add);
        return keys;
    }

    private long insertTask(String sourceType, String status, String transcript, String segmentsJson) {
        String hash = java.util.UUID.randomUUID().toString().replace("-", "");
        jdbc.update("INSERT INTO task (user_id, source_type, source_uri, content_hash, duration_sec, size_bytes, "
                        + "status, attempts, labels, favorite, display_name, scene, scene_confidence) "
                        + "VALUES (?, ?, ?, ?, NULL, NULL, ?, 0, '[]', FALSE, NULL, 'meeting', NULL)",
                USER, sourceType, "s3://meetingnotes/tasks/" + hash + ".txt", hash, status);
        Long id = jdbc.queryForObject("SELECT id FROM task WHERE content_hash = ?", Long.class, hash);
        assertNotNull(id);
        jdbc.update("INSERT INTO task_result (task_id, transcript, summary, todos, keywords, keypoints, ai_tier, "
                        + "template, segments) VALUES (?, ?, '摘要', '[]', '[]', '[]', 'EXTRACTIVE', 'meeting', ?)",
                id, transcript, segmentsJson);
        return id;
    }

    private static String[] schema() {
        return new String[]{
                "CREATE TABLE task ("
                        + "id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "user_id BIGINT NOT NULL DEFAULT 1, source_type VARCHAR(16) NOT NULL, source_uri TEXT, "
                        + "content_hash VARCHAR(64) NOT NULL, duration_sec INT, size_bytes BIGINT, "
                        + "status VARCHAR(16) NOT NULL, attempts INT NOT NULL DEFAULT 0, error_code VARCHAR(64), "
                        + "callback_url TEXT, created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                        + "deleted_at TIMESTAMP WITH TIME ZONE, display_name VARCHAR(120), labels TEXT, "
                        + "favorite BOOLEAN NOT NULL DEFAULT FALSE, scene VARCHAR(16), scene_confidence NUMERIC(4,3), "
                        + "asr_model TEXT, llm_model TEXT, model_selection_snapshot TEXT, "
                        + "slice_done INT, slice_total INT)",
                "CREATE TABLE task_result ("
                        + "task_id BIGINT PRIMARY KEY, transcript TEXT, transcript_punctuated TEXT, summary TEXT, "
                        + "todos TEXT, keywords TEXT, speaker_map TEXT, keypoints TEXT, segments TEXT, "
                        + "scene_output TEXT, quiz TEXT, agent_candidates TEXT, ai_title TEXT, ai_tier VARCHAR(16), "
                        + "template VARCHAR(32), created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE dead_letter (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT, reason TEXT, payload TEXT, "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())",
                "CREATE TABLE usage_record (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, provider VARCHAR(64) NOT NULL, "
                        + "model VARCHAR(64) NOT NULL, kind VARCHAR(16) NOT NULL, units_in NUMERIC NOT NULL, "
                        + "units_out NUMERIC NOT NULL DEFAULT 0, unit_price_in NUMERIC NOT NULL, "
                        + "unit_price_out NUMERIC NOT NULL DEFAULT 0, amount_cny NUMERIC NOT NULL, "
                        + "funded_by VARCHAR(16) NOT NULL, estimated BOOLEAN NOT NULL DEFAULT FALSE, "
                        + "source VARCHAR(16) NOT NULL DEFAULT 'task', "
                        + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now())"
        };
    }
}