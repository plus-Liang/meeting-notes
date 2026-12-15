package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * P3a：笔记集请求体的**白名单校验**（从 {@link CollectionController} 原样搬出，逻辑/文案/错误码不变）。
 *
 * <p>只做形状与范围校验，不碰数据库；返回的入参供 controller 调 store。
 */
final class CollectionRequestParser {

    private static final Logger log = LoggerFactory.getLogger(CollectionRequestParser.class);

    private CollectionRequestParser() {
    }

    record CreateInput(String name, String description) {
    }

    record UpdateInput(String name, boolean namePresent,
                       String description, boolean descriptionPresent) {
    }

    /**
     * 新建白名单：只认 {@code name} + 可选 {@code description}；出现其它键（含 {@code user_id}）→ 400。
     * name 必须是非空字符串（trim 后 1..40）；description 可省略/null/空串（→ null），≤200。
     */
    static CreateInput validateCreate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!"name".equals(key) && !"description".equals(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        return new CreateInput(requireName(body.get("name")), optionalDescription(body.get("description")));
    }

    /**
     * PATCH 白名单：只认 {@code name} + {@code description}，至少一个；未传的字段保持原值。
     * description 显式传 null 或空串表示清空。
     */
    static UpdateInput validateUpdate(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!"name".equals(key) && !"description".equals(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        boolean namePresent = body.has("name");
        boolean descriptionPresent = body.has("description");
        if (!namePresent && !descriptionPresent) {
            throw invalid("至少提供 name 或 description");
        }
        String name = namePresent ? requireName(body.get("name")) : null;
        String description = descriptionPresent ? optionalDescription(body.get("description")) : null;
        return new UpdateInput(name, namePresent, description, descriptionPresent);
    }

    private static String requireName(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw invalid(CollectionContract.invalidNameReason());
        }
        String name = node.asText().trim();
        if (name.isEmpty() || name.length() > CollectionContract.NAME_MAX_CHARS) {
            throw invalid(CollectionContract.invalidNameReason());
        }
        return name;
    }

    private static String optionalDescription(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw invalid(CollectionContract.invalidDescriptionReason());
        }
        String description = node.asText().trim();
        if (description.length() > CollectionContract.DESCRIPTION_MAX_CHARS) {
            throw invalid(CollectionContract.invalidDescriptionReason());
        }
        return description.isEmpty() ? null : description;
    }

    /** {@code task_ids}：数组 1..50、每项正整数；请求内重复按一个算（已存在成员由 store 跳过）。 */
    static List<Long> parseTaskIds(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw invalid("请求体缺失或不是 JSON 对象");
        }
        Iterator<String> names = body.fieldNames();
        while (names.hasNext()) {
            String key = names.next();
            if (!"task_ids".equals(key)) {
                throw invalid("不支持的输入字段：" + abbreviate(key));
            }
        }
        JsonNode node = body.get("task_ids");
        if (node == null || !node.isArray()) {
            throw invalid("task_ids 必须是数组");
        }
        if (node.size() < 1 || node.size() > CollectionContract.MAX_ITEMS_PER_REQUEST) {
            throw invalid("task_ids 必须为 1.." + CollectionContract.MAX_ITEMS_PER_REQUEST + " 条");
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (JsonNode item : node) {
            ids.add(parsePositiveLong(item, "task_ids 的每一项必须是正整数"));
        }
        return List.copyOf(ids);
    }

    private static long parsePositiveLong(JsonNode node, String reason) {
        long value;
        if (node != null && node.isIntegralNumber() && node.canConvertToLong()) {
            value = node.asLong();
        } else if (node != null && node.isTextual()
                && node.asText().trim().matches("\\d{1,18}")) {
            value = Long.parseLong(node.asText().trim());
        } else {
            throw invalid(reason);
        }
        if (value <= 0) {
            throw invalid(reason);
        }
        return value;
    }

    /** 列表 limit：默认 20，范围 1..50；非数字/越界 → 400。 */
    static int parseLimit(String limit) {
        String text = limit == null ? "" : limit.trim();
        if (text.isEmpty()) {
            return CollectionContract.DEFAULT_LIMIT;
        }
        if (!text.matches("\\d{1,3}")) {
            throw invalid("limit 必须是正整数");
        }
        int value;
        try {
            value = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw invalid("limit 必须是正整数");
        }
        if (value < 1 || value > CollectionContract.MAX_LIMIT) {
            throw invalid("limit 必须在 1.." + CollectionContract.MAX_LIMIT + " 之间");
        }
        return value;
    }

    /** 搜索词：去空格、最长 100 字符（与材料选择弹窗 q 同口径）；空白 → null。 */
    static String parseQuery(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String trimmed = q.trim();
        if (trimmed.length() > 100) {
            throw invalid("q 最长 100 字符");
        }
        return trimmed;
    }

    private static ApiException invalid(String reason) {
        log.info("笔记集请求不合法：{}", reason);
        return new ApiException(400, CollectionContract.CODE_INVALID_PARAM,
                CollectionContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}
