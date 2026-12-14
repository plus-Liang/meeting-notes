package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1a：{@link AgentSessionList} 的白名单重建。
 *
 * <p>钉住：只保留 7 个契约字段；reason/transcript/debug 不透出；摘要 <=120；坏条目跳过；
 * 列表体结构不合法 → 502 {@code AGENT_BAD_RESPONSE}。
 */
class AgentSessionListTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private static AgentSessionList list(String json) throws Exception {
        return AgentSessionList.from(new ObjectMapper().readTree(json));
    }

    @Test
    void keepsOnlyContractFieldsAndDropsInternalKeys() throws Exception {
        AgentSessionList list = list("""
                {"items":[{"session_id":"6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c","goal":"action_items",
                  "status":"succeeded","source_task_ids":[951,"949",951,0],
                  "created_at":"2026-12-14T02:11:03Z","summary":"一句话","has_action_items":true,
                  "reason":"internal","transcript":"正文","debug":{}}]}
                """);

        JsonNode json = mapper.valueToTree(list);
        JsonNode item = json.get("items").get(0);
        assertEquals(7, item.size());
        for (String forbidden : List.of("reason", "transcript", "debug")) {
            assertFalse(item.has(forbidden), "不得出现 " + forbidden);
        }
        assertEquals("6f1c6f1c6f1c6f1c6f1c6f1c6f1c6f1c", item.get("session_id").asText());
        assertEquals(2, item.get("source_task_ids").size());
        assertEquals(951L, item.get("source_task_ids").get(0).asLong());
        assertEquals(949L, item.get("source_task_ids").get(1).asLong());
        assertTrue(item.get("has_action_items").asBoolean());
    }

    @Test
    void truncatesOverlongSummaryTo120CharsIncludingEllipsis() throws Exception {
        String summary = "字".repeat(300);
        String sessionId = "a".repeat(32);
        AgentSessionList list = list("{\"items\":[{\"session_id\":\"" + sessionId
                + "\",\"goal\":\"weekly\",\"status\":\"succeeded\",\"summary\":\"" + summary + "\"}]}");

        String actual = list.items().get(0).summary();
        assertEquals(120, actual.length());
        assertTrue(actual.endsWith("…"));
    }

    @Test
    void skipsMalformedItemsButKeepsValidOnes() throws Exception {
        AgentSessionList list = list("""
                {"items":[
                  {"session_id":"","goal":"weekly","status":"succeeded"},
                  {"session_id":"%s","goal":"weekly","status":"unknown"},
                  {"session_id":"%s","goal":"weekly","status":"succeeded","summary":"ok"}
                ]}
                """.formatted("a".repeat(32), "b".repeat(32)));

        assertEquals(1, list.items().size());
        assertEquals("ok", list.items().get(0).summary());
    }

    @Test
    void rejectsNonObjectOrMissingItemsWith502() {
        ApiException notObject = assertThrows(ApiException.class,
                () -> AgentSessionList.from(new ObjectMapper().readTree("[]")));
        ApiException missing = assertThrows(ApiException.class,
                () -> AgentSessionList.from(new ObjectMapper().readTree("{}")));

        assertEquals(502, notObject.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", notObject.getCode());
        assertEquals(502, missing.getStatus());
        assertEquals(AgentSessionContract.MSG_AGENT_BAD_RESPONSE, missing.getMessage());
    }
}