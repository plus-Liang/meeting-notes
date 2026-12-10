package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.task.QuizService;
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

/** P3-C2：自测题端点——当前用户透传、成功返回 3 题、错误码由 service 抛出后交给统一异常出口。 */
@ExtendWith(MockitoExtension.class)
class QuizControllerTest {

    private static final long USER_ID = 1L;
    private static final long TASK_ID = 7L;

    @Mock
    private QuizService quizService;

    @BeforeEach
    void setUp() {
        com.meetingnotes.common.UserContext.set(USER_ID);
    }

    @AfterEach
    void tearDown() {
        com.meetingnotes.common.UserContext.clear();
    }

    @Test
    void delegatesWithCurrentUserAndReturnsQuestions() {
        when(quizService.generate(USER_ID, TASK_ID)).thenReturn(new QuizService.QuizResponse(TASK_ID,
                List.of(new QuizService.Question("题干", "答案", null))));

        QuizService.QuizResponse response = new QuizController(quizService).generate(TASK_ID);

        assertEquals(TASK_ID, response.taskId());
        assertEquals(1, response.questions().size());
        verify(quizService).generate(USER_ID, TASK_ID);
    }

    @Test
    void propagatesBusinessErrorsForUnifiedHandler() {
        when(quizService.generate(USER_ID, TASK_ID))
                .thenThrow(new ApiException(503, "MODEL_UNAVAILABLE", "模型不可用"));

        ApiException e = assertThrows(ApiException.class,
                () -> new QuizController(quizService).generate(TASK_ID));
        assertEquals(503, e.getStatus());
        assertEquals("MODEL_UNAVAILABLE", e.getCode());
    }
}