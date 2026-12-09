package com.meetingnotes.model;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P2-C3 任务级模型解析：纯离线 / 单向下调链 / ASR 本地判定。
 * 这里锁的是**写死口径**（pro → flash → EXTRACTIVE；flash → EXTRACTIVE；绝不升档）。
 */
class TaskRuntimeModelsTest {

    @Test
    void proDowngradesToFlashThenExtractive() {
        TaskRuntimeModels models = TaskRuntimeModels.of("local/faster-whisper-small", "deepseek/deepseek-v4-pro");

        assertEquals("deepseek-v4-pro", models.llmModelName());
        assertEquals("deepseek", models.llmProvider());
        assertEquals(List.of("deepseek-v4-pro", "deepseek-flash"), models.llmDowngradeChain());
    }

    @Test
    void flashDowngradesOnlyToExtractive() {
        assertEquals(List.of("deepseek-flash"),
                TaskRuntimeModels.of("local/faster-whisper-small", "deepseek-flash").llmDowngradeChain());
    }

    @Test
    void nullLlmModelIsOfflineAndHasNoLlmChain() {
        TaskRuntimeModels models = TaskRuntimeModels.of("local/faster-whisper-small", null);

        assertTrue(models.llmOffline(), "llm_model=NULL = 纯离线");
        assertTrue(models.llmDowngradeChain().isEmpty(), "纯离线没有任何 LLM 候选");
    }

    @Test
    void bareModelNameIsAccepted() {
        TaskRuntimeModels models = TaskRuntimeModels.of("faster-whisper-small", "deepseek-v4-pro");

        assertEquals("deepseek-v4-pro", models.llmModelName(), "裸模型名（无 provider 前缀）同样可用于执行");
        assertNull(models.llmProvider());
    }

    @Test
    void asrSelectionIsLocalOnly() {
        assertTrue(TaskRuntimeModels.of(null, null).asrLocal(), "未选 ASR → 沿用配置默认（本地）");
        assertTrue(TaskRuntimeModels.of("local/faster-whisper-small", null).asrLocal(), "本地 ASR 可执行");
        assertFalse(TaskRuntimeModels.of("deepseek/asr", null).asrLocal(), "云 ASR（未配置）不可执行");
        assertTrue(TaskRuntimeModels.of("faster-whisper-small", null).asrLocal(), "裸模型名按本地处理");
    }

    @Test
    void loadReturnsNullWhenTaskRowMissing() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, 9L)).thenReturn(List.of());

        assertNull(TaskRuntimeModels.load(jdbc, 9L), "查不到任务行 → null（调用方回退旧行为）");
    }

    @Test
    void loadReturnsEmptyColumnsAsNullValues() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Map<String, Object> row = new java.util.HashMap<>();
        row.put("asr_model", "");
        row.put("llm_model", null);
        when(jdbc.queryForList(TaskRuntimeModels.SELECT_TASK_MODELS, 10L))
                .thenReturn(Collections.singletonList(row));

        TaskRuntimeModels models = TaskRuntimeModels.load(jdbc, 10L);

        assertNull(models.asrModel(), "空串归一化为 null（沿用默认 ASR）");
        assertNull(models.llmModel(), "空串归一化为 null（纯离线）");
    }
}