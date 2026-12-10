package com.meetingnotes.web.internal;

import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P5-C1：独立鉴权过滤器的**鉴权/归属/路由/limit** 行为矩阵。
 * 覆盖：未配置 token（503）、缺/错 token、公网 IP、10/172/127 网段通过、X-User-Id 缺失/非法、
 * 用户不存在、跨用户 404、路径与方法、siblings limit 边界。
 */
class AgentAuthFilterTest extends AgentFilterTestSupport {

    /* ---------------- 鉴权顺序：禁用 → 网段 → token ---------------- */

    @Test
    void tokenNotConfiguredIs503EvenWithoutToken() throws Exception {
        properties.setToken("");
        mvc.perform(get("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AGENT_INTERNAL_DISABLED"));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("AGENT_INTERNAL_DISABLED"));
        verify(controller, never()).requireUser(anyLong());
    }

    @Test
    void missingTokenIs401() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
    }

    @Test
    void emptyTokenHeaderIsTreatedAsMissing() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", ""))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
    }

    @Test
    void wrongTokenIs403() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", "nope")
                        .header("X-User-Id", "2"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(controller, never()).requireUser(anyLong());
    }

    @Test
    void publicSourceIs403EvenWithValidToken() throws Exception {
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9").with(remote("203.0.113.9")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9").with(remote("8.8.8.8")))
                .andExpect(status().isForbidden());
        verify(controller, never()).requireUser(anyLong());
    }

    @Test
    void allowedRangesPass() throws Exception {
        when(controller.task(TASK_ID, USER_ID)).thenReturn(meta());
        for (String ip : List.of("10.1.2.3", "172.20.5.6", "127.0.0.1")) {
            mvc.perform(authedGet("/api/v1/internal/agent/tasks/9").with(remote(ip)))
                    .andExpect(status().isOk());
        }
        verify(controller, times(3)).task(TASK_ID, USER_ID);
    }

    /* ---------------- X-User-Id 与归属 ---------------- */

    @Test
    void missingUserIdIs400() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
    }

    @Test
    void malformedUserIdIs400Not500() throws Exception {
        for (String raw : List.of("abc", "0x10", "12345678901234567890", "-1")) {
            mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", TOKEN)
                            .header("X-User-Id", raw))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
    }

    @Test
    void unknownUserIs404() throws Exception {
        Mockito.doThrow(new ApiException(404, "TASK_NOT_FOUND", "任务不存在")).when(controller).requireUser(7L);
        mvc.perform(get("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "7"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
    }

    @Test
    void crossUserTaskIs404() throws Exception {
        when(controller.task(TASK_ID, USER_ID)).thenThrow(new ApiException(404, "TASK_NOT_FOUND", "任务 9 不存在"));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
    }

    @Test
    void malformedTaskIdIs400Not500() throws Exception {
        for (String raw : List.of("abc", "12345678901234567890", "0x9", "9223372036854775808")) {
            mvc.perform(authedGet("/api/v1/internal/agent/tasks/" + raw))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
    }

    @Test
    void longMaxTaskIdIsParsedAndOnlyFailsOwnershipCheck() throws Exception {
        // Long.MAX 是合法 id 形状：必须走到查询（404），而不是 400 参数错误
        String max = String.valueOf(Long.MAX_VALUE);
        when(controller.task(Long.MAX_VALUE, USER_ID))
                .thenThrow(new ApiException(404, "TASK_NOT_FOUND", "任务不存在"));
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/" + max))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
    }

    /* ---------------- 常量时间比较 ---------------- */

    @Test
    void constantTimeCompareIsExact() {
        org.junit.jupiter.api.Assertions.assertTrue(AgentAuthFilter.constantTimeEquals(TOKEN, TOKEN));
        org.junit.jupiter.api.Assertions.assertFalse(AgentAuthFilter.constantTimeEquals(TOKEN, TOKEN + "x"));
        org.junit.jupiter.api.Assertions.assertFalse(AgentAuthFilter.constantTimeEquals(TOKEN, ""));
    }

    /* ---------------- 路由与方法 ---------------- */

    @Test
    void unknownInternalPathIs404() throws Exception {
        mvc.perform(authedGet("/api/v1/internal/agent/nope"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    void nonGetIs405() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/tasks/9").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "2"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    /* ---------------- P5-C2：POST /agent/chat 复用同一道闸 ---------------- */

    @Test
    void chatMissingTokenIs401() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/chat").contentType("application/json")
                        .header("X-User-Id", "2").content(chatBody(USER_ID, TASK_ID)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
    }

    @Test
    void chatWrongTokenIs403() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/chat").contentType("application/json")
                        .header("X-Agent-Token", "nope").header("X-User-Id", "2")
                        .content(chatBody(USER_ID, TASK_ID)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    @Test
    void chatPublicSourceIs403EvenWithValidToken() throws Exception {
        mvc.perform(authedChat(chatBody(USER_ID, TASK_ID)).with(remote("203.0.113.9")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    @Test
    void chatRequiresPost() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/chat").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "2"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void chatMissingUserHeaderIs400() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/chat").header("X-Agent-Token", TOKEN)
                        .contentType("application/json").content(chatBody(USER_ID, TASK_ID)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    @Test
    void chatEmptyBodyIs400() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/chat").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "2").contentType("application/json").content(""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    @Test
    void chatMalformedJsonIs400() throws Exception {
        mvc.perform(authedChat("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    @Test
    void chatDelegatesBodyAfterAuth() throws Exception {
        when(llmController.chat(org.mockito.ArgumentMatchers.eq(USER_ID), any()))
                .thenReturn(new AgentLlmController.ChatResponseView("你好", "deepseek-flash",
                        new AgentLlmController.UsageView(10, 5, 15), "platform"));
        mvc.perform(authedChat(chatBody(USER_ID, TASK_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("你好"))
                .andExpect(jsonPath("$.model").value("deepseek-flash"))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(10))
                .andExpect(jsonPath("$.usage.completion_tokens").value(5))
                .andExpect(jsonPath("$.usage.total_tokens").value(15))
                .andExpect(jsonPath("$.funded_by").value("platform"));
        verify(llmController).chat(org.mockito.ArgumentMatchers.eq(USER_ID), any());
    }

    @Test
    void chatUnknownUserIs404BeforeBodyDispatch() throws Exception {
        Mockito.doThrow(new ApiException(404, "TASK_NOT_FOUND", "任务不存在")).when(controller).requireUser(USER_ID);
        mvc.perform(authedChat(chatBody(USER_ID, TASK_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        verify(llmController, never()).chat(anyLong(), any());
    }

    /* ---------------- siblings limit ---------------- */

    @Test
    void siblingsDefaultLimitIsFive() throws Exception {
        when(controller.siblings(TASK_ID, USER_ID, 5)).thenReturn(List.of());
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9/siblings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        verify(controller).siblings(TASK_ID, USER_ID, 5);
    }

    @Test
    void siblingsExplicitLimitIsPassed() throws Exception {
        when(controller.siblings(TASK_ID, USER_ID, 3)).thenReturn(List.of());
        mvc.perform(authedGet("/api/v1/internal/agent/tasks/9/siblings?limit=3"))
                .andExpect(status().isOk());
        verify(controller).siblings(TASK_ID, USER_ID, 3);
    }

    @Test
    void siblingsIllegalLimitIs400() throws Exception {
        for (String raw : List.of("0", "6", "-1", "abc", "999999999999")) {
            mvc.perform(authedGet("/api/v1/internal/agent/tasks/9/siblings?limit=" + raw))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(controller, never()).siblings(anyLong(), anyLong(), anyInt());
    }

    /* ---------------- P5-C6：候选 / 写回端点复用同一道闸 ---------------- */

    @Test
    void candidatesRequiresPost() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/candidates").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "2"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        verify(todoController, never()).storeCandidates(anyLong(), any());
    }

    @Test
    void internalTodosRequiresPost() throws Exception {
        mvc.perform(get("/api/v1/internal/agent/todos").header("X-Agent-Token", TOKEN)
                        .header("X-User-Id", "2"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        verify(todoController, never()).writeTodosInternal(anyLong(), any());
    }

    @Test
    void candidatesWrongTokenIs403AndPublicIpIs403() throws Exception {
        mvc.perform(post("/api/v1/internal/agent/candidates").header("X-Agent-Token", "nope")
                        .header("X-User-Id", "2").contentType("application/json")
                        .content(candidatesBody(USER_ID, TASK_ID, "s1")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        mvc.perform(authedPost("/api/v1/internal/agent/candidates",
                        candidatesBody(USER_ID, TASK_ID, "s1")).with(remote("203.0.113.9")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(todoController, never()).storeCandidates(anyLong(), any());
    }

    @Test
    void candidatesDelegatesBodyAfterAuth() throws Exception {
        when(todoController.storeCandidates(org.mockito.ArgumentMatchers.eq(USER_ID), any()))
                .thenReturn(new AgentTodoController.StoreCandidatesResult(1));
        mvc.perform(authedPost("/api/v1/internal/agent/candidates",
                        candidatesBody(USER_ID, TASK_ID, "s1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stored").value(1));
        verify(todoController).storeCandidates(org.mockito.ArgumentMatchers.eq(USER_ID), any());
    }

    @Test
    void internalTodosDelegatesBodyAfterAuth() throws Exception {
        when(todoController.writeTodosInternal(org.mockito.ArgumentMatchers.eq(USER_ID), any()))
                .thenReturn(new AgentTodoController.WriteTodosResult(1, 0));
        mvc.perform(authedPost("/api/v1/internal/agent/todos", internalTodosBody(USER_ID, TASK_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.written").value(1))
                .andExpect(jsonPath("$.skipped").value(0));
        verify(todoController).writeTodosInternal(org.mockito.ArgumentMatchers.eq(USER_ID), any());
    }

    @Test
    void candidatesAndTodosRejectMissingUserHeader() throws Exception {
        for (String uri : List.of("/api/v1/internal/agent/candidates", "/api/v1/internal/agent/todos")) {
            mvc.perform(post(uri).header("X-Agent-Token", TOKEN)
                            .contentType("application/json")
                            .content(candidatesBody(USER_ID, TASK_ID, "s1")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(todoController, never()).storeCandidates(anyLong(), any());
        verify(todoController, never()).writeTodosInternal(anyLong(), any());
    }

    @Test
    void candidatesMalformedJsonIs400() throws Exception {
        mvc.perform(authedPost("/api/v1/internal/agent/candidates", "{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        verify(todoController, never()).storeCandidates(anyLong(), any());
    }
}