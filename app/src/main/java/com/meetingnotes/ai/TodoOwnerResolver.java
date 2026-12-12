package com.meetingnotes.ai;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 待办负责人回补（P6-P0）：治"LLM 把说话人前缀洗掉、owner 留 null"（task 944/947 实测）。
 *
 * <p>背景：{@link TodoService#parse} 只保留 action/owner/deadline，模型有时把
 * "张三：明天下午三点前把方案发到群里"的前缀洗掉且 owner=null；{@link TodoGrounding} 只校验
 * 原文依据、不补 owner，于是 B 永远拿不到"谁"。本类在落库前做**确定性回补**：
 * <ul>
 *   <li>只处理 {@code owner == null/blank} 的条目，已有 owner 一个字不动；</li>
 *   <li>按行扫描 transcript，找命中该条待办关键 token（中文 2-gram / 英文词）≥2 个的行；</li>
 *   <li>命中行有 {@code ^([\u4e00-\u9fa5A-Za-z]{2,4})\s*[：:]} 前缀，且所有命中行说话人唯一
 *       → 补 owner=该说话人；多个说话人 / 任一命中行无前缀 / 前缀像提示语 → 保持 null（不猜）；</li>
 *   <li>不新增字段、不改 JSON、不覆盖已有 owner。</li>
 * </ul>
 *
 * <p>纯函数，无 Spring 依赖；回补值直接取自 transcript，因此天然满足 D-076 的"owner 必须回原文"。
 */
public final class TodoOwnerResolver {

    /** 命中行至少命中的关键 token 数（P6-P0 口径：≥2 个才认为是同一句动作）。 */
    static final int MIN_TOKEN_HITS = 2;

    /** 行首说话人前缀：2–4 个汉字/英文字母 + 冒号（全/半角），与 {@link TodoService} 的清洗口径一致。 */
    private static final Pattern SPEAKER_PREFIX =
            Pattern.compile("^\\s*([\\u4e00-\\u9fa5A-Za-z]{2,4})\\s*[：:]");

    /** 中文连续串（逐串取 2-gram，不跨标点/数字）。 */
    private static final Pattern HAN_RUN = Pattern.compile("[\\u4e00-\\u9fa5]+");

    /** 英文词（首字符字母，长度 ≥2，可含数字，如 q3）。 */
    private static final Pattern ENGLISH_WORD = Pattern.compile("[A-Za-z][A-Za-z0-9]+");

    private TodoOwnerResolver() {
    }

    /**
     * 对 owner 为空的待办做说话人行回补。
     *
     * @param transcript 转写原文；null/空 → 原样返回一份列表（不抛）
     * @param todos      已通过 {@link TodoGrounding} 的待办；null/空 → 返回空列表
     * @return 新列表（不修改入参；非空 owner、action、deadline 一律保持原值）
     */
    public static List<TodoService.TodoItem> resolve(String transcript, List<TodoService.TodoItem> todos) {
        List<TodoService.TodoItem> out = new ArrayList<>();
        if (todos == null || todos.isEmpty()) {
            return out;
        }
        String[] lines = transcript == null ? new String[0] : transcript.split("\\R");
        for (TodoService.TodoItem item : todos) {
            if (item == null) {
                continue;
            }
            String owner = item.owner();
            if (owner != null && !owner.isBlank()) {
                out.add(item);
                continue;
            }
            String speaker = uniqueSpeaker(lines, item.action());
            out.add(speaker == null ? item : new TodoService.TodoItem(item.action(), speaker, item.deadline()));
        }
        return out;
    }

    /**
     * 所有"动作行"的说话人唯一时返回该说话人，否则 null。
     * 关键 token 少于 {@link #MIN_TOKEN_HITS} 个（如两字 action 只有一个 2-gram）→ 证据不足，不猜；
     * 任一命中行没有行首前缀即视为"无前缀"→ null。
     */
    private static String uniqueSpeaker(String[] lines, String action) {
        List<String> tokens = tokens(action);
        if (tokens.size() < MIN_TOKEN_HITS) {
            return null;
        }
        Set<String> speakers = new LinkedHashSet<>();
        boolean matched = false;
        for (String line : lines) {
            if (line == null || hitCount(line, tokens) < MIN_TOKEN_HITS) {
                continue;
            }
            String speaker = speakerOf(line);
            if (speaker == null) {
                return null;
            }
            matched = true;
            speakers.add(speaker);
            if (speakers.size() > 1) {
                return null;
            }
        }
        if (!matched) {
            return null;
        }
        String speaker = speakers.iterator().next();
        return TodoService.NON_PERSON_PREFIXES.contains(speaker.toLowerCase(Locale.ROOT)) ? null : speaker;
    }

    /** 行首前缀（"张三：..." / "Alex: ..."）；没有则 null。 */
    private static String speakerOf(String line) {
        Matcher matcher = SPEAKER_PREFIX.matcher(line);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 一行命中多少关键 token（大小写不敏感；中文 2-gram 本来就不受大小写影响）。 */
    private static int hitCount(String line, List<String> tokens) {
        String lower = line.toLowerCase(Locale.ROOT);
        int hits = 0;
        for (String token : tokens) {
            if (lower.contains(token)) {
                hits++;
            }
        }
        return hits;
    }

    /** 关键 token：中文连续串的 2-gram + 长度 ≥2 的英文词（去重保序）。 */
    static List<String> tokens(String action) {
        Set<String> tokens = new LinkedHashSet<>();
        if (action == null || action.isBlank()) {
            return new ArrayList<>(tokens);
        }
        Matcher han = HAN_RUN.matcher(action);
        while (han.find()) {
            String run = han.group();
            for (int i = 0; i + 1 < run.length(); i++) {
                tokens.add(run.substring(i, i + 2));
            }
        }
        Matcher english = ENGLISH_WORD.matcher(action);
        while (english.find()) {
            tokens.add(english.group().toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(tokens);
    }
}