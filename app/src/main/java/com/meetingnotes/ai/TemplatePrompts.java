package com.meetingnotes.ai;

import java.util.Map;
import java.util.Set;

/**
 * 摘要模板提示词（T3.9 / US-12）：**5 个固定模板**，文案集中一处（一处改文案，可维护性细则）。
 * 值固定为 {@code meeting}（默认）/{@code course}/{@code interview}/{@code podcast}/{@code shortvideo}；
 * 不许为场景新增管线（AGENT.md 硬约束 9）。
 *
 * <p>四字段 JSON 结构不变（{@code summary/keywords/todos/keypoints}；提示词口径：
 * summary ≤120 字一句核心结论、keywords ≤10、todos ≤20、keypoints 3~6 条；代码层兜底不变）。
 * T4.17（D-109）：JSON 示例五模板统一追加 keypoints 字段（要点小标题/60~120 字说明）。
 * P6 摘要卡：五模板共用一句核心结论口径，只保留各场景关注点差异。
 * 注入顺序不变（由 {@link StructuringPrompt} 组装）：模板主体 → glossary 注入段（为空时逐字节不变）
 * → 共用要求（{@code TodoService.promptSection()} + 严禁编造）→ transcript。
 *
 * <p>meeting 的提示词由 {@code TemplatePromptsTest} 用硬拷贝对照校验（回归不变量，改坏即红）；
 * 再改文案须同步更新该硬拷贝。
 */
public final class TemplatePrompts {

    /** 默认模板：未指定 / 文件名未命中 / 旧任务 / 结构化查不到行。 */
    public static final String DEFAULT_TEMPLATE = "meeting";

    /** 5 个合法模板名（封闭集合；新增须先改 spec/任务卡，不许静默扩）。 */
    public static final Set<String> SUPPORTED =
            Set.of("meeting", "course", "interview", "podcast", "shortvideo");

    /** 非法 template 的对外错误提示（契约逐字固定，D-085；测试断言原文）。 */
    public static final String INVALID_MESSAGE =
            "template 只支持 meeting/course/interview/podcast/shortvideo";

    /**
     * 模板主体（三字段 JSON 结构约束逐字共用，只换角色行 / JSON 示例里的摘要描述 / summary 关注点行）：
     * roleLine —— 第一行（角色 + 只输出一个 JSON 的硬约束）；
     * shapeLine —— JSON 示例行（三字段结构）；
     * summaryRule —— “要求”里第 1 条（summary 的结构与关注点）。
     */
    public record Spec(String roleLine, String shapeLine, String summaryRule) {
    }

    /** 五模板共用的 summary 口径：只写一句核心结论；各场景只追加自己的关注点（防止五份文案漂移）。 */
    private static final String SUMMARY_RULE_BASE =
            "1. summary 只写一句核心结论，不超过 120 字，开头直接给结论：覆盖主题 + 最重要的结论/风险，"
                    + "不复述过程、不写“本次分享围绕…”这类空话；";

    private static final Spec MEETING = new Spec(
            "你是会议纪要助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：",
            "{\"summary\": \"不超过 120 字的一句话核心结论\", \"keywords\": [\"关键词1\", \"关键词2\"],"
                    + " \"todos\": [{\"action\": \"要做的具体事项\", \"owner\": \"负责人\", \"deadline\": \"截止时间\"}],"
                    + " \"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]}",
            SUMMARY_RULE_BASE + "会议场景重点写决议与待落实的风险；");

    private static final Spec COURSE = new Spec(
            "你是课程笔记助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：",
            "{\"summary\": \"不超过 120 字的一句话核心结论\", \"keywords\": [\"关键词1\", \"关键词2\"],"
                    + " \"todos\": [{\"action\": \"要做的具体事项\", \"owner\": \"负责人\", \"deadline\": \"截止时间\"}],"
                    + " \"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]}",
            SUMMARY_RULE_BASE + "课程场景重点写核心知识点、考点与易错点；");

    private static final Spec INTERVIEW = new Spec(
            "你是访谈整理助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：",
            "{\"summary\": \"不超过 120 字的一句话核心结论\", \"keywords\": [\"关键词1\", \"关键词2\"],"
                    + " \"todos\": [{\"action\": \"要做的具体事项\", \"owner\": \"负责人\", \"deadline\": \"截止时间\"}],"
                    + " \"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]}",
            SUMMARY_RULE_BASE + "访谈场景重点写受访者核心观点与关键判断；");

    private static final Spec PODCAST = new Spec(
            "你是播客 show notes 助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：",
            "{\"summary\": \"不超过 120 字的一句话核心结论\", \"keywords\": [\"关键词1\", \"关键词2\"],"
                    + " \"todos\": [{\"action\": \"要做的具体事项\", \"owner\": \"负责人\", \"deadline\": \"截止时间\"}],"
                    + " \"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]}",
            SUMMARY_RULE_BASE + "播客场景重点写话题主线与最值得记住的观点/启发；");

    private static final Spec SHORTVIDEO = new Spec(
            "你是短视频拆解助手。请阅读下面的转写全文，只输出**一个**严格的 JSON 对象（不要输出任何其它文字或代码块标记）：",
            "{\"summary\": \"不超过 120 字的一句话核心结论\", \"keywords\": [\"关键词1\", \"关键词2\"],"
                    + " \"todos\": [{\"action\": \"要做的具体事项\", \"owner\": \"负责人\", \"deadline\": \"截止时间\"}],"
                    + " \"keypoints\": [{\"title\": \"要点小标题\", \"detail\": \"60~120 字的要点说明\"}]}",
            SUMMARY_RULE_BASE + "短视频场景重点写核心观点与可执行动作，只做内容理解、不做收藏/推荐类判断（D-268）；");

    private static final Map<String, Spec> SPECS = Map.of(
            "meeting", MEETING,
            "course", COURSE,
            "interview", INTERVIEW,
            "podcast", PODCAST,
            "shortvideo", SHORTVIDEO);

    private TemplatePrompts() {
    }

    /**
     * 按模板名取主体文案。null/空白/未知值一律回落 meeting（防御：库里的值来自提交时已校验的
     * {@code TemplateResolver}，这里兜 COALESCE 之外的意外，不让结构化失败）。
     */
    static Spec spec(String template) {
        if (template == null || template.isBlank()) {
            return MEETING;
        }
        return SPECS.getOrDefault(template, MEETING);
    }
}
