package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1a：{@link AgentMergeView} 的白名单重建。
 *
 * <p>钉住：合并五个顶层字段；{@code conflict} 只认布尔；action_item 缺 what 丢弃；
 * 来源按 (task_id,turn) 去重且 task_id 必须为正；多余键/内部字段不透出。
 */
class AgentMergeViewTest {

    private final ObjectMapper mapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

    private static AgentMergeView view(String json) throws Exception {
        return AgentMergeView.from(new ObjectMapper().readTree(json));
    }

    @Test
    void keepsContractFieldsAndDropsInternalOrExtraKeys() throws Exception {
        AgentMergeView view = view("""
                {"summary":"合并摘要","reason":"internal","transcript":"正文",
                 "action_items":[
                   {"id":"a1","who":"张三","what":"提交预算","when":"周五","source_turn":1,
                    "source_task_id":"951","confidence":0.9,"conflict":true,"reason":"x"},
                   {"id":"bad","what":"   ","source_task_id":"951"}
                 ],
                 "sources":[{"task_id":951,"turn":1,"quote":"q","debug":"x"},
                            {"task_id":"949","turn":0},{"task_id":0,"turn":1}],
                 "notes":["n1","  "],
                 "stats":{"sessions":2,"action_items":1,"conflicts":1,"sources":2}}
                """);

        JsonNode json = mapper.valueToTree(view);
        assertEquals(5, json.size());
        for (String forbidden : new String[]{"reason", "transcript", "debug"}) {
            assertFalse(json.has(forbidden), "根级不得出现 " + forbidden);
        }
        assertEquals("合并摘要", json.get("summary").asText());
        JsonNode item = json.get("action_items").get(0);
        assertTrue(item.get("conflict").asBoolean());
        assertEquals(8, item.size());
        assertEquals(2, json.get("sources").size());
        assertEquals(949L, json.get("sources").get(1).get("task_id").asLong());
        assertTrue(json.get("sources").get(1).get("turn").isNull());
        assertEquals(1, json.get("notes").size());
        assertEquals(2, json.get("stats").get("sessions").asInt());
        assertEquals(1, json.get("stats").get("conflicts").asInt());
    }

    @Test
    void defaultsMissingOptionalFieldsInsteadOfFabricating() throws Exception {
        AgentMergeView view = view("{\"summary\":\"s\"}");

        assertTrue(view.actionItems().isEmpty());
        assertTrue(view.sources().isEmpty());
        assertTrue(view.notes().isEmpty());
        assertNull(view.stats());
    }

    @Test
    void capsSourcesAt24AndSkipsNonPositiveTaskIds() throws Exception {
        StringBuilder sources = new StringBuilder("[");
        for (int i = 0; i < 30; i++) {
            if (i > 0) {
                sources.append(',');
            }
            sources.append("{\"task_id\":").append(951 + i).append(",\"turn\":null}");
        }
        sources.append("]");

        AgentMergeView view = view("{\"summary\":\"s\",\"sources\":" + sources + "}");

        assertEquals(24, view.sources().size());
        assertEquals(951L, view.sources().get(0).taskId());
    }

    @Test
    void rejectsNonObjectWith502() {
        ApiException e = assertThrows(ApiException.class, () -> AgentMergeView.from(null));

        assertEquals(502, e.getStatus());
        assertEquals("AGENT_BAD_RESPONSE", e.getCode());
    }
}