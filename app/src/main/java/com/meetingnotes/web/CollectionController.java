package com.meetingnotes.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * P3a：持久笔记集的**公开读写面** {@code /api/v1/collections}（登录 Bearer，用户隔离）。
 *
 * <p>身份只从 {@link UserContext} 取；请求体里的 {@code user_id} 等未知键一律 400。
 * 集合不存在 / 非本人 / 已软删 → 404 {@code COLLECTION_NOT_FOUND}（不泄露存在性）。
 *
 * <p>端点（本卡新增，不改任何既有端点）：
 * <ul>
 *   <li>{@code POST /api/v1/collections} body {@code {name, description?}} → 201 列表项；</li>
 *   <li>{@code GET /api/v1/collections?limit=20&q=} → {@code {items:[...]}}（含 item_count，软删不返回）；</li>
 *   <li>{@code GET /api/v1/collections/{id}} → 详情（材料 id/title/summary/type/updated_at）；</li>
 *   <li>{@code PATCH /api/v1/collections/{id}} body {@code {name?, description?}} → 200 列表项；</li>
 *   <li>{@code DELETE /api/v1/collections/{id}} → {@code {deleted:true}}（软删，不物理删）；</li>
 *   <li>{@code POST /api/v1/collections/{id}/items} body {@code {task_ids[1..50]}} → 添加结果
 *       （全部合法才加；已在集合里的跳过）；</li>
 *   <li>{@code DELETE /api/v1/collections/{id}/items/{taskId}} → {@code {deleted:true}}。</li>
 * </ul>
 *
 * <p>七个端点全部 {@code Cache-Control: no-store}；写操作不占 Agent 额度、不写 task/task_result。
 */
@RestController
@RequestMapping("/api/v1/collections")
public class CollectionController {

    private static final Logger log = LoggerFactory.getLogger(CollectionController.class);

    private final CollectionStore store;

    public CollectionController(CollectionStore store) {
        this.store = store;
    }

    /* ---------------- 集合 CRUD ---------------- */

    @PostMapping
    public ResponseEntity<?> create(@RequestBody(required = false) JsonNode body) {
        long userId = UserContext.current();
        CreateInput input = validateCreate(body);
        CollectionView.Item item = store.create(userId, input.name(), input.description());
        log.info("笔记集已创建：user={} collection={} name={}", userId, item.id(), item.name());
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(item);
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(name = "limit", required = false) String limit,
                                  @RequestParam(name = "q", required = false) String q) {
        long userId = UserContext.current();
        int parsed = parseLimit(limit);
        String keyword = parseQuery(q);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(store.list(userId, parsed, keyword));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> get(@PathVariable("id") String id) {
        long userId = UserContext.current();
        long collectionId = parsePathId(id, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
        CollectionView.Detail detail = store.find(userId, collectionId)
                .orElseThrow(this::notFound);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(detail);
    }

    @PatchMapping("/{id}")
    public ResponseEntity<?> update(@PathVariable("id") String id,
                                    @RequestBody(required = false) JsonNode body) {
        long userId = UserContext.current();
        long collectionId = parsePathId(id, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
        UpdateInput input = validateUpdate(body);
        CollectionView.Item item = store.update(userId, collectionId,
                        input.name(), input.namePresent(),
                        input.description(), input.descriptionPresent())
                .orElseThrow(this::notFound);
        log.info("笔记集已更新：user={} collection={}", userId, collectionId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(item);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> delete(@PathVariable("id") String id) {
        long userId = UserContext.current();
        long collectionId = parsePathId(id, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
        if (!store.softDelete(userId, collectionId)) {
            throw notFound();
        }
        log.info("笔记集已软删：user={} collection={}", userId, collectionId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new CollectionView.Deleted(true));
    }

    /* ---------------- 成员 ---------------- */

    @PostMapping("/{id}/items")
    public ResponseEntity<?> addItems(@PathVariable("id") String id,
                                      @RequestBody(required = false) JsonNode body) {
        long userId = UserContext.current();
        long collectionId = parsePathId(id, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
        List<Long> taskIds = parseTaskIds(body);
        CollectionView.AddResult result = store.addItems(userId, collectionId, taskIds);
        log.info("笔记集加材料：user={} collection={} added={} skipped={}",
                userId, collectionId, result.added(), result.skipped());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @DeleteMapping("/{id}/items/{taskId}")
    public ResponseEntity<?> removeItem(@PathVariable("id") String id,
                                        @PathVariable("taskId") String taskId) {
        long userId = UserContext.current();
        long collectionId = parsePathId(id, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
        long parsedTaskId = parsePathId(taskId, AgentSessionContract.CODE_TASK_NOT_FOUND,
                AgentSessionContract.MSG_TASK_NOT_FOUND);
        store.removeItem(userId, collectionId, parsedTaskId);
        log.info("笔记集移除材料：user={} collection={} task={}", userId, collectionId, parsedTaskId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new CollectionView.Deleted(true));
    }

    /* ---------------- 输入校验 ---------------- */

    private record CreateInput(String name, String description) {
    }

    private record UpdateInput(String name, boolean namePresent,
                               String description, boolean descriptionPresent) {
    }

    /**
     * 新建白名单：只认 {@code name} + 可选 {@code description}；出现其它键（含 {@code user_id}）→ 400。
     * name 必须是非空字符串（trim 后 1..40）；description 可省略/null/空串（→ null），≤200。
     */
    private CreateInput validateCreate(JsonNode body) {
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
    private UpdateInput validateUpdate(JsonNode body) {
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

    private String requireName(JsonNode node) {
        if (node == null || !node.isTextual()) {
            throw invalid(CollectionContract.invalidNameReason());
        }
        String name = node.asText().trim();
        if (name.isEmpty() || name.length() > CollectionContract.NAME_MAX_CHARS) {
            throw invalid(CollectionContract.invalidNameReason());
        }
        return name;
    }

    private String optionalDescription(JsonNode node) {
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
    private List<Long> parseTaskIds(JsonNode body) {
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

    private long parsePositiveLong(JsonNode node, String reason) {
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
    private int parseLimit(String limit) {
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
    private String parseQuery(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String trimmed = q.trim();
        if (trimmed.length() > 100) {
            throw invalid("q 最长 100 字符");
        }
        return trimmed;
    }

    /** 路径 id：非法形状按「不存在」处理（404，而不是把野串带进 SQL）。 */
    private long parsePathId(String raw, String code, String message) {
        String text = raw == null ? "" : raw.trim();
        if (!text.matches("\\d{1,18}")) {
            throw new ApiException(404, code, message);
        }
        long value = Long.parseLong(text);
        if (value <= 0) {
            throw new ApiException(404, code, message);
        }
        return value;
    }

    /* ---------------- 统一错误 ---------------- */

    private ApiException notFound() {
        return new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
    }

    private ApiException invalid(String reason) {
        log.info("笔记集请求不合法：{}", reason);
        return new ApiException(400, CollectionContract.CODE_INVALID_PARAM,
                CollectionContract.MSG_INVALID_PARAM);
    }

    private static String abbreviate(String value) {
        String text = value == null ? "" : value;
        return text.length() <= 40 ? text : text.substring(0, 40);
    }
}