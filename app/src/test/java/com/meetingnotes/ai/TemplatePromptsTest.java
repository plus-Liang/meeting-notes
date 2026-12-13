package com.meetingnotes.ai;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T3.9 模板提示词：meeting 与**上一版生产提示词**（T4.16b 时点 + T4.17 要点四字段/要点规则
 * + P6 摘要卡口径）逐字节一致（回归不变量——用硬拷贝的旧文案对照，改坏即红）；
 * 5 模板互不相同且四字段结构/共用要求/transcript 注入顺序保持。
 * T4.17（D-109）：JSON 示例统一追加 keypoints 字段、共用要求新增第 4 条要点规则（严禁编造顺延为第 5 条）。
 * P6 摘要卡：五模板共用“一句核心结论”口径（≤120 字），要点收紧到 3~6 条/title ≤16 字/detail 60~120 字。
 */
class TemplatePromptsTest {

    private static final String TRANSCRIPT = "张三：会议开始。李四：材料下周三前整理完。";

    /** T4.17 起 meeting 提示词的逐字节硬拷贝（T3.9 旧文案 + T4.17 要点改动 + P6 摘要卡口径；空词表路径）。 */
    private static String meetingPrompt(String transcript) {
        return """
                你是会议纪要助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：
                {"summary": "不超过 120 字的一句话核心结论", "keywords": ["关键词1", "关键词2"], "todos": [{"action": "要做的具体事项", "owner": "负责人", "deadline": "截止时间"}], "keypoints": [{"title": "要点小标题", "detail": "60~120 字的要点说明"}]}
                """ + """
                要求：
                1. summary 只写一句核心结论，不超过 120 字，开头直接给结论：覆盖主题 + 最重要的结论/风险，不复述过程、不写“本次分享围绕…”这类空话；会议场景重点写决议与待落实的风险；
                2. keywords 抽取 3~8 个关键名词/术语（最多 10 个）；
                """ + TodoService.promptSection() + StructuringPrompt.keypointsSection() + """
                5. 严禁编造 transcript 里没有的人名、数字、日期与结论；不确定的内容不要写。

                转写全文：
                """ + transcript;
    }

    @Test
    void meetingPromptIsByteIdenticalToExpected() {
        // 回归不变量：默认模板下提示词必须与硬拷贝逐字节一致（T4.17 口径；再改提示词须同步更新硬拷贝）
        assertEquals(meetingPrompt(TRANSCRIPT),
                StructuringPrompt.build(TRANSCRIPT, "", "meeting"));
        // null 词表同路径
        assertEquals(meetingPrompt(TRANSCRIPT),
                StructuringPrompt.build(TRANSCRIPT, null, "meeting"));
    }

    @Test
    void allSupportedTemplatesAreMutuallyDifferent() {
        Set<String> prompts = new HashSet<>();
        for (String template : TemplatePrompts.SUPPORTED) {
            prompts.add(StructuringPrompt.build(TRANSCRIPT, "", template));
        }
        assertEquals(TemplatePrompts.SUPPORTED.size(), prompts.size(),
                "每个模板提示词必须互不相同，实际 " + prompts.size());
        assertEquals(6, TemplatePrompts.SUPPORTED.size(), "content + 5 个场景模板");
    }

    @Test
    void everyTemplateKeepsJsonShapeSharedSectionsAndTranscript() {
        for (String template : TemplatePrompts.SUPPORTED) {
            String prompt = StructuringPrompt.build(TRANSCRIPT, "", template);
            assertTrue(prompt.contains("\"summary\"") && prompt.contains("\"keywords\"")
                            && prompt.contains("\"todos\""),
                    template + " 三字段 JSON 结构约束必须保留");
            assertTrue(prompt.contains("不超过 120 字"), template + " summary 一句核心结论预算必须保留");
            assertTrue(prompt.contains("只写一句核心结论"), template + " summary 一句核心结论口径必须保留");
            assertTrue(prompt.contains("最多 10 个"), template + " keywords 预算口径必须保留");
            assertTrue(prompt.contains("最多 20 条"), template + " todos 预算口径必须保留（F-5）");
            assertTrue(prompt.contains("严禁编造"), template + " 共用反编造要求必须保留");
            assertTrue(prompt.endsWith(TRANSCRIPT), template + " transcript 必须原样在末尾注入");
        }
    }

    /** T4.17（D-109）+ P6 摘要卡：五模板统一携带收紧后的要点口径（JSON 示例含 keypoints + 条数/长度/分句/禁编造规则）。 */
    @Test
    void everyTemplateCarriesKeypointsRule() {
        for (String template : TemplatePrompts.SUPPORTED) {
            String prompt = StructuringPrompt.build(TRANSCRIPT, "", template);
            assertTrue(prompt.contains("\"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]"),
                    template + " JSON 示例必须含 keypoints 字段（键名/结构不变）");
            assertTrue(prompt.contains("3~6 条") && prompt.contains("最多 6 条"),
                    template + " 要点条数 3~6（长内容最多 6）口径必须保留");
            assertTrue(prompt.contains("短内容 3~4 条"),
                    template + " 短内容 3~4 条口径必须保留");
            assertTrue(prompt.contains("title 不超过 16 字") && prompt.contains("detail 60~120 字"),
                    template + " title/detail 长度口径必须保留");
            assertTrue(prompt.contains("2~3 个分句") && prompt.contains("以“；”分隔"),
                    template + " 分句/分号口径必须保留（前端按分号拆项目符号）");
            assertTrue(prompt.contains("议题/结论") && prompt.contains("待确认或风险"),
                    template + " 要点覆盖范围必须保留");
            assertTrue(prompt.contains("不得写空泛套话"),
                    template + " 禁空泛套话口径必须保留");
            assertTrue(prompt.contains("要点必须来自 transcript"),
                    template + " 要点反编造口径必须保留");
        }
    }

    @Test
    void contentTemplateIsSceneNeutralAndKeepsTightenedBudgets() {
        // 用不含场景词的素材断言**提示词本身**中性（transcript 会原样追加在末尾）
        String neutralTranscript = "张三：材料下周三前整理完。李四：预算需要复核。";
        String prompt = StructuringPrompt.build(neutralTranscript, "", TemplatePrompts.CONTENT);
        assertTrue(prompt.contains("你是内容整理助手"), "content 角色行必须是内容整理助手");
        assertTrue(prompt.contains("不超过 120 字"), "summary 一句核心结论 ≤120 字口径必须保留");
        assertTrue(prompt.contains("只写一句核心结论"), "summary 一句核心结论口径必须保留");
        for (String sceneWord : List.of("会议", "课程", "访谈", "播客", "短视频")) {
            assertFalse(prompt.contains(sceneWord), "content 提示词不得出现场景词「" + sceneWord + "」：" + prompt);
        }
        assertTrue(prompt.contains("3~6 条") && prompt.contains("最多 6 条"),
                "keypoints 沿用刚收紧的 3~6 条口径");
        assertTrue(prompt.endsWith(neutralTranscript), "transcript 仍原样在末尾注入");
    }

    @Test
    void defaultsSplitNewTaskContentFromLegacyMeetingFallback() {
        // P6 内容优先：新任务默认 content；旧任务/查不到模板行仍回落 meeting（不改老行为）
        assertEquals("content", TemplatePrompts.DEFAULT_TEMPLATE);
        assertEquals("meeting", TemplatePrompts.LEGACY_TEMPLATE);
        assertTrue(TemplatePrompts.SUPPORTED.contains("content"));
        assertTrue(TemplatePrompts.RESTRUCTURE_SUPPORTED.contains("meeting"));
        assertFalse(TemplatePrompts.RESTRUCTURE_SUPPORTED.contains("content"),
                "content 只用于首次生成，重新生成不接受");
    }

    @Test
    void glossaryInjectionSitsBetweenTemplateBodyAndSharedRequirements() {
        // 注入顺序不变（卡 1）：模板主体 → glossary 注入段 → 共用要求 → transcript
        String prompt = StructuringPrompt.build(TRANSCRIPT, "【术语表（原文说法 → 正确写法）】章总→张总", "course");
        assertTrue(prompt.contains("课程场景重点写核心知识点"), "course 模板关注点必须出现");
        assertTrue(prompt.indexOf("术语表") < prompt.indexOf("要求："),
                "注入段必须在共用要求之前");
        assertTrue(prompt.indexOf("一律改用正确写法") < prompt.indexOf("严禁编造"),
                "注入段（含改写指令）必须在共用反编造要求之前");
        assertTrue(prompt.contains("\"summary\""), "JSON 结构约束原样保留（T3.6 口径不变）");
    }

    @Test
    void nullOrUnknownTemplateFallsBackToMeetingSpec() {
        // 防御口径：库里的值来自提交时已校验的 TemplateResolver；这里兜意外，不让结构化失败
        assertEquals(TemplatePrompts.spec("meeting"), TemplatePrompts.spec(null));
        assertEquals(TemplatePrompts.spec("meeting"), TemplatePrompts.spec("  "));
        assertEquals(TemplatePrompts.spec("meeting"), TemplatePrompts.spec("weekly"));
        assertNotEquals(TemplatePrompts.spec("course"), TemplatePrompts.spec("meeting"));
    }
}
