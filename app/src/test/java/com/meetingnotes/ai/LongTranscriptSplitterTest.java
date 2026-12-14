package com.meetingnotes.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T4.115/C8：超长稿分段纯函数——空/空白返空、阈值内 1 段、3 万字段数 ≤12 且每段 ≤ 阈值
 * （尾段并入除外）、无标点长句可硬切、句末标点累积切、超 12 段置 truncated。
 */
class LongTranscriptSplitterTest {

    /** 空/空白 → 空列表（不进 LLM）。 */
    @Test
    void blankTextReturnsEmptyParts() {
        assertTrue(LongTranscriptSplitter.split("  \n\t ", 100).isEmpty());
        assertTrue(LongTranscriptSplitter.split(null, 100).isEmpty());
    }

    /** 阈值内 → 恰 1 段、内容原样（不丢字）。 */
    @Test
    void shortTextIsSinglePart() {
        List<String> parts = LongTranscriptSplitter.split("会议讨论了发布计划。", 100);
        assertEquals(1, parts.size());
        assertEquals("会议讨论了发布计划。", parts.get(0));
    }

    /** 3 万字（空行分段）→ 段数 ≤12 且每段 ≤ 阈值（余下内容并入尾段，不参与 ≤ 阈值断言）。 */
    @Test
    void longTextCapsAtTwelvePartsWithinThreshold() {
        // 30 段 × ~5000 字（每段 ≤ 阈值 8000）：累积时一段一片 → 30 chunk > 12 → 截到 12 + truncated
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < 30; p++) {
            if (p > 0) {
                sb.append("\n\n");
            }
            sb.append("段").append(p).append("：").append("甲".repeat(4995)).append("。");
        }
        String text = sb.toString();
        assertTrue(text.length() >= 100000, "素材总长 3 万字量级");

        LongTranscriptSplitter.Split split = LongTranscriptSplitter.splitWithFlag(text, 8000);
        assertEquals(12, split.parts().size(), "最多 12 段");
        assertTrue(split.truncated(), "余下内容并入最后一段时必须置位 truncated");
        for (int i = 0; i < split.parts().size() - 1; i++) {
            assertTrue(split.parts().get(i).length() <= 8000, "前 11 段每段 ≤ 阈值");
        }
    }

    /** 无标点长句可硬切：600 字无标点 + 阈值 200 → 3 段，拼接后字数不丢。 */
    @Test
    void punctuationFreeLongRunIsHardSplit() {
        String text = "甲".repeat(600);
        List<String> parts = LongTranscriptSplitter.split(text, 200);
        assertEquals(3, parts.size());
        assertEquals(200, parts.get(0).length());
        assertEquals(200, parts.get(1).length());
        assertEquals(200, parts.get(2).length());
        assertEquals(600, parts.stream().mapToInt(String::length).sum(), "硬切不丢字");
    }

    /** 句末标点累积切：4 句 × 60 字 + 阈值 100 → 两句一片（120 超限 → 每片尽量多句但不超阈值）。 */
    @Test
    void sentenceAccumulationRespectsThreshold() {
        String sentence = "甲".repeat(59) + "。"; // 60 字
        String text = sentence.repeat(4);
        List<String> parts = LongTranscriptSplitter.split(text, 100);
        assertEquals(4, parts.size(), "两句话 120 > 100 → 每片一句；4 句 → 4 片");
        for (String p : parts) {
            assertTrue(p.length() <= 100);
            assertTrue(p.endsWith("。"), "切点落在句末标点");
        }
    }

    /** 阈值内不置 truncated；恰好 12 段也不置（只有超出才并尾段）。 */
    @Test
    void truncatedOnlyWhenPartsExceedTwelve() {
        StringBuilder sb = new StringBuilder();
        for (int p = 0; p < 12; p++) {
            if (p > 0) {
                sb.append("\n\n");
            }
            sb.append("段落").append(p).append("。");
        }
        LongTranscriptSplitter.Split split = LongTranscriptSplitter.splitWithFlag(sb.toString(), 100);
        assertEquals(12, split.parts().size());
        assertFalse(split.truncated(), "恰好 12 段不置位");
    }

    /** partInstruction / mergeInstruction：含段号/段数占位与 JSON 输出要求（提示词是契约的一部分）。 */
    @Test
    void instructionsCarryIndexTotalAndJsonContract() {
        String part = LongTranscriptSplitter.partInstruction(2, 5);
        assertTrue(part.contains("2/5"), "分段提示含段号/总数");
        assertTrue(part.contains("summary") && part.contains("keywords"), "分段提示只产 summary/keywords");
        assertTrue(part.contains("不要输出 todos") && part.contains("不要输出 todos 或 keypoints"),
                "分段视角不产待办/要点（防幻觉）");
        assertFalse(part.contains("\"keypoints\""), "分段提示不给出 keypoints 字段样例");

        String merge = LongTranscriptSplitter.mergeInstruction(7);
        assertTrue(merge.contains("7"), "合并提示含段数");
        assertTrue(merge.contains("todos"), "合并提示产最终 todos");
        assertTrue(merge.contains("keypoints"), "T4.115 返工建议②：合并提示产 keypoints（长稿要点不再恒空）");
    }

    /** P6 长稿旧口径修正：中性文案（不假设会议）+ summary ≤120 字 + keypoints 对象数组 3~6 条。 */
    @Test
    void instructionsUseNeutralCopyAndTightenedBudgets() {
        String part = LongTranscriptSplitter.partInstruction(1, 3);
        assertTrue(part.contains("同一份转写内容"), "分段提示用中性“转写/内容”表述");
        assertFalse(part.contains("会议"), "分段提示不假设会议场景");
        assertTrue(part.contains("不超过 120 字"), "分段 summary 收紧到 ≤120 字");
        assertTrue(part.contains("本段核心结论") && part.contains("只写一句"), "分段只写本段一句核心结论");

        String merge = LongTranscriptSplitter.mergeInstruction(3);
        assertFalse(merge.contains("会议"), "合并提示不假设会议场景");
        assertTrue(merge.contains("不超过 120 字") && merge.contains("只写一句"), "综合 summary 一句核心结论 ≤120 字");
        assertTrue(merge.contains("不复述过程"), "综合 summary 不复述过程");
        assertTrue(merge.contains("\"keypoints\":[{\"title\"") && merge.contains("\"detail\""),
                "keypoints 改为对象数组（title/detail），与既有 Keypoints.parse 一致");
        assertTrue(merge.contains("3~6 条") && merge.contains("16 字"), "keypoints 3~6 条、title ≤16 字");
        assertTrue(merge.contains("60~120 字") && merge.contains("先结论后依据") && merge.contains("；"),
                "detail 60~120 字、先结论后依据、用“；”分句");
        assertTrue(merge.contains("最多 10 个"), "keywords 仍 ≤10");
        assertTrue(merge.contains("\"todos\""), "todos 口径保持");
    }
}
