package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.web.internal.AgentTodoController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P5-C6：公开端点 {@code POST /api/v1/tasks/{id}/agent-todos} 的归属/空选择口径。
 *
 * <p>浏览器不能带 {@code X-Agent-Token}，所以公开端点只认登录用户 token：
 * 本人 → 交给共享写回服务；非本人 → 404 TASK_NOT_FOUND；空选择/空 body → 400 INVALID_PARAM。
 */
class TaskAgentTodoControllerTest {

    private static final String URL = "jdbc:h2:mem:taskagenttodo;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final long OWNER = 2L;
    private static final long OTHER = 3L;
    private static final long TASK = 9L;

    private JdbcTemplate jdbc;
    private TaskAgentTodoController controller;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, "
                + "deleted_at TIMESTAMP WITH TIME ZONE)");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, agent_candidates TEXT, todos TEXT)");
        jdbc.update("INSERT INTO task (id, user_id) VALUES (?, ?)", TASK, OWNER);
        jdbc.update("INSERT INTO task_result (task_id, agent_candidates, todos) VALUES (?, NULL, NULL)", TASK);
        controller = new TaskAgentTodoController(new AgentTodoController(jdbc, new com.fasterxml.jackson.databind.ObjectMapper()));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void otherUserGets404EvenThoughTaskExists() {
        UserContext.set(OTHER);
        ApiException e = assertThrows(ApiException.class,
                () -> controller.write(TASK, new TaskAgentTodoController.AgentTodoWriteRequest(List.of("a1"))));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }

    @Test
    void emptySelectionIs400() {
        UserContext.set(OWNER);
        ApiException e = assertThrows(ApiException.class,
                () -> controller.write(TASK, new TaskAgentTodoController.AgentTodoWriteRequest(List.of())));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertThrows(ApiException.class, () -> controller.write(TASK, null));
    }

    @Test
    void ownerDelegatesToSharedWriteBack() {
        UserContext.set(OWNER);
        AgentTodoController shared = mock(AgentTodoController.class);
        when(shared.writeSelected(TASK, OWNER, List.of("a1", "a2")))
                .thenReturn(new AgentTodoController.WriteTodosResult(2, 0));
        TaskAgentTodoController c = new TaskAgentTodoController(shared);

        AgentTodoController.WriteTodosResult result =
                c.write(TASK, new TaskAgentTodoController.AgentTodoWriteRequest(List.of("a1", "a2")));

        assertEquals(2, result.written());
        assertEquals(0, result.skipped());
        verify(shared).writeSelected(TASK, OWNER, List.of("a1", "a2"));
    }
}