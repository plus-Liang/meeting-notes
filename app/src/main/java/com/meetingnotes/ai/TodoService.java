package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 待办解析（T3.2 → T3.3 收编）：合并调用里 {@code todos} 一节的提示词口径、解析、截断。
 *
 * <p><b>F-7 后不再自己发起 LLM 调用</b>：摘要 + 关键词 + 待办已合并成**一次**调用（见 {@link StructuringService}），
 * 本类只负责"把一次 JSON 里的 todos 解析成 {@link TodoItem}"，避免两套提示词/解析口径漂移。
 *
 * <p>宁缺毋滥：owner/deadline 未知必须 null 严禁编造；action 为空的条目不进入结果。
 * F-5：提示词口径"最多 20 条"，并在解析后**代码层截断 20 条**（防 JSON 过长被 finish_reason=length 截断）。
 * 依据校验（D-076，owner/deadline/action 必须回原文）由 {@link TodoGrounding} 统一做。
 * P6-C2e：解析后做说话人前缀清洗（"王五：正文" → owner=王五、action=正文），不改提示词、不做摘要改写。
 */
@Service
public class TodoService {

    /** F-5：代码层硬截断上限（与提示词口径一致）。 */
    static final int MAX_TODOS = 20;

    /** 对外契约：元素字段 snake_case（action/owner/deadline），owner/deadline 未知为 null。 */
    public record TodoItem(String action, String owner, String deadline) {
    }

    /** 合并提示词里 todos 一节的约束（package-private 供单测断言口径）。
     *  T4.19/D-110：追加三类区分——已议定待办才列入，讨论中未定与纯知识/观点不列入；owner 未点名一律 null。
     *  P6 内容优先：{@code content} 模板走无场景词版本（不出现会议/课程/主播/参会者等词），
     *  其余模板仍返回下面这段逐字不变的文案（meeting 回归不变量）。 */
    static String promptSection() {
        return promptSection("meeting");
    }

    /** 按模板取 todos 一节：content 用中性文案（场景词清零），其余模板逐字沿用 T4.19 口径。 */
    static String promptSection(String template) {
        if ("content".equals(template)) {
            return """
                    3. todos 是最多 20 条最明确的待办（按重要性排序），没有就输出 {"todos":[]}；
                       action 必须来自 transcript 中明确提到的待办，用不超过 40 字的短语，不得编造或引申；
                       owner/deadline 只有 transcript 明确说出时才填，否则必须为 null，严禁猜测；
                       deadline 保留原文说法（如"下周三"），不要换算成具体日期。
                       只列 transcript 里明确要求去做的行动项；演示动作
                       （如"我登录一下账号给你看"）、举例、知识点罗列、流程讲解都不算待办；
                       通常 0-8 条，宁少不滥；确实没有就输出 {"todos":[]}。
                       区分三类：已议定的待办（原文明确要某人/某团队去做）→ 列入；讨论中未定
                       （如"可以考虑""再看看""后续再看"）与纯知识/观点/资讯 → 不列入；
                       owner 只有原文明确点名负责人才填，未点名一律 null。""";
        }
        return """
                3. todos 是最多 20 条最明确的待办（按重要性排序），没有就输出 {"todos":[]}；
                   action 必须来自 transcript 中明确提到的待办，用不超过 40 字的短语，不得编造或引申；
                   owner/deadline 只有 transcript 明确说出时才填，否则必须为 null，严禁猜测；
                   deadline 保留原文说法（如"下周三"），不要换算成具体日期。
                   只列 transcript 里明确要求听众/参会者去做的行动项；讲者/主播自己的演示动作
                   （如"我登录一下账号给你看"）、举例、知识点罗列、流程讲解都不算待办；
                   教程/课程类通常 0-8 条，宁少不滥；确实没有就输出 {"todos":[]}。
                   区分三类：已议定的待办（原文明确要某人/某团队去做）→ 列入；讨论中未定
                   （如"可以考虑""再看看""后续再看"）与纯知识/观点/资讯 → 不列入；
                   owner 只有原文明确点名负责人才填，未点名一律 null。""";
    }

    /** P6-C2e：action 形如"{@code 王五：正文}"的说话人前缀——2–4 个汉字或英文字母 + 冒号（全/半角）。
     *  {@code (?s)} 让正文可跨行；正文整段保留（多句仍是一条，不拆条）。 */
    private static final Pattern SPEAKER_PREFIX =
            Pattern.compile("(?s)^\\s*([\\p{IsHan}A-Za-z]{2,4})\\s*[：:]\\s*(.+)$");

    /** P6-C2e：长得像"人名前缀"但其实是提示语/标签的词、以及代词——不得当 owner。
     *  这是**黑名单兜底**（不做 NER）：宁可漏搬，也不能把"注意/待办/我们"写成负责人。
     *  P6-P0：{@link TodoOwnerResolver} 复用同一份名单，避免两处口径漂移。 */
    static final Set<String> NON_PERSON_PREFIXES = Set.of(
            "注意", "备注", "待办", "提示", "说明", "补充", "小结", "总结", "结论", "建议", "要点", "重点",
            "事项", "任务", "提醒", "行动", "安排", "问题", "会议",
            "我们", "大家", "你们", "他们", "咱们",
            "todo", "note", "also", "next", "ps", "fyi", "tip");

    /**
     * 解析合并 JSON 的 {@code todos} 数组（F-5：截断 20 条）。
     *
     * <p>P6-C2e：每条先做说话人前缀清洗（{@link #normalizeSpeakerPrefix}），再入结果。
     *
     * @throws IllegalArgumentException 缺 todos 字段或不是数组——由上层按"解析失败 → 三字段一起留空"处理
     */
    public List<TodoItem> parse(JsonNode root) {
        if (root == null || !root.path("todos").isArray()) {
            throw new IllegalArgumentException("缺少 todos 数组");
        }
        List<TodoItem> todos = new ArrayList<>();
        for (JsonNode item : root.path("todos")) {
            if (todos.size() >= MAX_TODOS) {
                break;
            }
            String action = item.path("action").asText(null);
            if (action == null || action.isBlank()) {
                continue;
            }
            todos.add(normalizeSpeakerPrefix(action.trim(),
                    blankToNull(item.path("owner").asText(null)),
                    blankToNull(item.path("deadline").asText(null))));
        }
        return todos;
    }

    /**
     * P6-C2e 说话人前缀后处理：{@code owner} 为空且 {@code action} 形如"王五：正文"时，
     * 把前缀搬成 owner、正文留作 action（task 947 实测形状）。
     *
     * <p>边界（刻意保守，只搬前缀）：
     * <ul>
     *   <li>已有非空 owner → 一个字不动；</li>
     *   <li>前缀必须 2–4 个汉字/英文字母（数字、单字不处理，如"1："、"王："）；</li>
     *   <li>前缀命中 {@link #NON_PERSON_PREFIXES}（注意/待办/Note 这类标签）→ 不处理；</li>
     *   <li>冒号后无正文 → 不处理；</li>
     *   <li>不做摘要/改写/截断/拆条，正文保持原样（含标点、多句、多行）。</li>
     * </ul>
     * owner 是否真有依据仍由 {@link TodoGrounding} 校验（前缀不在 transcript 会被置 null）。
     */
    private static TodoItem normalizeSpeakerPrefix(String action, String owner, String deadline) {
        if (owner != null) {
            return new TodoItem(action, owner, deadline);
        }
        Matcher matcher = SPEAKER_PREFIX.matcher(action);
        if (!matcher.matches()) {
            return new TodoItem(action, null, deadline);
        }
        String candidate = matcher.group(1);
        String body = matcher.group(2).trim();
        if (body.isBlank() || NON_PERSON_PREFIXES.contains(candidate.toLowerCase(Locale.ROOT))) {
            return new TodoItem(action, null, deadline);
        }
        return new TodoItem(body, candidate, deadline);
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
