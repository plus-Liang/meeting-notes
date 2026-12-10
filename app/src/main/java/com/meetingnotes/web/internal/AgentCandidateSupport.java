package com.meetingnotes.web.internal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P5-C6 候选行动项的**纯逻辑层**（无 DB）：契约字段过滤、按 session 幂等合并、
 * 扁平化读取、只追加写回。
 *
 * <p>口径（写死）：
 * <ul>
 *   <li>只接受契约 7 字段；缺 id/what、或 source_turn 与 source_task_id 都为空 → 丢弃并 WARN；</li>
 *   <li>存储形状 {@code {"sessions":{"<session_id>":{"items":[...]}}}}；同 session 重投按
 *       agent_item_id 去重且不覆盖已有内容，不同 session 各自保留；</li>
 *   <li>写回只追加到 todos，幂等键 agent_item_id；用户原有待办原样保留。</li>
 * </ul>
 */
public final class AgentCandidateSupport {

    static final int MAX_ID_CHARS = 128;
    static final int MAX_WHO_CHARS = 200;
    static final int MAX_WHAT_CHARS = 1000;
    static final int MAX_WHEN_CHARS = 200;
    static final int MAX_SOURCE_CHARS = 128;

    private static final Logger log = LoggerFactory.getLogger(AgentCandidateSupport.class);

    private AgentCandidateSupport() {
    }

    record MergeResult(String json, int stored, int added) {
    }

    static List<ObjectNode> sanitizeItems(JsonNode rawItems) {
        List<ObjectNode> out = new ArrayList<>();
        if (rawItems == null || !rawItems.isArray()) {
            return out;
        }
        ObjectMapper m = new ObjectMapper();
        Set<String> seen = new LinkedHashSet<>();
        int missingId = 0;
        int missingWhat = 0;
        int missingSource = 0;
        int duplicate = 0;
        int notObject = 0;
        for (JsonNode raw : rawItems) {
            if (!raw.isObject()) {
                notObject++;
                continue;
            }
            String itemId = clip(text(raw, "agent_item_id"), MAX_ID_CHARS);
            if (itemId == null) {
                missingId++;
                continue;
            }
            if (seen.contains(itemId)) {
                duplicate++;
                continue;
            }
            String what = clip(text(raw, "what"), MAX_WHAT_CHARS);
            if (what == null) {
                missingWhat++;
                continue;
            }
            JsonNode sourceTurn = sourceTurn(raw.get("source_turn"));
            String sourceTaskId = clip(text(raw, "source_task_id"), MAX_SOURCE_CHARS);
            if (sourceTurn == null && sourceTaskId == null) {
                missingSource++;
                continue;
            }
            seen.add(itemId);
            ObjectNode item = m.createObjectNode();
            item.put("agent_item_id", itemId);
            putNullable(item, "who", clip(text(raw, "who"), MAX_WHO_CHARS));
            item.put("what", what);
            putNullable(item, "when", clip(text(raw, "when"), MAX_WHEN_CHARS));
            if (sourceTurn == null) {
                item.putNull("source_turn");
            } else {
                item.set("source_turn", sourceTurn);
            }
            putNullable(item, "source_task_id", sourceTaskId);
            item.put("confidence", confidence(raw.get("confidence")));
            out.add(item);
        }
        int dropped = missingId + missingWhat + missingSource + duplicate + notObject;
        if (dropped > 0) {
            log.warn("候选行动项丢弃 {} 条（缺 id={} / 缺 what={} / 无来源={} / 重复 id={} / 非对象={}）",
                    dropped, missingId, missingWhat, missingSource, duplicate, notObject);
        }
        return out;
    }

    static MergeResult mergeCandidates(JsonNode existing, String sessionId,
                                       List<ObjectNode> incoming, ObjectMapper mapper) {
        ObjectNode root = existing != null && existing.isObject()
                ? (ObjectNode) existing.deepCopy()
                : mapper.createObjectNode();
        ObjectNode sessions = childObject(root, "sessions", mapper);
        ObjectNode session = childObject(sessions, sessionId, mapper);
        JsonNode existingItems = session.get("items");
        ArrayNode items = existingItems != null && existingItems.isArray()
                ? (ArrayNode) existingItems
                : mapper.createArrayNode();
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode item : items) {
            String id = item.path("agent_item_id").asText("");
            if (!id.isEmpty()) {
                ids.add(id);
            }
        }
        int added = 0;
        for (ObjectNode item : incoming) {
            String id = item.path("agent_item_id").asText("");
            if (!ids.contains(id)) {
                items.add(item);
                ids.add(id);
                added++;
            }
        }
        session.set("items", items);
        sessions.set(sessionId, session);
        root.set("sessions", sessions);
        int total = 0;
        for (JsonNode value : sessions) {
            JsonNode sessionItems = value.path("items");
            if (sessionItems.isArray()) {
                total += sessionItems.size();
            }
        }
        return new MergeResult(root.toString(), total, added);
    }

    static Map<String, JsonNode> candidatesById(JsonNode root) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (root == null || root.isNull()) {
            return out;
        }
        if (root.isArray()) {
            for (JsonNode item : root) {
                putCandidate(out, item);
            }
            return out;
        }
        JsonNode sessions = root.get("sessions");
        if (sessions == null || !sessions.isObject()) {
            return out;
        }
        Iterator<Map.Entry<String, JsonNode>> it = sessions.fields();
        while (it.hasNext()) {
            JsonNode items = it.next().getValue().get("items");
            if (items != null && items.isArray()) {
                for (JsonNode item : items) {
                    putCandidate(out, item);
                }
            }
        }
        return out;
    }

    public static JsonNode candidatesForDetail(String raw, ObjectMapper mapper) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = mapper.readTree(raw);
        } catch (Exception e) {
            return null;
        }
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root.isEmpty() ? null : root;
        }
        JsonNode sessions = root.get("sessions");
        if (sessions == null || !sessions.isObject()) {
            return null;
        }
        ArrayNode out = mapper.createArrayNode();
        Iterator<Map.Entry<String, JsonNode>> it = sessions.fields();
        while (it.hasNext()) {
            JsonNode value = it.next().getValue();
            JsonNode items = value == null ? null : value.get("items");
            if (items != null && items.isArray()) {
                items.forEach(out::add);
            }
        }
        return out.isEmpty() ? null : out;
    }

    private static void putCandidate(Map<String, JsonNode> out, JsonNode item) {
        String id = item.path("agent_item_id").asText("");
        if (!id.isEmpty()) {
            out.putIfAbsent(id, item);
        }
    }

    private static JsonNode sourceTurn(JsonNode raw) {
        if (raw == null || raw.isNull() || raw.isBoolean()) {
            return null;
        }
        if (raw.isIntegralNumber()) {
            return raw;
        }
        if (raw.isTextual()) {
            String text = clip(raw.asText(), MAX_SOURCE_CHARS);
            return text == null ? null : TextNode.valueOf(text);
        }
        return null;
    }

    private static double confidence(JsonNode raw) {
        if (raw == null || raw.isNull() || raw.isBoolean() || !raw.isNumber()) {
            return 0.0;
        }
        double value = raw.asDouble();
        if (Double.isNaN(value)) {
            return 0.0;
        }
        return Math.min(1.0, Math.max(0.0, value));
    }

    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static ObjectNode childObject(ObjectNode parent, String field, ObjectMapper mapper) {
        JsonNode node = parent.get(field);
        if (node != null && node.isObject()) {
            return (ObjectNode) node;
        }
        ObjectNode created = mapper.createObjectNode();
        parent.set(field, created);
        return created;
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, "INVALID_PARAM", message);
    }
}