package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3b：{@link AgentKnowledgeView} 的**白名单重建**。
 *
 * <p>B 多回的 debug/reason/transcript 到不了浏览器；sources 只留 {task_id, quote} 并按 task_id
 * 去重；stats 只认六个已知键；answer 缺失/为空 → 502，不喂半截数据。
 */
class AgentKnowledgeViewTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void keepsOnlyWhitelistedFields() throws Exception {
        AgentKnowledgeView view = AgentKnowledgeView.from(json("""
                {"answer":"项目预算已确认",
                 "sources":[{"task_id":951,"quote":"项目预算","turn":2,"score":0.9},
                            {"task_id":951,"quote":"重复材料"},
                            {"task_id":"952","quote":"排期已定"},
                            {"task_id":0,"quote":"零"},
                            {"task_id":"abc","quote":"非数字"}],
                 "stats":{"materials":3,"matched":2,"cited":2,"llm_calls":1,
                          "total_tokens":321,"cached":false,"latency_ms":1234},
                 "debug":"internal","reason":"english","transcript":"绝密正文"}
                """));

        assertEquals("项目预算已确认", view.answer());
        assertEquals(List.of(
                new AgentKnowledgeView.Source(951L, "项目预算"),
                new AgentKnowledgeView.Source(952L, "排期已定")), view.sources());
        assertEquals(new AgentKnowledgeView.Stats(3, 2, 2, 1, 321, false, null, null, null, null), view.stats());

        JsonNode serialized = mapper.valueToTree(view);
        assertTrue(serialized.get("debug") == null);
        assertTrue(serialized.get("reason") == null);
        assertTrue(serialized.get("transcript") == null);
    }

    @Test
    void answerAndQuoteAreClipped() throws Exception {
        String longAnswer = "答".repeat(9000);
        String longQuote = "引".repeat(300);
        AgentKnowledgeView view = AgentKnowledgeView.from(json("""
                {"answer":"%s","sources":[{"task_id":1,"quote":"%s"}]}
                """.formatted(longAnswer, longQuote)));

        assertEquals(AgentKnowledgeContract.MAX_ANSWER_CHARS, view.answer().length());
        assertEquals(AgentKnowledgeContract.MAX_QUOTE_CHARS, view.sources().get(0).quote().length());
    }

    @Test
    void missingStatsIsNullNotGuessed() throws Exception {
        AgentKnowledgeView view = AgentKnowledgeView.from(json("{\"answer\":\"ok\"}"));
        assertNull(view.stats());
        assertTrue(view.sources().isEmpty());
    }

    @Test
    void nonArraySourcesMeansEmpty() throws Exception {
        AgentKnowledgeView view = AgentKnowledgeView.from(
                json("{\"answer\":\"ok\",\"sources\":\"not-an-array\"}"));
        assertTrue(view.sources().isEmpty());
    }

    @Test
    void rejectsBadPayloadsWith502() {
        for (String body : new String[]{"[]", "{}", "{\"answer\":\"\"}", "{\"answer\":1}"}) {
            ApiException e = assertThrows(ApiException.class, () -> AgentKnowledgeView.from(json(body)));
            assertEquals(502, e.getStatus());
            assertEquals("AGENT_BAD_RESPONSE", e.getCode());
        }
        ApiException nullNode = assertThrows(ApiException.class, () -> AgentKnowledgeView.from(null));
        assertEquals(502, nullNode.getStatus());
    }

    private JsonNode json(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}