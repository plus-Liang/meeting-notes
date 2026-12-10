package com.meetingnotes.ai;

import com.meetingnotes.scene.SceneOutputSchema;

import java.util.HashMap;
import java.util.Map;

/**
 * P3-C2：按 {@code scene_template.output_schema.properties} 生成结构化提示词里的 scene_output 一节。
 *
 * <p>口径写死：
 * <ul>
 *   <li>字段清单**从 schema 动态生成**（name + 类型 + 中文口径），不硬编码字段集合；schema v2 加字段不用改提示词；</li>
 *   <li>只对 {@link SceneOutputSchema#asksModelForOutput()} 的课程/短视频生效；meeting 不写、generic 由既有四字段派生；</li>
 *   <li>课程明确「不输出 exercises/题目」（D-269 默认不出题）；短视频明确 D-268 禁词；</li>
 *   <li>示例 JSON 同样由字段/类型拼出，模型照抄字段名即可，降低「自由发挥」概率。</li>
 * </ul>
 */
final class SceneOutputPrompt {

    private SceneOutputPrompt() {
    }

    /** 已知字段的中文口径；未登记的新字段按类型给通用说明（schema 升级不失效）。 */
    private static final Map<String, String> FIELD_HINTS = new HashMap<>();

    static {
        FIELD_HINTS.put("outline", "字符串数组，按讲授顺序列出课程大纲 3~10 条");
        FIELD_HINTS.put("keypoints", "字符串数组，课程知识点 3~10 条");
        FIELD_HINTS.put("definitions", "字符串数组，关键概念/公式的定义");
        FIELD_HINTS.put("examples", "字符串数组，例题或例子及其结论");
        FIELD_HINTS.put("glossary", "字符串数组，术语表，每条形如「术语：解释」");
        FIELD_HINTS.put("core_viewpoints", "字符串数组，视频的核心观点");
        FIELD_HINTS.put("arguments", "字符串数组，支撑观点的论据/例子");
        FIELD_HINTS.put("actions", "字符串数组，看完可以执行的具体动作");
        FIELD_HINTS.put("one_line_summary", "字符串，一句话摘要");
    }

    /**
     * @return 拼进结构化提示词的一节；schema 为 null 或不需要模型额外产出时返回空串（提示词逐字节不变）
     */
    static String section(SceneOutputSchema schema) {
        if (schema == null || !schema.asksModelForOutput()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("6. 额外输出 scene_output 对象（与上述字段同级），字段严格限定为以下 ")
                .append(schema.fields().size()).append(" 个，不得增加、改名或遗漏：\n");
        for (SceneOutputSchema.Field field : schema.fields()) {
            sb.append("   - ").append(field.name()).append("：").append(hint(field)).append("；\n");
        }
        sb.append("   scene_output 内所有内容必须来自 transcript，不得编造；列表宁缺毋滥，不要硬凑。\n");
        if ("course".equals(schema.scene())) {
            sb.append("   不要输出 exercises 或任何题目/答案（自测题由用户点击后单独生成，D-269）。\n");
        }
        if ("shortvideo".equals(schema.scene())) {
            sb.append("   D-268：不得出现「值得收藏」「不值得收藏」或任何收藏/推荐类结论，只做内容理解。\n");
        }
        sb.append("   示例：").append(example(schema)).append('\n');
        return sb.toString();
    }

    private static String hint(SceneOutputSchema.Field field) {
        String known = FIELD_HINTS.get(field.name());
        if (known != null) {
            return known;
        }
        return switch (field.kind()) {
            case STRING -> "字符串";
            case STRING_ARRAY -> "字符串数组";
            case OBJECT_ARRAY -> "对象数组";
            case OTHER -> "按 schema 类型输出";
        };
    }

    /** 按 schema 字段与类型拼示例；值只是占位，模型输出真实内容。 */
    static String example(SceneOutputSchema schema) {
        StringBuilder sb = new StringBuilder("{\"scene_output\": {");
        boolean first = true;
        for (SceneOutputSchema.Field field : schema.fields()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append('"').append(field.name()).append("\": ");
            switch (field.kind()) {
                case STRING -> sb.append("\"一句话\"");
                case STRING_ARRAY -> sb.append("[\"条目 1\", \"条目 2\"]");
                case OBJECT_ARRAY -> sb.append("[{\"title\": \"小标题\", \"detail\": \"说明\"}]");
                case OTHER -> sb.append("null");
            }
        }
        return sb.append("}}").toString();
    }
}