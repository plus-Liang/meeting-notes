package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.ai.TranscriptSegmenter;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.web.KeypointView;
import com.meetingnotes.web.internal.AgentInternalController.SnippetView;

import java.util.ArrayList;
import java.util.List;

/** D-426：从 AgentInternalController 拆出的纯解析/装配助手（行为与文案不变）。 */
final class AgentInternalJson {

    private AgentInternalJson() {
    }

static JsonNode jsonOrNull(ObjectMapper mapper, String raw) {
    if (raw == null || raw.isBlank()) {
        return null;
    }
    try {
        return mapper.readTree(raw);
    } catch (Exception e) {
        return null; // 坏 JSONB 降级为 null（与公开详情 keywords 同口径），不炸接口
    }
}

static String stringOrNull(Object value) {
    return value == null ? null : value.toString();
}

static List<KeypointView> keypoints(ObjectMapper mapper, String raw) {
    JsonNode node = jsonOrNull(mapper, raw);
    return node != null && node.isArray() ? KeypointView.listFrom(node) : null;
}

/**
 * snippets 装配：segments 非空 → 原映射（text/start/end，speaker/line 为 null）；
 * segments 为 null/空数组且 transcript 非空 → {@link TranscriptSegmenter} 派生（text/speaker/line，时间 null）。
 * 只读、只进响应，不写 task_result。坏 JSON/缺列 → 空数组（不是 null，B 可直接遍历）。
 */
static List<SnippetView> snippets(ObjectMapper mapper, String segmentsRaw, String transcript) {
    JsonNode node = jsonOrNull(mapper, segmentsRaw);
    if (node != null && node.isArray() && !node.isEmpty()) {
        List<SnippetView> out = new ArrayList<>();
        for (JsonNode item : node) {
            // D-370：音频任务的 segments 可能自带 speaker，别丢（原来一律置 null）
            String speaker = item.path("speaker").asText(null);
            if (speaker == null || speaker.isBlank()) {
                speaker = item.path("spk").asText(null);
            }
            Integer line = item.hasNonNull("line") ? item.path("line").asInt() : null;
            out.add(new SnippetView(item.path("text").asText(null), speaker, line,
                    numberOrNull(item, "start"), numberOrNull(item, "end"), null));
        }
        return out;
    }
    if (transcript == null || transcript.isBlank()) {
        return List.of();
    }
    List<SnippetView> derived = new ArrayList<>();
    for (TranscriptSegmenter.Segment segment : TranscriptSegmenter.segment(transcript)) {
        derived.add(new SnippetView(segment.text(), segment.speaker(), segment.line(),
                null, null, segment.truncated()));
    }
    return derived;
}

static Double numberOrNull(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isNumber() ? value.doubleValue() : null;
}

static <T> List<T> emptyIfNull(List<T> list) {
    return list == null ? List.of() : list;
}
}
