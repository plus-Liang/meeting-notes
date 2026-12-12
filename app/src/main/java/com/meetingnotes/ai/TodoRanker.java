package com.meetingnotes.ai;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 待办确定性排序/合并（P6-P0C）：不改提示词、不新增 LLM 调用，让 B 截取前 5 条时先看到"可交付"的行动项。
 *
 * <p>背景（task 947 实测）：原 9 条里 4 条是真正要交付的事项（改图文/直播文案/尾款/渠道拆分实现），
 * 但"拆分口径今晚发群/明天收集意见/工单同步"这类过程性沟通项按输出顺序排在前 5，把"渠道拆分"挤掉，
 * 端到端 F1 被拖低。只收紧提示词会漏 expected（P6-B 已实测并回滚），因此在 {@link StructuringService}
 * 落库收口（grounding + owner 回补之后）做**确定性排序**：无 LLM、可解释、单测可断言。
 *
 * <p>评分（写死，只影响顺序，不做过滤；B 自己截 5）：
 * <ul>
 *   <li>owner 非空 <b>+3</b>；deadline 非空 <b>+2</b>；</li>
 *   <li>action 命中可交付动词 <b>+2</b>（完成/改完/修改/提交/交付/实现/上线/评审/出稿/整理/关闭/推进/验证/联调/补发/建立/写）；</li>
 *   <li>action 命中纯沟通词且**没有**可交付动词 <b>-2</b>（发群/同步/通知/汇报/拉群/收集意见/周知/沟通/@）——
 *       既有"同步"又有"上线"时只算交付，不扣分；</li>
 *   <li>action 长度 6–40 字 <b>+1</b>（太短缺信息、太长可能整句搬运）；</li>
 *   <li>action 里出现"今晚/周五/本周"等时间词**不加分**：没有 deadline 字段就是没有 deadline，不猜。</li>
 * </ul>
 *
 * <p>同一事项合并：action 的中文 2-gram Jaccard ≥ {@link #DEDUP_JACCARD} 视为同主题，只保留分高者；
 * 同分保留先出现的那条。**只合并同主题条目**，其余条目一条不丢、字段一个不改。
 *
 * <p>排序稳定：分数降序，同分按原列表顺序；返回新列表，不修改入参。
 */
public final class TodoRanker {

    /** owner 非空得分（有人负责 = 更可能是真待办）。 */
    static final int OWNER_SCORE = 3;
    /** deadline 非空得分（有截止 = 更可执行）。 */
    static final int DEADLINE_SCORE = 2;
    /** 命中可交付动词得分。 */
    static final int DELIVERABLE_SCORE = 2;
    /** 只沟通不交付的扣分。 */
    static final int COMMUNICATION_PENALTY = -2;
    /** action 长度合适（6–40 字）的加分。 */
    static final int LENGTH_SCORE = 1;
    /** 长度加分下限（含）。 */
    static final int MIN_LENGTH_FOR_SCORE = 6;
    /** 长度加分上限（含）。 */
    static final int MAX_LENGTH_FOR_SCORE = 40;
    /** 同主题判定阈值：中文 2-gram Jaccard ≥ 0.65。 */
    static final double DEDUP_JACCARD = 0.65;

    /** 可交付动词（命中任一 +2）。 */
    static final List<String> DELIVERABLE_VERBS = List.of(
            "完成", "改完", "修改", "提交", "交付", "实现", "上线", "评审", "出稿",
            "整理", "关闭", "推进", "验证", "联调", "补发", "建立", "写");

    /** 纯沟通词（命中且无可交付动词时 -2）。 */
    static final List<String> COMMUNICATION_TERMS = List.of(
            "发群", "同步", "通知", "汇报", "拉群", "收集意见", "周知", "沟通", "@");

    /** 中文连续串（逐串取 2-gram，与 {@link TodoOwnerResolver} 同一口径，不跨标点/数字）。 */
    private static final Pattern HAN_RUN = Pattern.compile("[\\u4e00-\\u9fa5]+");

    private TodoRanker() {
    }

    /**
     * 按"可交付性"排序并合并同主题待办。
     *
     * @param todos 已过 grounding 与 owner 回补的待办；null/空 → 空列表
     * @return 排序后的新列表（同主题重复项只保留分高者；其余条目原样保留，不修改字段）
     */
    public static List<TodoService.TodoItem> rank(List<TodoService.TodoItem> todos) {
        List<TodoService.TodoItem> ranked = new ArrayList<>();
        if (todos == null || todos.isEmpty()) {
            return ranked;
        }
        List<Candidate> kept = new ArrayList<>();
        for (int i = 0; i < todos.size(); i++) {
            TodoService.TodoItem item = todos.get(i);
            if (item == null) {
                continue; // 防御：grounding 之后不应为 null
            }
            int score = score(item);
            int sameTopic = firstSameTopic(kept, item.action());
            if (sameTopic < 0) {
                kept.add(new Candidate(i, item, score));
            } else if (score > kept.get(sameTopic).score()) {
                kept.set(sameTopic, new Candidate(i, item, score)); // 同分不替换 → 保留先出现的那条
            }
        }
        // 分数降序；同分按原列表下标升序（Java sort 稳定，这里显式写出便于断言）
        kept.sort(Comparator.comparingInt(Candidate::score).reversed()
                .thenComparingInt(Candidate::index));
        for (Candidate candidate : kept) {
            ranked.add(candidate.item());
        }
        return ranked;
    }

    /**
     * 单条评分（只做排序依据，不做过滤）。空白 owner/deadline 视为没有；action 为 null 按空串处理。
     */
    static int score(TodoService.TodoItem item) {
        if (item == null) {
            return 0;
        }
        String action = item.action() == null ? "" : item.action().trim();
        int score = 0;
        if (notBlank(item.owner())) {
            score += OWNER_SCORE;
        }
        if (notBlank(item.deadline())) {
            score += DEADLINE_SCORE;
        }
        boolean deliverable = containsAny(action, DELIVERABLE_VERBS);
        if (deliverable) {
            score += DELIVERABLE_SCORE;
        } else if (containsAny(action, COMMUNICATION_TERMS)) {
            score += COMMUNICATION_PENALTY;
        }
        if (action.length() >= MIN_LENGTH_FOR_SCORE && action.length() <= MAX_LENGTH_FOR_SCORE) {
            score += LENGTH_SCORE;
        }
        return score;
    }

    /** 两个 action 的中文 2-gram Jaccard 相似度；任一方没有中文 2-gram → 0（不合并）。 */
    static double similarity(String left, String right) {
        Set<String> leftGrams = hanBigrams(left);
        Set<String> rightGrams = hanBigrams(right);
        if (leftGrams.isEmpty() || rightGrams.isEmpty()) {
            return 0.0;
        }
        int intersection = 0;
        for (String gram : leftGrams) {
            if (rightGrams.contains(gram)) {
                intersection++;
            }
        }
        int union = leftGrams.size() + rightGrams.size() - intersection;
        return (double) intersection / union;
    }

    /** 中文连续串的 2-gram（去重保序；与 {@link TodoOwnerResolver} 同口径）。 */
    static Set<String> hanBigrams(String text) {
        Set<String> grams = new LinkedHashSet<>();
        if (text == null || text.isBlank()) {
            return grams;
        }
        Matcher matcher = HAN_RUN.matcher(text);
        while (matcher.find()) {
            String run = matcher.group();
            for (int i = 0; i + 1 < run.length(); i++) {
                grams.add(run.substring(i, i + 2));
            }
        }
        return grams;
    }

    /** 与已保留条目中第一个同主题（Jaccard ≥ 阈值）的下标；没有则 -1。 */
    private static int firstSameTopic(List<Candidate> kept, String action) {
        for (int i = 0; i < kept.size(); i++) {
            if (similarity(action, kept.get(i).item().action()) >= DEDUP_JACCARD) {
                return i;
            }
        }
        return -1;
    }

    /** action 是否命中任一关键词（大小写不敏感，中文不受影响）。 */
    private static boolean containsAny(String action, List<String> words) {
        String lower = action.toLowerCase(Locale.ROOT);
        for (String word : words) {
            if (lower.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 保留中的一条：原列表下标（稳定排序的次序键）、原始条目、得分。 */
    private record Candidate(int index, TodoService.TodoItem item, int score) {
    }
}