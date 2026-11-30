package com.meetingnotes.ai;

import java.util.ArrayList;
import java.util.List;

/**
 * T4.115/C8：超长稿分段（纯函数，无 Spring 依赖，便于单测）。分段策略：优先按空行分段，
 * 其次按句末标点（。！？；.!?;）累积切，单段 ≤ maxChars；无标点长句硬切。最多 {@value #MAX_PARTS} 段，
 * 超出时把余下内容并入最后一段并置 {@code truncated} 标记（供上层 WARN 对账）。
 *
 * <p>提示词两件：{@link #partInstruction}（分段摘要只产 summary/keywords，忽略 todos——
 * 待办依据必须在全文视角下判定，分段视角会产生幻觉条目）；{@link #mergeInstruction}
 * （合并各段摘要，输出最终 summary/keywords/todos）。输出都是 JSON 对象，走既有 JsonExtractor/parse。
 */
public final class LongTranscriptSplitter {

    /** 段数上限（成本护栏：n 段 + 1 次合并 = n+1 次调用）。 */
    static final int MAX_PARTS = 12;
    /** 句末标点集合（中英全覆盖；逗号不是句界，避免碎片化）。 */
    private static final String SENTENCE_ENDS = "。！？；.!?;";

    private LongTranscriptSplitter() {
    }

    /** 分段结果：parts（每段非空）+ truncated（余下内容并入最后一段时置位）。 */
    public record Split(List<String> parts, boolean truncated) {
    }

    /** 卡面签名：只取段落列表（需要截断标记时用 {@link #splitWithFlag}）。 */
    public static List<String> split(String text, int maxChars) {
        return splitWithFlag(text, maxChars).parts();
    }

    public static Split splitWithFlag(String text, int maxChars) {
        if (text == null || text.isBlank()) {
            return new Split(List.of(), false);
        }
        List<String> chunks = new ArrayList<>();
        for (String para : text.split("\\r?\\n[\\s]*\\r?\\n")) {
            if (para.isBlank()) {
                continue;
            }
            if (para.length() <= maxChars) {
                chunks.add(para.trim());
            } else {
                chunks.addAll(splitBySentence(para.trim(), maxChars));
            }
        }
        return capAtMaxParts(chunks);
    }

    /** 超长段落：按句末标点累积到 ≤maxChars 成片；单句超限（无标点长句）按 maxChars 硬切。 */
    private static List<String> splitBySentence(String para, int maxChars) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int start = 0;
        for (int i = 0; i < para.length(); i++) {
            if (SENTENCE_ENDS.indexOf(para.charAt(i)) < 0) {
                continue;
            }
            String sentence = para.substring(start, i + 1);
            start = i + 1;
            if (sentence.length() > maxChars) {
                flush(current, out, maxChars);
                hardSplit(sentence, maxChars, out);
            } else if (current.length() + sentence.length() > maxChars) {
                flush(current, out, maxChars);
                current.append(sentence);
            } else {
                current.append(sentence);
            }
        }
        String rest = para.substring(start);
        if (!rest.isBlank()) {
            if (current.length() + rest.length() <= maxChars) {
                current.append(rest);
            } else {
                flush(current, out, maxChars);
                if (rest.length() > maxChars) {
                    hardSplit(rest, maxChars, out);
                } else {
                    out.add(rest);
                }
            }
        }
        flush(current, out, maxChars);
        return out;
    }

    /** 无标点长句硬切：每 maxChars 一片（最后一片可为任意长度）。 */
    private static void hardSplit(String text, int maxChars, List<String> out) {
        for (int i = 0; i < text.length(); i += maxChars) {
            out.add(text.substring(i, Math.min(text.length(), i + maxChars)));
        }
    }

    private static void flush(StringBuilder current, List<String> out, int maxChars) {
        if (current.length() == 0) {
            return;
        }
        String piece = current.toString().trim();
        current.setLength(0);
        if (piece.isBlank()) {
            return;
        }
        if (piece.length() > maxChars) {
            hardSplit(piece, maxChars, out);
        } else {
            out.add(piece);
        }
    }

    /** 最多 12 段：超出时把余下内容并入最后一段（该段可能超 maxChars，属预期）并置 truncated。 */
    private static Split capAtMaxParts(List<String> chunks) {
        if (chunks.size() <= MAX_PARTS) {
            return new Split(chunks, false);
        }
        List<String> kept = new ArrayList<>(chunks.subList(0, MAX_PARTS - 1));
        StringBuilder tail = new StringBuilder();
        for (String c : chunks.subList(MAX_PARTS - 1, chunks.size())) {
            if (tail.length() > 0) {
                tail.append('\n');
            }
            tail.append(c);
        }
        kept.add(tail.toString());
        return new Split(kept, true);
    }

    /** 分段摘要提示：只产 summary/keywords 的 JSON（todos/keypoints 不输出——分段视角易产生幻觉待办）。 */
    public static String partInstruction(int index, int total) {
        return "以下是一次长会议转写的第 " + index + "/" + total + " 段。请只依据本段内容输出一个 JSON 对象："
                + "{\"summary\":\"本段要点摘要，不超过 200 字\",\"keywords\":[\"关键词，最多 10 个\"]}。"
                + "不要输出 todos 或 keypoints 字段；summary 必填；只输出 JSON，不要多余文字。";
    }

    /** 合并提示：输入为各段摘要 JSON 数组，输出最终 summary/keywords/todos/keypoints（沿用既有解析与校验）。 */
    public static String mergeInstruction(int parts) {
        return "下面是一个 JSON 数组，元素是一次长会议转写按段生成的 " + parts + " 份分段摘要。"
                + "请综合全部摘要，输出一个 JSON 对象："
                + "{\"summary\":\"整场会议摘要，不超过 200 字\",\"keywords\":[\"关键词，最多 10 个\"],"
                + "\"todos\":[{\"action\":\"待办事项\",\"owner\":\"负责人或 null\",\"deadline\":\"期限或 null\"}],"
                + "\"keypoints\":[\"整场会议的关键要点，最多 10 条，每条一句话\"]}。"
                + "todos 只保留各段摘要中有明确依据的事项，没有则输出空数组；只输出 JSON，不要多余文字。";
    }
}
