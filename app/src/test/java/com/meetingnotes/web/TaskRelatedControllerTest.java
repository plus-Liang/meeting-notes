package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.task.TaskRelatedService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P6-RELATED：薄 controller——当前用户透传、limit 归一、404 由统一异常出口处理。 */
@ExtendWith(MockitoExtension.class)
class TaskRelatedControllerTest {

    private static final long USER_ID = 7L;
    private static final long TASK_ID = 42L;

    @Mock
    private TaskRelatedService relatedService;

    private TaskRelatedController controller;

    @BeforeEach
    void setUp() {
        com.meetingnotes.common.UserContext.set(USER_ID);
        controller = new TaskRelatedController(relatedService);
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void delegatesWithCurrentUserAndDefaultLimit() {
        when(relatedService.related(TASK_ID, USER_ID, 3)).thenReturn(List.of());

        List<TaskRelatedService.RelatedItem> items = controller.related(TASK_ID, null);

        assertEquals(List.of(), items);
        verify(relatedService).related(TASK_ID, USER_ID, 3);
    }

    @Test
    void capsLimitAtTen() {
        when(relatedService.related(TASK_ID, USER_ID, 10)).thenReturn(List.of());

        controller.related(TASK_ID, 100);

        verify(relatedService).related(TASK_ID, USER_ID, 10);
    }

    @Test
    void rejectsNonPositiveLimitBeforeService() {
        ApiException e = assertThrows(ApiException.class, () -> controller.related(TASK_ID, 0));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void propagatesNotFoundForUnifiedHandler() {
        when(relatedService.related(TASK_ID, USER_ID, 3))
                .thenThrow(new ApiException(404, "TASK_NOT_FOUND", "任务不存在"));

        ApiException e = assertThrows(ApiException.class, () -> controller.related(TASK_ID, null));
        assertEquals(404, e.getStatus());
        assertEquals("TASK_NOT_FOUND", e.getCode());
    }
}