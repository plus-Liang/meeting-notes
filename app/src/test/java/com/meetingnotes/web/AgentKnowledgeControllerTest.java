package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * P3b：{@link AgentKnowledgeController} 的**就绪失败与装配**（公开代理面）。
 *
 * <p>钉住：请求体白名单（含 user_id 必拒）、问题 1..500、8KB 上限、身份只取 {@link UserContext}、
 * 透传 trim 后的问题、成功响应 {@code no-store}；转发/错误码矩阵在 {@link AgentProxyClientTest}。
 */
@ExtendWith(MockitoExtension.class)
class AgentKnowledgeControllerTest {

    private static final long USER = 7L;

    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private AgentKnowledgeProxyClient proxy;
    @Mock
    private HttpServletRequest request;

    private AgentKnowledgeController controller;

    @BeforeEach
    void setUp() {
        UserContext.set(USER);
        controller = new AgentKnowledgeController(proxy);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void forwardsTrimmedQuestionForTheLoggedInUserWithNoStore() {
        AgentKnowledgeView view = new AgentKnowledgeView(
                "项目预算已确认",
                List.of(new AgentKnowledgeView.Source(951L, "项目预算")),
                new AgentKnowledgeView.Stats(3, 2, 1, 1, 321, false, null, null, null, null));
        when(proxy.askKnowledge(USER, "项目进展如何")).thenReturn(view);

        ResponseEntity<?> response = controller.ask(json("{\"question\":\"  项目进展如何  \"}"), request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(view, response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        verify(proxy).askKnowledge(USER, "项目进展如何");
    }

    @Test
    void rejectsNonObjectBodyAndMissingQuestion() {
        for (String body : new String[]{null, "", "[]", "\"x\"", "{}", "{\"question\":1}"}) {
            ApiException e = assertThrows(ApiException.class,
                    () -> controller.ask(body == null ? null : json(body), request));
            assertEquals(400, e.getStatus());
            assertEquals("INVALID_PARAM", e.getCode());
        }
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsExtraKeysIncludingUserId() {
        ApiException e = assertThrows(ApiException.class,
                () -> controller.ask(json("{\"question\":\"q\",\"user_id\":7}"), request));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertTrue(!e.getMessage().contains("user_id"), "不回显用户输入全文");
        verifyNoInteractions(proxy);
    }

    @Test
    void rejectsBlankAndTooLongQuestion() {
        for (String question : new String[]{"", "   ", "x".repeat(501)}) {
            String body = mapper.createObjectNode().put("question", question).toString();
            ApiException e = assertThrows(ApiException.class, () -> controller.ask(json(body), request));
            assertEquals(400, e.getStatus());
            assertEquals("INVALID_PARAM", e.getCode());
        }
        verifyNoInteractions(proxy);
    }

    @Test
    void acceptsExactlyFiveHundredChars() {
        when(proxy.askKnowledge(USER, "x".repeat(500))).thenReturn(
                new AgentKnowledgeView("ok", List.of(), null));
        ResponseEntity<?> response = controller.ask(
                json(mapper.createObjectNode().put("question", "x".repeat(500)).toString()), request);
        assertEquals(200, response.getStatusCode().value());
    }

    @Test
    void rejectsBodyOverEightKilobytes() {
        when(request.getContentLengthLong()).thenReturn(8193L);
        ApiException e = assertThrows(ApiException.class,
                () -> controller.ask(json("{\"question\":\"q\"}"), request));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        verifyNoInteractions(proxy);
    }

    @Test
    void proxyErrorsPropagateUnchanged() {
        when(proxy.askKnowledge(USER, "q")).thenThrow(
                new ApiException(503, "MODEL_UNAVAILABLE", "当前没有可用模型，请稍后重试"));
        ApiException e = assertThrows(ApiException.class,
                () -> controller.ask(json("{\"question\":\"q\"}"), request));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
    }

    private JsonNode json(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }
}