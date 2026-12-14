package com.meetingnotes.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P6-RELATED：纯函数口径（limit 归一 / 展示标题回退 / 文件名清洗 / 关键词归一与重合）。 */
class TaskRelatedServiceTest {

    private final TaskRelatedService service = new TaskRelatedService(null, new ObjectMapper());

    /* ---------------- limit ---------------- */

    @Test
    void limitDefaultsToThreeAndCapsAtTen() {
        assertEquals(3, TaskRelatedService.normalizeLimit(null));
        assertEquals(1, TaskRelatedService.normalizeLimit(1));
        assertEquals(3, TaskRelatedService.normalizeLimit(3));
        assertEquals(10, TaskRelatedService.normalizeLimit(10));
        assertEquals(10, TaskRelatedService.normalizeLimit(100), "超过 10 按 10 截断，不报错");
    }

    @Test
    void nonPositiveLimitIs400() {
        for (int limit : new int[]{0, -1}) {
            ApiException e = assertThrows(ApiException.class, () -> TaskRelatedService.normalizeLimit(limit));
            assertEquals(400, e.getStatus());
            assertEquals("INVALID_PARAM", e.getCode());
        }
    }

    /* ---------------- 展示标题 ---------------- */

    @Test
    void displayTitlePrefersDisplayNameThenAiTitleThenFileName() {
        assertEquals("用户命名", TaskRelatedService.displayTitleOf(
                "用户命名", "AI 标题", "s3://bucket/tasks/1/原文件.wav", 7));
        assertEquals("AI 标题", TaskRelatedService.displayTitleOf(
                "  ", "AI 标题", "s3://bucket/tasks/1/原文件.wav", 7));
        assertEquals("原文件", TaskRelatedService.displayTitleOf(
                null, null, "s3://bucket/tasks/1/原文件.wav", 7), "去扩展名后展示");
        assertEquals("任务 7", TaskRelatedService.displayTitleOf(
                null, null, null, 7), "全缺省回退任务编号");
    }

    @Test
    void cleanFileNameStripsKnownExtensionsAndTruncates() {
        assertEquals("会议录音", TaskRelatedService.cleanFileName("会议录音.mp3"));
        assertEquals("字幕", TaskRelatedService.cleanFileName("字幕.srt"));
        assertEquals("视频", TaskRelatedService.cleanFileName("视频.mp4.part"));
        assertEquals("", TaskRelatedService.cleanFileName(null));

        String longName = "长".repeat(70) + ".wav";
        String cleaned = TaskRelatedService.cleanFileName(longName);
        assertEquals(61, cleaned.length(), "60 字 + 省略号");
        assertTrue(cleaned.endsWith("…"));
    }

    /* ---------------- 关键词 ---------------- */

    @Test
    void normalizeKeywordsTrimsLowercasesAndDeduplicates() {
        Set<String> normalized = TaskRelatedService.normalizeKeywords(
                java.util.Arrays.asList(" 预算 ", "预算", "Budget", "budget", " ", null));
        assertEquals(Set.of("预算", "budget"), normalized);
    }

    @Test
    void overlapCountsDistinctSharedKeywords() {
        Set<String> left = TaskRelatedService.normalizeKeywords(List.of("预算", "排期", "风险"));
        Set<String> right = TaskRelatedService.normalizeKeywords(List.of("预算", "排期", "天气"));
        assertEquals(2, TaskRelatedService.overlap(left, right));
        assertEquals(0, TaskRelatedService.overlap(left, TaskRelatedService.normalizeKeywords(List.of("天气"))));
        assertEquals(0, TaskRelatedService.overlap(Set.of(), right));
    }

    @Test
    void parseKeywordsIsFaultTolerant() {
        assertEquals(List.of("预算", "排期"), service.parseKeywords("[\"预算\",\"排期\"]"));
        assertTrue(service.parseKeywords(null).isEmpty());
        assertTrue(service.parseKeywords("  ").isEmpty());
        assertTrue(service.parseKeywords("not json").isEmpty(), "坏 JSON 降级空列表，不炸接口");
        assertTrue(service.parseKeywords("{\"a\":1}").isEmpty(), "非数组降级空列表");
    }
}