package com.meetingnotes.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 汇总卡白名单结构的 JSON 落库/读回（从 {@link AgentSummaryCardStore} 拆出，逻辑与降级口径不变）。
 *
 * <p>写：序列化失败按 {@code []} 落库；读：H2 下 {@code ?::jsonb} 会落成 JSON 字符串包装，这里多解一层。
 */
final class AgentSummaryCardJson {

    private static final Logger log = LoggerFactory.getLogger(AgentSummaryCardJson.class);

    private final ObjectMapper mapper;

    AgentSummaryCardJson(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 JSON 序列化失败（{}），按空数组落库", e.getClass().getSimpleName());
            return "[]";
        }
    }

    <T> List<T> parseList(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = unwrapStringNode(mapper.readTree(raw));
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<T> out = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                if (item != null && item.isObject()) {
                    try {
                        out.add(mapper.treeToValue(item, type));
                    } catch (JsonProcessingException e) {
                        log.warn("汇总卡元素解析失败（{}），跳过该条", e.getClass().getSimpleName());
                    }
                }
            }
            return List.copyOf(out);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 JSON 解析失败（{}），按空数组处理", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * H2 单测里 {@code ?::jsonb} 参数会落成 JSON **字符串**（真 PostgreSQL 落成数组本身），
     * 读回是带引号的 JSON 文本；这里多解一层字符串包装，让同一段读 SQL 在两种库上语义一致。
     * 生产数据恒为数组（写入方只有本类），解一层后不是数组就按空处理。
     */
    private JsonNode unwrapStringNode(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return node;
        }
        try {
            return mapper.readTree(node.asText());
        } catch (JsonProcessingException e) {
            return node;
        }
    }

    List<String> parseNotes(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = unwrapStringNode(mapper.readTree(raw));
            if (node == null || !node.isArray()) {
                return List.of();
            }
            List<String> notes = new ArrayList<>();
            for (JsonNode item : node) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    notes.add(AgentSummaryCardContract.clip(item.asText(),
                            AgentSummaryCardContract.MAX_NOTE_CHARS));
                }
            }
            return List.copyOf(notes);
        } catch (JsonProcessingException e) {
            log.warn("汇总卡 notes 解析失败（{}），按空数组处理", e.getClass().getSimpleName());
            return List.of();
        }
    }
}
