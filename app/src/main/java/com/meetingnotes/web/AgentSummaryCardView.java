package com.meetingnotes.web;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * P2b：汇总卡的**对外白名单视图**（列表 / 详情 / 保存回执共用）。
 *
 * <p>为什么复用 {@link AgentSessionView.ActionItem} / {@link AgentSessionView.Source}：
 * 入库与出参都是同一套白名单结构（who/what/when/evidence… 与 task_id/turn/quote），
 * 复用可保证「存进去的字段」与「浏览器能看到的字段」永远一致；{@code confirmation} 在
 * 保存时由 {@link AgentSessionView} 恒置 {@code pending}，本类不提供改成 confirmed 的入口。
 *
 * <p>字段（snake_case 由全局 Jackson 策略转换）：{@code id / title / summary /
 * action_items / sources / notes / source_task_ids / created_at / updated_at}；
 * {@code content_md} 只落库、不出参（内部复用，避免把同一份内容再传一遍）。
 */
public record AgentSummaryCardView(
        long id,
        String title,
        String summary,
        List<AgentSessionView.ActionItem> actionItems,
        List<AgentSessionView.Source> sources,
        List<String> notes,
        List<Long> sourceTaskIds,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    /** 列表一项（只给侧栏需要的字段；summary 已截断，详情才给全文）。 */
    public record Item(long id, String title, String summary, List<Long> sourceTaskIds,
                       OffsetDateTime createdAt) {
    }

    /** 列表响应（固定 {@code {items:[]}} 形状）。 */
    public record Page(List<Item> items) {
    }

    /** 软删回执（幂等语义由 controller 决定：已删/非本人一律 404）。 */
    public record Deleted(boolean deleted) {
    }
}