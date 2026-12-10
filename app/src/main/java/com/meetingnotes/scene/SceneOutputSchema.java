package com.meetingnotes.scene;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * P3-C2：{@code scene_template.output_schema} 的只读视图与「白名单过滤」。
 *
 * <p>口径写死：
 * <ul>
 *   <li>字段集合 = schema {@code properties} 的键（保持 schema 定义顺序，提示词/落库顺序稳定）；</li>
 *   <li>模型输出只保留 schema 内字段：多余字段丢弃并 WARN（不写进 scene_output）；</li>
 *   <li>类型校验：{@code string} 必须是非空字符串，{@code array<string>} 只保留非空字符串元素；
 *       类型不符的字段丢弃并 WARN，**不降级主流程**（坏数据只影响该字段）；</li>
 *   <li>全部字段都拿不到 → null（与「未生成」同语义，不写 {@code {}}）。</li>
 * </ul>
 *
 * <p>本类不依赖 Spring / DB，schema 解析与过滤均为纯函数，便于单测锁定 D-268/D-269 相关字段集。
 */
public final class SceneOutputSchema {

    private static final Logger log = LoggerFactory.getLogger(SceneOutputSchema.class);

    /** 一个字段的期望类型（只覆盖 V20 种子用到的三种 + 兜底 OTHER）。 */
    public enum Kind {
        STRING,
        STRING_ARRAY,
        OBJECT_ARRAY,
        OTHER
    }

    public record Field(String name, Kind kind) {
    }

    private final String scene;
    private final List<Field> fields;

    private SceneOutputSchema(String scene, List<Field> fields) {
        this.scene = scene;
        this.fields = List.copyOf(fields);
    }

    public String scene() {
        return scene;
    }

    public List<Field> fields() {
        return fields;
    }

    /**
     * 该场景是否需要模型在结构化同一次调用里额外产出 scene_output：
     * 只有 course / shortvideo 的字段与既有四字段无重叠，需要显式要求；
     * generic 的 summary/keypoints/todos 可由既有解析结果派生，不额外增加 token。
     */
    public boolean asksModelForOutput() {
        return "course".equals(scene) || "shortvideo".equals(scene);
    }

    /**
     * 解析 output_schema；properties 缺失/为空/不是对象 → null（调用方回退既有行为，不炸结构化）。
     */
    public static SceneOutputSchema parse(String scene, JsonNode schema) {
        if (scene == null || scene.isBlank() || schema == null || !schema.isObject()) {
            return null;
        }
        JsonNode properties = schema.path("properties");
        if (!properties.isObject()) {
            return null;
        }
        List<Field> fields = new ArrayList<>();
        Iterator<String> names = properties.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            fields.add(new Field(name, kindOf(properties.path(name))));
        }
        return fields.isEmpty() ? null : new SceneOutputSchema(scene, fields);
    }

    private static Kind kindOf(JsonNode property) {
        String type = property.path("type").asText("");
        if ("string".equals(type)) {
            return Kind.STRING;
        }
        if ("array".equals(type)) {
            return "string".equals(property.path("items").path("type").asText(""))
                    ? Kind.STRING_ARRAY : Kind.OBJECT_ARRAY;
        }
        return Kind.OTHER;
    }

    /**
     * 白名单过滤 + 类型校验：保留 schema 字段，丢弃多余字段（WARN）与类型不符字段（WARN）。
     *
     * @return 过滤后的对象；source 非对象或没有任何可用字段 → null
     */
    public JsonNode filter(JsonNode source) {
        if (source == null || !source.isObject()) {
            log.warn("场景模板 {} 的 scene_output 不是 JSON 对象，按未生成处理", scene);
            return null;
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (Field field : fields) {
            allowed.add(field.name());
        }
        source.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                log.warn("场景模板 {} 丢弃 schema 外字段：{}", scene, name);
            }
        });
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        for (Field field : fields) {
            JsonNode value = source.get(field.name());
            if (value == null || value.isNull()) {
                log.warn("场景模板 {} 缺少 schema 字段：{}（其余字段照常）", scene, field.name());
                continue;
            }
            JsonNode kept = keep(field, value);
            if (kept != null) {
                out.set(field.name(), kept);
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** 单字段类型校验；不合法返回 null（已 WARN）。 */
    private JsonNode keep(Field field, JsonNode value) {
        return switch (field.kind()) {
            case STRING -> {
                if (!value.isTextual() || value.asText().isBlank()) {
                    log.warn("场景模板 {} 字段 {} 期望非空字符串，实际 {}，丢弃", scene, field.name(), value.getNodeType());
                    yield null;
                }
                yield JsonNodeFactory.instance.textNode(value.asText().trim());
            }
            case STRING_ARRAY -> keepStringArray(field, value);
            case OBJECT_ARRAY -> {
                if (!value.isArray()) {
                    log.warn("场景模板 {} 字段 {} 期望对象数组，实际 {}，丢弃", scene, field.name(), value.getNodeType());
                    yield null;
                }
                ArrayNode array = JsonNodeFactory.instance.arrayNode();
                for (JsonNode item : value) {
                    if (item.isObject()) {
                        array.add(item);
                    } else {
                        log.warn("场景模板 {} 字段 {} 丢弃非对象元素", scene, field.name());
                    }
                }
                yield array;
            }
            case OTHER -> value;
        };
    }

    private JsonNode keepStringArray(Field field, JsonNode value) {
        if (!value.isArray()) {
            log.warn("场景模板 {} 字段 {} 期望字符串数组，实际 {}，丢弃", scene, field.name(), value.getNodeType());
            return null;
        }
        ArrayNode array = JsonNodeFactory.instance.arrayNode();
        for (JsonNode item : value) {
            if (item.isTextual() && !item.asText().isBlank()) {
                array.add(item.asText().trim());
            } else {
                log.warn("场景模板 {} 字段 {} 丢弃非字符串/空元素", scene, field.name());
            }
        }
        return array;
    }
}