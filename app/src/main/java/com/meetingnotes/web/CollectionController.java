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
 * 请求体白名单校验在 {@link CollectionRequestParser}（本类只做路由与响应装配）。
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
        CollectionRequestParser.CreateInput input = CollectionRequestParser.validateCreate(body);
        CollectionView.Item item = store.create(userId, input.name(), input.description());
        log.info("笔记集已创建：user={} collection={} name={}", userId, item.id(), item.name());
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(item);
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(name = "limit", required = false) String limit,
                                  @RequestParam(name = "q", required = false) String q) {
        long userId = UserContext.current();
        int parsed = CollectionRequestParser.parseLimit(limit);
        String keyword = CollectionRequestParser.parseQuery(q);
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
        CollectionRequestParser.UpdateInput input = CollectionRequestParser.validateUpdate(body);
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
        List<Long> taskIds = CollectionRequestParser.parseTaskIds(body);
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

    /* ---------------- 统一错误 ---------------- */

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

    private ApiException notFound() {
        return new ApiException(404, CollectionContract.CODE_COLLECTION_NOT_FOUND,
                CollectionContract.MSG_COLLECTION_NOT_FOUND);
    }
}
