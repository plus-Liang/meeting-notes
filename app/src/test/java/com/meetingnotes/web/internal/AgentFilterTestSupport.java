package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.meetingnotes.config.AgentInternalProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.OffsetDateTime;
import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * P5-C1 过滤器单测的公共夹具：standalone MockMvc（不拉全上下文、不碰 DB）+ 固定的 token/网段/用户。
 * 真实 SQL 断言在 {@link AgentInternalDbTest}，这里只验过滤器行为与出口 JSON。
 *
 * <p>注意：**不要**在这里放嵌套 {@code @RestController}——它会被全上下文测试的组件扫描捡到，
 * 与真实 controller 的路径冲突（NoKeyStartupTest 曾因 ambiguous mapping 直接红）。本夹具用空
 * standaloneSetup：internal 请求由过滤器直接写响应，公开路径只验过滤器不接管。
 */
abstract class AgentFilterTestSupport {

    static final String TOKEN = "agent-test-token";
    static final String WRONG_TOKEN = "wrong-token-must-not-be-logged";
    static final long TASK_ID = 9L;
    static final long USER_ID = 2L;

    AgentInternalProperties properties;
    AgentInternalController controller;
    AgentRecentMaterialsController recentMaterials;
    AgentLlmController llmController;
    AgentTodoController todoController;
    ObjectMapper mapper;
    MockMvc mvc;

    @BeforeEach
    void setUpBase() {
        properties = new AgentInternalProperties();
        properties.setToken(TOKEN);
        properties.setAllowedCidrs(List.of("10.0.0.0/8", "172.16.0.0/12", "127.0.0.1"));
        controller = Mockito.mock(AgentInternalController.class);
        recentMaterials = Mockito.mock(AgentRecentMaterialsController.class);
        llmController = Mockito.mock(AgentLlmController.class);
        todoController = Mockito.mock(AgentTodoController.class);
        mapper = snakyMapper();
        mvc = MockMvcBuilders.standaloneSetup()
                .addFilters(new AgentAuthFilter(properties, controller, recentMaterials,
                        llmController, todoController, mapper))
                .build();
    }

    @AfterEach
    void tearDownBase() {
        Mockito.reset(controller, recentMaterials, llmController, todoController);
    }

    static ObjectMapper snakyMapper() {
        return JsonMapper.builder()
                .addModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
    }

    static RequestPostProcessor remote(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }

    static MockHttpServletRequestBuilder authedGet(String uri) {
        return get(uri).header("X-Agent-Token", TOKEN).header("X-User-Id", String.valueOf(USER_ID));
    }

    static MockHttpServletRequestBuilder authedChat(String body) {
        return post("/api/v1/internal/agent/chat")
                .header("X-Agent-Token", TOKEN)
                .header("X-User-Id", String.valueOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    static MockHttpServletRequestBuilder authedPost(String uri, String body) {
        return post(uri)
                .header("X-Agent-Token", TOKEN)
                .header("X-User-Id", String.valueOf(USER_ID))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    static String candidatesBody(long userId, long taskId, String sessionId) {
        return "{\"user_id\":" + userId + ",\"task_id\":" + taskId + ",\"session_id\":\"" + sessionId + "\","
                + "\"items\":[{\"agent_item_id\":\"a1\",\"who\":\"张三\",\"what\":\"提交预算\","
                + "\"when\":\"周五\",\"source_turn\":1,\"source_task_id\":null,\"confidence\":0.9}]}";
    }

    static String internalTodosBody(long userId, long taskId) {
        return "{\"user_id\":" + userId + ",\"task_id\":" + taskId
                + ",\"agent_item_ids\":[\"a1\"]}";
    }

    static String chatBody(long userId, long taskId) {
        return "{\"user_id\":" + userId + ",\"task_id\":" + taskId + ",\"messages\":[{\"role\":\"user\","
                + "\"content\":\"你好\"}],\"max_tokens\":128,\"temperature\":0.2}";
    }

    static OffsetDateTime time() {
        return OffsetDateTime.parse("2026-01-02T03:04:05Z");
    }

    static AgentInternalController.TaskMetaView meta() {
        return new AgentInternalController.TaskMetaView(9, 9, 2, "DONE", "meeting", 0.9, "周会",
                60L, time(), time());
    }
}