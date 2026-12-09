package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.model.TaskModelSelection;
import com.meetingnotes.model.TaskModelSelectionService;
import com.meetingnotes.task.BatchTaskService;
import com.meetingnotes.task.GlossaryRepository;
import com.meetingnotes.task.TaskMutationService;
import com.meetingnotes.task.TaskQueryService;
import com.meetingnotes.task.TaskRetryService;
import com.meetingnotes.task.TaskService;
import com.meetingnotes.task.TextTaskService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P2-C2 请求层「字段出现 vs 缺省」口径：
 * multipart 的 llm_model 空串必须是显式纯离线（@RequestPart 会把空体解析成 null，故用 @RequestParam）；
 * JSON 的 "llm_model": null 也必须是显式纯离线；字段完全不传才是默认来源。
 */
class TaskControllerModelParamsTest {

    private TaskModelSelectionService selectionService;
    private TaskController controller;

    private TaskController controller() {
        selectionService = mock(TaskModelSelectionService.class);
        when(selectionService.select(any(), anyBoolean(), any(), anyBoolean(), any()))
                .thenReturn(TaskModelSelection.none());
        controller = new TaskController(
                mock(TaskService.class),
                mock(BatchTaskService.class),
                mock(TaskQueryService.class),
                mock(TaskMutationService.class),
                mock(TextTaskService.class),
                mock(TaskRetryService.class),
                mock(GlossaryRepository.class),
                mock(TaskStatusAssembler.class),
                selectionService);
        return controller;
    }

    private static MockMultipartFile wav() {
        return new MockMultipartFile("file", "a.wav", "audio/wav", "RIFF".getBytes());
    }

    @Test
    void multipartEmptyLlmIsExplicitOffline() throws Exception {
        ResponseEntity<?> resp = controller().upload(wav(), null, null, null, "", null);

        assertEquals(201, resp.getStatusCode().value(), "空 llm_model 仍应受理（纯离线）");
        verify(selectionService).select(isNull(), eq(false), eq(""), eq(true), isNull());
    }

    @Test
    void multipartAbsentFieldsUseDefaultSource() throws Exception {
        ResponseEntity<?> resp = controller().upload(wav(), null, null, null, null, null);

        assertEquals(201, resp.getStatusCode().value());
        verify(selectionService).select(isNull(), eq(false), isNull(), eq(false), isNull());
    }

    @Test
    void multipartExplicitModelsArePassedThrough() throws Exception {
        ResponseEntity<?> resp = controller().upload(wav(), null, null,
                "deepseek/asr", "deepseek/deepseek-v4-pro", null);

        assertEquals(201, resp.getStatusCode().value());
        verify(selectionService).select(eq("deepseek/asr"), eq(true),
                eq("deepseek/deepseek-v4-pro"), eq(true), isNull());
    }

    @Test
    void jsonNullLlmNodeIsExplicitOffline() {
        ResponseEntity<?> resp = controller().paste(new PasteRequest("一段文本", null, null, null,
                new ObjectMapper().nullNode(), null));

        assertEquals(201, resp.getStatusCode().value());
        verify(selectionService).select(isNull(), eq(false), isNull(), eq(true), isNull());
    }

    @Test
    void jsonMissingLlmNodeUsesDefault() {
        ResponseEntity<?> resp = controller().paste(new PasteRequest("一段文本", null, null, null, null, null));

        assertEquals(201, resp.getStatusCode().value());
        verify(selectionService).select(isNull(), eq(false), isNull(), eq(false), isNull());
    }

    @Test
    void batchPassesPreset() {
        ResponseEntity<?> resp = controller().uploadBatch(java.util.List.of(wav()), null, null, null, "budget");

        assertEquals(200, resp.getStatusCode().value());
        verify(selectionService).select(isNull(), eq(false), isNull(), eq(false), eq("budget"));
    }
}