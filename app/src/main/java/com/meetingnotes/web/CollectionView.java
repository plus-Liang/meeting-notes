package com.meetingnotes.web;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * P3a：持久笔记集的**对外视图**（只放白名单字段，不带任何材料正文）。
 *
 * <p>字段口径：
 * <ul>
 *   <li>{@code CollectionView.itemCount} 只数**当前仍可用的成员**（本人 + {@code DONE} + 未软删），
 *       与详情、Agent 解析同口径——成员被重跑成非 DONE 或软删后计数自然减少；</li>
 *   <li>{@code MaterialItem} 用于详情（{@code id/title/summary/type/updated_at}），
 *       标题派生与 {@link AgentMaterialsController} 一致（display_name → ai_title → 文件名 → 材料 #id）；</li>
 *   <li>全部响应 {@code Cache-Control: no-store}（用户数据不进缓存）。</li>
 * </ul>
 */
public final class CollectionView {

    private CollectionView() {
    }

    /** 列表项：集合元信息 + 当前可用成员数。 */
    public record Item(long id, String name, String description, long itemCount,
                       OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 列表外壳（无结果时 {@code items} 为空数组，不是 404）。 */
    public record Page(List<Item> items) {
    }

    /** 详情：集合元信息 + 当前可用材料（按加入集合时间倒序）。 */
    public record Detail(long id, String name, String description, long itemCount,
                         List<MaterialItem> items,
                         OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 详情里的材料最小字段（与 Agent 页「选择笔记」弹窗的展示口径一致）。 */
    public record MaterialItem(long id, String title, String summary, String type,
                               OffsetDateTime updatedAt) {
    }

    /** 添加材料的结果：{@code added} = 新增，{@code skipped} = 已在集合里被跳过。 */
    public record AddResult(long collectionId, int added, int skipped, long itemCount) {
    }

    /** 删除（集合软删 / 成员移除）的统一回执。 */
    public record Deleted(boolean deleted) {
    }
}