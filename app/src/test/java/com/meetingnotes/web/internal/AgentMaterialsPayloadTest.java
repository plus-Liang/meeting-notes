package com.meetingnotes.web.internal;

import com.meetingnotes.web.KeypointView;
import com.meetingnotes.web.TodoItemView;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P6-C1：材料列表的**出口契约 + 鉴权闸**（standalone MockMvc：过滤器直写响应，不碰 DB）。
 * 真实 SQL（只 DONE / 用户隔离 / scene / 排序 / segments→snippets）在 {@link AgentMaterialsDbTest}。
 */
class AgentMaterialsPayloadTest extends AgentFilterTestSupport {

    private static String url() {
        return "/api/v1/internal/agent/materials";
    }

    @Test
    void materialsResponseFieldsWithoutTranscript() throws Exception {
        when(controller.materials(USER_ID, "meeting", 50)).thenReturn(new AgentInternalController.MaterialsView(List.of(
                new AgentInternalController.MaterialView(926, "meeting", "摘要",
                        List.of(new KeypointView("要点", "说明")),
                        List.of(new AgentInternalController.SnippetView("结构化片段", "张三", 1, 0.0, 10.0, false)),
                        List.of(new TodoItemView("待办", "张三", "周五", false)), time()))));
        mvc.perform(authedGet(url() + "?scene=meeting&limit=50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].task_id").value(926))
                .andExpect(jsonPath("$.items[0].scene").value("meeting"))
                .andExpect(jsonPath("$.items[0].summary").value("摘要"))
                .andExpect(jsonPath("$.items[0].keypoints[0].title").value("要点"))
                .andExpect(jsonPath("$.items[0].snippets[0].text").value("结构化片段"))
                .andExpect(jsonPath("$.items[0].snippets[0].speaker").value("张三"))
                .andExpect(jsonPath("$.items[0].snippets[0].line").value(1))
                .andExpect(jsonPath("$.items[0].snippets[0].start").value(0.0))
                .andExpect(jsonPath("$.items[0].snippets[0].end").value(10.0))
                .andExpect(jsonPath("$.items[0].todos[0].action").value("待办"))
                .andExpect(jsonPath("$.items[0].todos[0].done").value(false))
                .andExpect(jsonPath("$.items[0].updated_at").exists())
                .andExpect(jsonPath("$.items[0].transcript").doesNotExist())
                .andExpect(jsonPath("$.items[0].raw_text").doesNotExist())
                .andExpect(content().string(not(containsString("transcript"))));
    }

    @Test
    void defaultsAreAllScenesAndLimitTwenty() throws Exception {
        when(controller.materials(USER_ID, null, 20))
                .thenReturn(new AgentInternalController.MaterialsView(List.of()));
        MvcResult result = mvc.perform(authedGet(url()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty())
                .andReturn();
        assertTrue(result.getResponse().getContentAsString().contains("\"items\":[]"), "空结果必须是 {\"items\":[]}");
        verify(controller).materials(USER_ID, null, 20);
    }

    @Test
    void blankSceneAndExplicitUpperBoundAreAccepted() throws Exception {
        when(controller.materials(USER_ID, null, 100))
                .thenReturn(new AgentInternalController.MaterialsView(List.of()));
        mvc.perform(authedGet(url() + "?scene=&limit=100"))
                .andExpect(status().isOk());
        when(controller.materials(USER_ID, "meeting", 1))
                .thenReturn(new AgentInternalController.MaterialsView(List.of()));
        mvc.perform(authedGet(url() + "?scene=MEETING&limit=1"))
                .andExpect(status().isOk());
        verify(controller).materials(USER_ID, "meeting", 1);
    }

    @Test
    void invalidLimitIs400() throws Exception {
        for (String limit : List.of("0", "101", "-1", "abc", "1.5")) {
            mvc.perform(authedGet(url() + "?limit=" + limit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(controller, never()).materials(anyLong(), any(), anyInt());
    }

    @Test
    void invalidSceneIs400() throws Exception {
        for (String scene : List.of("podcast", "interview", "unknown")) {
            mvc.perform(authedGet(url() + "?scene=" + scene))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(controller, never()).materials(anyLong(), any(), anyInt());
    }

    @Test
    void missingTokenIs401() throws Exception {
        mvc.perform(get(url()).with(remote("10.1.2.3")).header("X-User-Id", "2"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
        verify(controller, never()).materials(anyLong(), any(), anyInt());
    }

    @Test
    void sourceOutsideCidrIs403() throws Exception {
        mvc.perform(get(url()).with(remote("8.8.8.8"))
                        .header("X-Agent-Token", TOKEN).header("X-User-Id", "2"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(controller, never()).materials(anyLong(), any(), anyInt());
    }
}