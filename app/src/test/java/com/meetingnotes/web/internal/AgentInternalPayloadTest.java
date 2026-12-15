package com.meetingnotes.web.internal;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.meetingnotes.web.ApiTokenFilter;
import com.meetingnotes.web.KeypointView;
import com.meetingnotes.web.TodoItemView;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P5-C1：internal 端点的**出口字段**（与公开同名）、隐私（无 transcript/Key）、与公开过滤器互不干扰，
 * 以及 token 不进日志。
 */
class AgentInternalPayloadTest extends AgentFilterTestSupport {

    @Test
    void metaResponseFields() throws Exception {
        when(controller.task(TASK_ID, USER_ID)).thenReturn(meta());
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task_id").value(9))
                .andExpect(jsonPath("$.id").value(9))
                .andExpect(jsonPath("$.user_id").value(2))
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.scene").value("meeting"))
                .andExpect(jsonPath("$.scene_confidence").value(0.9))
                .andExpect(jsonPath("$.display_name").value("周会"))
                .andExpect(jsonPath("$.duration_sec").value(60))
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(jsonPath("$.updated_at").exists())
                .andExpect(jsonPath("$.transcript").doesNotExist())
                .andExpect(content().string(not(containsString("transcript"))));
    }

    @Test
    void resultResponseFieldsWithoutTranscript() throws Exception {
        var sceneOutput = mapper.readTree("{\"outline\":[\"一\"]}");
        when(controller.result(TASK_ID, USER_ID)).thenReturn(new AgentInternalController.TaskResultView(
                9, "meeting", "摘要", List.of(new KeypointView("要点", "说明")),
                List.of(new TodoItemView("待办", "张三", "周五", false)), sceneOutput, time()));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9/result"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task_id").value(9))
                .andExpect(jsonPath("$.scene").value("meeting"))
                .andExpect(jsonPath("$.summary").value("摘要"))
                .andExpect(jsonPath("$.keypoints[0].title").value("要点"))
                .andExpect(jsonPath("$.todos[0].action").value("待办"))
                .andExpect(jsonPath("$.todos[0].done").value(false))
                .andExpect(jsonPath("$.scene_output.outline[0]").value("一"))
                .andExpect(jsonPath("$.created_at").exists())
                .andExpect(jsonPath("$.transcript").doesNotExist())
                .andExpect(content().string(not(containsString("transcript"))));
    }

    @Test
    void siblingsResponseFieldsWithoutTranscript() throws Exception {
        when(controller.siblings(TASK_ID, USER_ID, 5)).thenReturn(List.of(
                new AgentInternalController.SiblingView(7, "meeting", "上次摘要",
                        List.of(new TodoItemView("跟进", null, null, true)), time())));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9/siblings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].task_id").value(7))
                .andExpect(jsonPath("$[0].scene").value("meeting"))
                .andExpect(jsonPath("$[0].summary").value("上次摘要"))
                .andExpect(jsonPath("$[0].todos[0].action").value("跟进"))
                .andExpect(jsonPath("$[0].created_at").exists())
                .andExpect(jsonPath("$[0].transcript").doesNotExist())
                .andExpect(content().string(not(containsString("transcript"))));
    }

    /* ---------------- 与公开过滤器互不干扰 ---------------- */

    @Test
    void internalIsShortCircuitedBeforePublicFilterAndPublicStillRequiresBearer() throws Exception {
        JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
        MockMvc both = MockMvcBuilders.standaloneSetup()
                .addFilters(new AgentAuthFilter(properties, controller, recentMaterials,
                                llmController, todoController, mapper),
                        new ApiTokenFilter("public-token", jdbc, mapper))
                .build();
        // internal 无 token：必须是 Agent 的 401 码（若穿透到公开过滤器会是 UNAUTHORIZED）
        both.perform(get("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
        // internal 带 Agent 凭据：不要求 Bearer，直接由 Agent 过滤器处理
        when(controller.task(TASK_ID, USER_ID)).thenReturn(meta());
        both.perform(authedGet("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isOk());
        // 公开端点仍由公开过滤器把关
        both.perform(get("/api/v1/tasks"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void nonInternalPathsDoNotEnterAgentFilter() throws Exception {
        // 空 standaloneSetup：无 handler → 容器级 404 且响应体为空；若被 Agent 过滤器接管，
        // 会返回本项目的 JSON 错误体（code=NOT_FOUND）。据此证明前缀边界。
        mvc.perform(get("/api/v1/internalx/tasks/9"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(""));
        verify(controller, never()).requireUser(anyLong());
    }

    /* ---------------- token 不进日志 ---------------- */

    @Test
    void tokenNeverAppearsInLogs() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(AgentAuthFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", WRONG_TOKEN)
                            .header("X-User-Id", "2"))
                    .andExpect(status().isForbidden());
            when(controller.task(TASK_ID, USER_ID)).thenThrow(new IllegalStateException("boom"));
            mvc.perform(authedGet("/api/v1/internal/agent/tasks/9"))
                    .andExpect(status().isInternalServerError());
        } finally {
            logger.detachAppender(appender);
        }
        for (ILoggingEvent event : appender.list) {
            String line = event.getFormattedMessage();
            org.junit.jupiter.api.Assertions.assertFalse(line.contains(WRONG_TOKEN), "错误 token 不得进日志");
            org.junit.jupiter.api.Assertions.assertFalse(line.contains(TOKEN), "正确 token 不得进日志");
        }
    }
}