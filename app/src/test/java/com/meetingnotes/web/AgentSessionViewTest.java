package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-C2（t3）：{@link AgentSessionView} 的**白名单重建**（契约 §4.1/§4.2/§5.2，验收 A9/A10）。
 *
 * <p>钉住：B 多回的 {@code debug/transcript/reason/model} 一个都不进 A 的响应（含嵌套层）；
 * {@code artifact} 仅 {@code succeeded}；{@code error_code} 只认 7 条白名单；会话层文案逐字；
 * {@code source_task_ids} 只收整型、去重保序；结构不合法 → 502。
 */
class AgentSessionViewTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private JsonNode tree(AgentSessionView view) {
        return mapper.valueToTree(view);
    }

    private static AgentSessionView view(String json) throws Exception {
        return AgentSessionView.from(new ObjectMapper().readTree(json));
    }

    /* ---------------- 白名单：多余键一律丢弃 ---------------- */

    @Test
    void dropsUnknownKeysFromEveryLevel() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded","goal":"action_items",
                 "task_id":951,"attempt":1,"reused":false,
                 "debug":"stack","transcript":"整段正文","reason":"internal english reason","model":"deepseek-flash",
                 "artifact":{"summary":"一句话","notes":["n1"],
                   "transcript":"正文","debug":{},
                   "action_items":[{"id":"act-1","who":null,"what":"把方案发到群里","when":"明天",
                     "source_turn":1,"source_task_id":"951","confidence":0.8,"reason":"why",
                     "evidence":"张三说明天下午三点前发群里","time_position":"第 3 行",
                     "owner_status":"explicit","priority":"high","dependency":"等附件确认",
                     "risk":"方案未定稿","confirmation":"confirmed","internal_note":"drop"}]},
                 "source_task_ids":[920,951],"stats":{"llm_calls":1,"total_tokens":1822,"steps":4,
                   "latency_ms":42100,"debug":"x"},
                 "error_code":null,"created_at":"2026-12-14T02:11:03Z",
                 "started_at":"2026-12-14T02:11:03Z","finished_at":"2026-12-14T02:11:45Z"}
                """);

        JsonNode json = tree(view);
        for (String forbidden : List.of("debug", "transcript", "reason", "model")) {
            assertFalse(json.has(forbidden), "根级不得出现 " + forbidden);
            assertFalse(json.get("artifact").has(forbidden), "artifact 不得出现 " + forbidden);
            assertFalse(json.get("stats").has(forbidden), "stats 不得出现 " + forbidden);
            assertFalse(json.get("artifact").get("action_items").get(0).has(forbidden),
                    "action_item 不得出现 " + forbidden);
        }
        assertEquals("一句话", json.get("artifact").get("summary").asText());
        assertNull(json.get("message").asText(null), "succeeded 时 message 必须为 null");
        assertEquals(920L, json.get("source_task_ids").get(0).asLong());
        assertEquals(1, json.get("stats").get("llm_calls").asInt());

        // P1b：字段只增不减，且内部字段仍被丢弃；confirmed 在 A 边界被强制为 pending。
        JsonNode item = json.get("artifact").get("action_items").get(0);
        assertEquals("张三说明天下午三点前发群里", item.get("evidence").asText());
        assertEquals("第 3 行", item.get("time_position").asText());
        assertEquals("explicit", item.get("owner_status").asText());
        assertEquals("high", item.get("priority").asText());
        assertEquals("等附件确认", item.get("dependency").asText());
        assertEquals("方案未定稿", item.get("risk").asText());
        assertEquals("pending", item.get("confirmation").asText());
        assertFalse(item.has("internal_note"), "未知字段不得透出");
        assertFalse(item.has("conflict"), "单条会话没有 conflict 字段");
    }

    @Test
    void keepsNullWhoAndWhenInsteadOfFabricating() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded","goal":"action_items",
                 "artifact":{"summary":"s","action_items":[{"id":"a","what":"w","source_task_id":"951"}],"notes":[]},
                 "source_task_ids":[951]}
                """);

        AgentSessionView.ActionItem item = view.artifact().actionItems().get(0);
        assertNull(item.who());
        assertNull(item.when());
        assertNull(item.sourceTurn());
        assertEquals("951", item.sourceTaskId());
        assertEquals(951L, view.sourceTaskIds().get(0));
        // P1b：字段缺失时全部 null/默认 pending，不补造。
        assertNull(item.evidence());
        assertNull(item.timePosition());
        assertNull(item.ownerStatus());
        assertNull(item.priority());
        assertNull(item.dependency());
        assertNull(item.risk());
        assertEquals("pending", item.confirmation());
    }

    @Test
    void invalidActionEnumsBecomeNullAndTextIsClipped() throws Exception {
        String longEvidence = "证".repeat(260);
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded",
                 "artifact":{"summary":"s","action_items":[{"id":"a","what":"w",
                   "source_task_id":"951","evidence":"%s",
                   "owner_status":"boss","priority":"urgent",
                   "confirmation":"confirmed"}],"notes":[]}}
                """.formatted(longEvidence));

        AgentSessionView.ActionItem item = view.artifact().actionItems().get(0);
        assertEquals(200, item.evidence().length());
        assertNull(item.ownerStatus());
        assertNull(item.priority());
        assertEquals("pending", item.confirmation());
    }

    /* ---------------- artifact 只给 succeeded ---------------- */

    @Test
    void hidesArtifactUnlessSucceeded() throws Exception {
        AgentSessionView failed = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"failed",
                 "artifact":{"summary":"半截产物"},"error_code":"TOOL_FAILED"}
                """);
        assertNull(failed.artifact(), "failed 会话不得外露产物");
        assertEquals("读取材料或调用模型失败，本次没能完成", failed.message());
        assertEquals("TOOL_FAILED", failed.errorCode());
    }

    /* ---------------- 会话层 error_code 白名单与逐字文案 ---------------- */

    @Test
    void mapsEveryWhitelistedErrorCodeToFixedCopy() throws Exception {
        assertEquals("这个材料需要的步骤太多，本次没能完成", failedMessage("STEP_LIMIT"));
        assertEquals("处理超时，本次没能完成", failedMessage("TIMEOUT"));
        assertEquals("读取材料或调用模型失败，本次没能完成", failedMessage("TOOL_FAILED"));
        assertEquals("模型输出格式不符合要求，本次没能完成", failedMessage("SCHEMA_INVALID"));
        assertEquals("额度用完，处理中断", failedMessage("AGENT_QUOTA_EXCEEDED"));
        assertEquals("模型不可用，处理中断", failedMessage("MODEL_UNAVAILABLE"));
        assertEquals("你的 Key 不可用，处理中断", failedMessage("BYOK_UNAVAILABLE"));
    }

    @Test
    void dropsErrorMessageAndCodeWhenCodeIsNull() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"failed","error_code":null}
                """);
        assertNull(view.errorCode());
        assertEquals(AgentSessionContract.MSG_SESSION_FAILED_GENERIC, view.message());
    }

    /* ---------------- 严格白名单：白名单外的码不透传 ---------------- */

    @Test
    void replacesUnknownErrorCodeWithGenericCopy() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"failed","error_code":"B_INTERNAL_500"}
                """);
        assertNull(view.errorCode(), "白名单外的内部码不得进浏览器");
        assertEquals(AgentSessionContract.MSG_SESSION_FAILED_GENERIC, view.message());
    }

    @Test
    void neverLeaksSessionErrorCodeOnRunningOrSucceeded() throws Exception {
        AgentSessionView running = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"running","error_code":"TIMEOUT"}
                """);
        assertNull(running.errorCode());
        assertNull(running.message());
    }

    /* ---------------- source_task_ids / stats ---------------- */

    @Test
    void filtersNonNumericSourcesDeduplicatesAndPreservesOrder() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded",
                 "source_task_ids":[920,"951","abc",920,951]}
                """);
        assertEquals(List.of(920L, 951L), view.sourceTaskIds());
    }

    @Test
    void missingStatsSourceIdsAndTimestampsStayNull() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"queued"}
                """);
        assertNull(view.stats());
        assertNull(view.attempt());
        assertNull(view.reused());
        assertNull(view.goal());
        assertNull(view.taskId());
        assertNull(view.startedAt());
        assertTrue(view.sourceTaskIds().isEmpty());
        assertNull(view.quota());
    }

    /* ---------------- 结构不合法 → 502 ---------------- */

    @Test
    void rejectsNonObjectBody() {
        ApiException e = assertThrows(ApiException.class, () -> AgentSessionView.from(null));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    @Test
    void rejectsMissingSessionId() {
        ApiException e = assertThrows(ApiException.class,
                () -> view("{\"status\":\"queued\"}"));
        assertEquals(502, e.getStatus());
    }

    @Test
    void rejectsUnknownStatusInsteadOfGuessing() {
        ApiException e = assertThrows(ApiException.class,
                () -> view("{\"session_id\":\"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c\",\"status\":\"done\"}"));
        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }

    @Test
    void withQuotaKeepsEveryOtherField() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"queued","goal":"weekly"}
                """).withQuota(new AgentSessionView.Quota(12L, 30L, 18L));

        assertNotNull(view.quota());
        assertEquals(18L, view.quota().remaining());
        assertEquals("weekly", view.goal());
        assertEquals("queued", view.status());
    }

    /* ---------------- P0 多选：artifact.sources 白名单 ---------------- */

    @Test
    void keepsOnlyValidSourcesAndNormalizesTurns() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded","goal":"ask",
                 "task_id":null,
                 "artifact":{"summary":"两条材料的共同点…","action_items":[],"notes":[],
                   "sources":[
                     {"task_id":951,"turn":2,"quote":"预算周五前给","score":0.9},
                     {"task_id":"952","turn":0,"quote":"客户反馈"},
                     {"task_id":0,"turn":1},
                     {"task_id":951,"turn":2,"quote":"重复项"},
                     {"task_id":null,"turn":1}
                   ]}}
                """);

        List<AgentSessionView.Source> sources = view.artifact().sources();
        assertEquals(2, sources.size(), "非法 task_id、重复项必须丢弃");
        assertEquals(951L, sources.get(0).taskId());
        assertEquals(2, sources.get(0).turn());
        assertEquals("预算周五前给", sources.get(0).quote());
        assertEquals(952L, sources.get(1).taskId());
        assertNull(sources.get(1).turn(), "turn=0 不是合法段号 → 无段号，不编");
        assertNull(view.taskId(), "多选会话没有单一锚点材料");
    }

    @Test
    void artifactWithoutSourcesKeepsEmptyList() throws Exception {
        AgentSessionView view = view("""
                {"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","status":"succeeded",
                 "artifact":{"summary":"一句话","action_items":[],"notes":[]}}
                """);

        assertTrue(view.artifact().sources().isEmpty());
    }

    private String failedMessage(String code) throws Exception {
        AgentSessionView view = view("{\"session_id\":\"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c\",\"status\":\"failed\","
                + "\"error_code\":\"" + code + "\"}");
        assertEquals(code, view.errorCode());
        return view.message();
    }
}