package com.meetingnotes.web.internal;

import com.meetingnotes.web.KeypointView;
import org.junit.jupiter.api.Test;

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
 * P3b：知识库 recent 端点的**出口契约 + 鉴权闸**（standalone MockMvc，不碰 DB）。
 *
 * <p>真 SQL（DONE/未删/用户隔离/排序/limit/q/title/segments）在
 * {@link AgentKnowledgeRecentDbTest}；这里钉住路径、默认参数、白名单字段与 400/401/403。
 */
class AgentKnowledgeRecentPayloadTest extends AgentFilterTestSupport {

    private static String url() {
        return "/api/v1/internal/agent/materials/recent";
    }

    @Test
    void recentResponseHasOnlyWhitelistedFieldsAndNoTranscript() throws Exception {
        when(recentMaterials.recent(USER_ID, null, 50)).thenReturn(
                new AgentRecentMaterialsController.RecentMaterialsView(List.of(
                        new AgentRecentMaterialsController.RecentMaterialView(
                                926,
                                "项目周会",
                                "摘要",
                                List.of(new KeypointView("要点", "说明")),
                                List.of(new AgentInternalController.SnippetView("结构化片段", null, null,
                                        0.0, 10.0, null)),
                                java.time.OffsetDateTime.parse("2026-12-01T10:00:00+08:00"),
                                java.time.OffsetDateTime.parse("2026-12-02T10:00:00+08:00")))));
        mvc.perform(authedGet(url()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].task_id").value(926))
                .andExpect(jsonPath("$.items[0].title").value("项目周会"))
                .andExpect(jsonPath("$.items[0].summary").value("摘要"))
                .andExpect(jsonPath("$.items[0].keypoints[0].title").value("要点"))
                .andExpect(jsonPath("$.items[0].snippets[0].text").value("结构化片段"))
                .andExpect(jsonPath("$.items[0].scene").doesNotExist())
                // D-404：时间字段现在按白名单返回，供 B 侧"按时间找材料"使用
                .andExpect(jsonPath("$.items[0].created_at").exists())
                .andExpect(jsonPath("$.items[0].updated_at").exists())
                .andExpect(jsonPath("$.items[0].transcript").doesNotExist())
                .andExpect(jsonPath("$.items[0].raw_text").doesNotExist())
                .andExpect(content().string(not(containsString("transcript"))));
    }

    @Test
    void defaultsAreLimitFiftyWithoutKeyword() throws Exception {
        when(recentMaterials.recent(USER_ID, null, 50))
                .thenReturn(new AgentRecentMaterialsController.RecentMaterialsView(List.of()));
        String body = mvc.perform(authedGet(url()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isArray())
                .andExpect(jsonPath("$.items").isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertTrue(body.contains("\"items\":[]"), "空结果必须是 {\"items\":[]}：" + body);
        verify(recentMaterials).recent(USER_ID, null, 50);
    }

    @Test
    void qAndLimitAreForwarded() throws Exception {
        when(recentMaterials.recent(USER_ID, "项目", 10))
                .thenReturn(new AgentRecentMaterialsController.RecentMaterialsView(List.of()));
        mvc.perform(authedGet(url()).param("q", "项目").param("limit", "10"))
                .andExpect(status().isOk());
        verify(recentMaterials).recent(USER_ID, "项目", 10);
    }

    @Test
    void blankQMeansNoKeyword() throws Exception {
        when(recentMaterials.recent(USER_ID, null, 50))
                .thenReturn(new AgentRecentMaterialsController.RecentMaterialsView(List.of()));
        mvc.perform(authedGet(url()).param("q", "   "))
                .andExpect(status().isOk());
        verify(recentMaterials).recent(USER_ID, null, 50);
    }

    @Test
    void invalidLimitIs400() throws Exception {
        for (String limit : List.of("0", "51", "-1", "abc", "1.5", "100")) {
            mvc.perform(authedGet(url() + "?limit=" + limit))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        }
        verify(recentMaterials, never()).recent(anyLong(), any(), anyInt());
    }

    @Test
    void tooLongQIs400() throws Exception {
        String q = "a".repeat(101);
        mvc.perform(authedGet(url() + "?q=" + q))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
        verify(recentMaterials, never()).recent(anyLong(), any(), anyInt());
    }

    @Test
    void missingTokenIs401() throws Exception {
        mvc.perform(get(url()).with(remote("10.1.2.3")).header("X-User-Id", "2"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AGENT_TOKEN_REQUIRED"));
        verify(recentMaterials, never()).recent(anyLong(), any(), anyInt());
    }

    @Test
    void sourceOutsideCidrIs403() throws Exception {
        mvc.perform(get(url()).with(remote("8.8.8.8"))
                        .header("X-Agent-Token", TOKEN).header("X-User-Id", "2"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AGENT_FORBIDDEN"));
        verify(recentMaterials, never()).recent(anyLong(), any(), anyInt());
    }

    @Test
    void onlyGetIsAllowed() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post(url()).with(remote("10.1.2.3"))
                        .header("X-Agent-Token", TOKEN).header("X-User-Id", "2"))
                .andExpect(status().isMethodNotAllowed());
    }
}
