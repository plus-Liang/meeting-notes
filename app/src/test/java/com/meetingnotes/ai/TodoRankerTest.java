package com.meetingnotes.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-P0C：待办确定性排序/合并。
 *
 * <p>口径（写死可解释，不新增 LLM 调用）：owner +3、deadline +2、可交付动词 +2、纯沟通词且无交付动词 -2、
 * action 长度 6–40 字 +1；同主题（中文 2-gram Jaccard ≥ 0.65）只保留分高者；排序稳定。
 * 断言都落在"顺序/是否保留/字段是否被改"上，不断言实现细节。
 */
class TodoRankerTest {

    private static TodoService.TodoItem todo(String action, String owner, String deadline) {
        return new TodoService.TodoItem(action, owner, deadline);
    }

    /** task 947 形状：9 条，人工 expected 4 条必须全部进入排序后前 5；3 条纯沟通项排到它们后面。 */
    @Test
    void task947ShapePutsExpectedItemsInTopFive() {
        List<TodoService.TodoItem> input = List.of(
                todo("把详情页主图和配图改完，周三前给我", "王五", "周三"),
                todo("直播预告文案周五之前肯定给，别拖到下周", "李四", "周五"),
                todo("尾款月底之前收齐", "张三", "月底"),
                todo("拆分口径今晚发群", "王五", null),
                todo("明天收集意见", null, "明天"),
                todo("渠道拆分", "赵六", null),
                todo("配图交给设计", null, null),
                todo("检查排期", null, null),
                todo("工单同步", null, null));

        List<TodoService.TodoItem> ranked = TodoRanker.rank(input);

        assertEquals(9, ranked.size(), "不丢非重复条目（B 自己截 5）");
        List<String> top5 = ranked.subList(0, 5).stream().map(TodoService.TodoItem::action).toList();
        assertTrue(top5.contains("把详情页主图和配图改完，周三前给我"), "expected：改图文，实际：" + top5);
        assertTrue(top5.contains("直播预告文案周五之前肯定给，别拖到下周"), "expected：直播文案，实际：" + top5);
        assertTrue(top5.contains("尾款月底之前收齐"), "expected：尾款，实际：" + top5);
        assertTrue(top5.contains("渠道拆分"), "expected：渠道拆分实现（原被沟通项挤出前 5），实际：" + top5);

        int lastExpected = Math.max(indexOf(ranked, "渠道拆分"),
                Math.max(indexOf(ranked, "尾款月底之前收齐"),
                        Math.max(indexOf(ranked, "把详情页主图和配图改完，周三前给我"),
                                indexOf(ranked, "直播预告文案周五之前肯定给，别拖到下周"))));
        assertTrue(indexOf(ranked, "拆分口径今晚发群") > lastExpected, "纯沟通项不得挤在 expected 之前");
        assertTrue(indexOf(ranked, "明天收集意见") > lastExpected, "纯沟通项不得挤在 expected 之前");
        assertTrue(indexOf(ranked, "工单同步") > lastExpected, "纯沟通项不得挤在 expected 之前");
    }

    /** task 945 形状：4 条都没有 owner/deadline，必须一条不删、字段不改；分数同者保持原顺序。 */
    @Test
    void task945ShapeKeepsAllItemsAndFieldsUntouched() {
        List<TodoService.TodoItem> input = List.of(
                todo("修改周报模板", null, null),
                todo("发群通知大家", null, null),
                todo("整理客户反馈", null, null),
                todo("检查排期", null, null));

        List<TodoService.TodoItem> ranked = TodoRanker.rank(input);

        assertEquals(4, ranked.size(), "无 owner/deadline 不得被删除");
        for (TodoService.TodoItem item : ranked) {
            assertNull(item.owner(), "owner 字段不得被排序改动：" + item.action());
            assertNull(item.deadline(), "deadline 字段不得被排序改动：" + item.action());
        }
        assertEquals(List.of("修改周报模板", "整理客户反馈", "检查排期", "发群通知大家"),
                ranked.stream().map(TodoService.TodoItem::action).toList(),
                "可交付项在前、纯沟通项在后；同分（改周报/整理反馈）保持原顺序");
    }

    /** 已有 owner/deadline 的条目排序后字段原样（对象值相等）。 */
    @Test
    void ownerAndDeadlineSurviveRanking() {
        TodoService.TodoItem withFields = todo("整理材料", "张三", "下周三");
        TodoService.TodoItem plain = todo("检查排期", null, null);

        List<TodoService.TodoItem> ranked = TodoRanker.rank(List.of(plain, withFields));

        assertEquals(withFields, ranked.get(0), "有 owner/deadline 的条目排前且字段逐字不变");
        assertEquals(plain, ranked.get(1));
    }

    /** 稳定排序：同分条目保持输入顺序。 */
    @Test
    void equalScoresKeepOriginalOrder() {
        List<TodoService.TodoItem> input = List.of(
                todo("整理材料", "张三", null),
                todo("修改方案", "李四", null),
                todo("提交报告", "王五", null));

        assertEquals(input, TodoRanker.rank(input), "同分条目必须保持原顺序");
    }

    /** 可交付动词与纯沟通词同时命中时只算交付（"同步上线进度"不扣分）。 */
    @Test
    void deliverableVerbCancelsCommunicationPenalty() {
        assertEquals(-2, TodoRanker.score(todo("工单同步", null, null)), "只有沟通词 → -2");
        assertEquals(3, TodoRanker.score(todo("同步上线进度", null, null)), "同步 + 上线：+2 交付 +1 长度，不扣沟通分");

        List<TodoService.TodoItem> ranked = TodoRanker.rank(List.of(
                todo("同步进度", null, null), todo("同步上线进度", null, null)));
        assertEquals("同步上线进度", ranked.get(0).action());
    }

    /** action 里的时间词不当作 deadline（不猜）：同长 action 带不带"今晚"得分相同，只有 deadline 字段才 +2。 */
    @Test
    void timeWordsInsideActionScoreNothing() {
        int withoutTimeWord = TodoRanker.score(todo("整理材料初稿", null, null));
        int withTimeWord = TodoRanker.score(todo("整理材料今晚", null, null));
        assertEquals(withoutTimeWord, withTimeWord, "action 里的时间词不加分");
        assertEquals(withoutTimeWord + 2, TodoRanker.score(todo("整理材料今晚", null, "今晚")),
                "只有 deadline 字段非空才 +2");
    }

    /** 长度加分区间 6–40 字（含边界）。 */
    @Test
    void lengthBonusOnlyWithinSixToForty() {
        assertEquals(2, TodoRanker.score(todo("完成交付", null, null)), "4 字：无长度分");
        assertEquals(2, TodoRanker.score(todo("完成交付了", null, null)), "5 字：无长度分");
        assertEquals(3, TodoRanker.score(todo("完成交付了吧", null, null)), "6 字：+1");
        assertEquals(3, TodoRanker.score(todo("完成" + "啊".repeat(38), null, null)), "40 字：+1");
        assertEquals(2, TodoRanker.score(todo("完成" + "啊".repeat(39), null, null)), "41 字：无长度分");
    }

    /** 同主题（Jaccard ≥ 0.65）只保留分高者；非重复项不受影响。 */
    @Test
    void sameTopicDuplicateKeepsHigherScoringItem() {
        TodoService.TodoItem low = todo("整理会议纪要", null, null);
        TodoService.TodoItem high = todo("整理会议纪要初稿", "张三", null);
        TodoService.TodoItem other = todo("检查排期", null, null);

        List<TodoService.TodoItem> ranked = TodoRanker.rank(List.of(low, high, other));

        assertEquals(2, ranked.size(), "同主题重复项合并为一条，非重复项保留");
        assertEquals(high, ranked.get(0), "保留分高者");
        assertFalse(ranked.contains(low), "分低者被同主题合并");
        assertTrue(ranked.contains(other), "非重复项不丢");
    }

    /** 同主题同分：保留先出现的那条（原顺序）。 */
    @Test
    void sameTopicEqualScoreKeepsEarlierItem() {
        TodoService.TodoItem first = todo("整理会议纪要初稿", null, null);
        TodoService.TodoItem second = todo("整理会议纪要初稿全文", null, null);

        List<TodoService.TodoItem> ranked = TodoRanker.rank(List.of(first, second));

        assertEquals(List.of(first), ranked, "同分合并保留先出现者");
    }

    /** Jaccard 阈值以下不合并：只共享"整理"的两条不同事项都保留。 */
    @Test
    void differentTopicsBelowThresholdAreNotMerged() {
        TodoService.TodoItem left = todo("整理材料", null, null);
        TodoService.TodoItem right = todo("整理方案", null, null);

        List<TodoService.TodoItem> ranked = TodoRanker.rank(List.of(left, right));

        assertEquals(2, ranked.size(), "2-gram Jaccard < 0.65 → 不是同一事项，不合并");
    }

    /** 空输入/空元素不抛异常，返回空列表。 */
    @Test
    void nullAndEmptyInputsAreSafe() {
        assertTrue(TodoRanker.rank(null).isEmpty());
        assertTrue(TodoRanker.rank(List.of()).isEmpty());
        List<TodoService.TodoItem> withNull = new ArrayList<>();
        withNull.add(null);
        assertTrue(TodoRanker.rank(withNull).isEmpty(), "null 元素跳过（防御）");
    }

    private static int indexOf(List<TodoService.TodoItem> todos, String action) {
        for (int i = 0; i < todos.size(); i++) {
            if (action.equals(todos.get(i).action())) {
                return i;
            }
        }
        return -1;
    }
}