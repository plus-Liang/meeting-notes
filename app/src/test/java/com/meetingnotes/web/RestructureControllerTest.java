package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.task.RestructureService;
import com.meetingnotes.task.TemplateResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** T4.26：controller 直测——模板缺失/空白 → 400 必填、非法值 → 400 D-085 固定文案、合法值透传 service。 */
@ExtendWith(MockitoExtension.class)
class RestructureControllerTest {

    @Mock
    private RestructureService service;

    private RestructureController newController() {
        return new RestructureController(service);
    }


    @org.junit.jupiter.api.BeforeEach
    void setUpUserContextT437a() {
        com.meetingnotes.common.UserContext.set(1L);
    }

    @org.junit.jupiter.api.AfterEach
    void clearUserContextT437a() {
        com.meetingnotes.common.UserContext.clear();
    }

    @Test
    void missingOrBlankTemplateReturns400Required() {
        ApiException e1 = assertThrows(ApiException.class,
                () -> newController().restructure(7L, new RestructureController.RestructureRequest(null)));
        assertEquals(400, e1.getStatus());
        assertEquals("INVALID_PARAM", e1.getCode());

        ApiException e2 = assertThrows(ApiException.class,
                () -> newController().restructure(7L, new RestructureController.RestructureRequest("   ")));
        assertEquals(400, e2.getStatus());
        verify(service, never()).restructure(any(long.class), eq(7L), any());
    }

    @Test
    void invalidTemplateReturns400WithD085FixedMessage() {
        ApiException e = assertThrows(ApiException.class,
                () -> newController().restructure(7L, new RestructureController.RestructureRequest("bogus")));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals(com.meetingnotes.ai.TemplatePrompts.RESTRUCTURE_INVALID_MESSAGE, e.getMessage(),
                "非法模板错误文案必须逐字沿用 D-085 固定 message（重新生成只允许 5 个场景模板）");
        verify(service, never()).restructure(any(long.class), eq(7L), any());
    }

    /** P6 内容优先：content 只作首次默认，重新生成传 content → 400（只允许 5 个旧模板）。 */
    @Test
    void contentTemplateRejectedOnRestructure() {
        ApiException e = assertThrows(ApiException.class,
                () -> newController().restructure(7L, new RestructureController.RestructureRequest("CONTENT")));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals(com.meetingnotes.ai.TemplatePrompts.RESTRUCTURE_INVALID_MESSAGE, e.getMessage());
        verify(service, never()).restructure(any(long.class), eq(7L), any());
    }

    @Test
    void validTemplateDelegatesToService() {
        when(service.restructure(1L, 7L, "course"))
                .thenReturn(new RestructureService.RestructureResponse(7L, "course", "CLOUD"));

        RestructureService.RestructureResponse resp =
                newController().restructure(7L, new RestructureController.RestructureRequest("COURSE"));

        assertEquals(7L, resp.taskId());
        assertEquals("course", resp.template(), "大小写规范化后透传");
        verify(service).restructure(1L, 7L, "course");
    }

    // ---- P3-C1：场景改判端点 ----

    @Test
    void sceneMissingBlankInterviewOrBogusReturns400WithoutCallingService() {
        for (String scene : new String[]{null, "   ", "interview", "podcast", "bogus"}) {
            ApiException e = assertThrows(ApiException.class,
                    () -> newController().changeScene(7L, new RestructureController.SceneChangeRequest(scene)),
                    "非法 scene 必须 400：" + scene);
            assertEquals(400, e.getStatus());
            assertEquals("INVALID_PARAM", e.getCode());
        }
        verify(service, never()).changeScene(any(long.class), eq(7L), any());
    }

    @Test
    void validSceneDelegatesAndReturns202WithTaskIdAndStatus() {
        when(service.changeScene(1L, 7L, "course"))
                .thenReturn(new RestructureService.SceneChangeResponse(7L, "course", "DONE"));

        org.springframework.http.ResponseEntity<RestructureService.SceneChangeResponse> resp =
                newController().changeScene(7L, new RestructureController.SceneChangeRequest("COURSE"));

        assertEquals(202, resp.getStatusCode().value(), "改判接受后返回 202");
        assertEquals(7L, resp.getBody().taskId());
        assertEquals("course", resp.getBody().scene());
        assertEquals("DONE", resp.getBody().status());
        verify(service).changeScene(1L, 7L, "course");
    }
}
