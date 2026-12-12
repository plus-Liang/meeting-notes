package com.meetingnotes.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6-P0：{@link TodoOwnerResolver} —— 说话人前缀被洗掉后，从 transcript 的行说话人回补 owner。
 *
 * <p>关键可证伪点：
 * <ul>
 *   <li>task 944 / 947 的真实形状能补出张三 / 王五；</li>
 *   <li>"不猜"：多说话人、命中行无前缀、只命中 1 个 token、提示语前缀 → 一律保持 null；</li>
 *   <li>已有 owner 一个字不改；null/空 transcript 与 null todos 不抛。</li>
 * </ul>
 */
class TodoOwnerResolverTest {

    /** task 944 实测形状：原文"张三：明天下午三点前把方案发到群里"，LLM 把前缀洗掉、owner=null。 */
    @Test
    void backfillsOwnerForTask944Shape() {
        String transcript = "张三：明天下午三点前把方案发到群里。\n李四：收到，我先把数据整理一下。";
        List<TodoService.TodoItem> todos = List.of(
                new TodoService.TodoItem("把方案发到群里", null, "明天下午三点前"));

        List<TodoService.TodoItem> resolved = TodoOwnerResolver.resolve(transcript, todos);

        assertEquals(new TodoService.TodoItem("把方案发到群里", "张三", "明天下午三点前"), resolved.get(0),
                "命中行前缀唯一 → 补 owner=张三；action/deadline 原样");
    }

    /** task 947 实测形状：action/owner 清洗后仍缺 owner，回补王五。 */
    @Test
    void backfillsOwnerForTask947Shape() {
        String transcript = "李四：海报周四前出。\n"
                + "王五：直播预告文案周五之前肯定给，别拖到下周。\n"
                + "赵六：好，我来安排投放。";
        List<TodoService.TodoItem> todos = List.of(
                new TodoService.TodoItem("直播预告文案周五之前给", null, "周五"));

        List<TodoService.TodoItem> resolved = TodoOwnerResolver.resolve(transcript, todos);

        assertEquals("王五", resolved.get(0).owner(), "中文 2-gram 命中 ≥2 → 补出王五");
    }

    /** 多个说话人都有同一动作 → 不能二选一（不猜）。 */
    @Test
    void multipleSpeakersKeepOwnerNull() {
        String transcript = "张三：明天下午三点前把方案发到群里。\n"
                + "李四：我也把方案发到群里吧。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(),
                "两个说话人都能匹配 → 保持 null，绝不替用户分配");
    }

    /** 命中行没有行首说话人前缀 → 不知道是谁，保持 null。 */
    @Test
    void lineWithoutSpeakerPrefixKeepsOwnerNull() {
        String transcript = "明天下午三点前把方案发到群里。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(), "无前缀 → null");
    }

    /** 多行命中时，只要有一行没有前缀也不补（无法确认说话人唯一）。 */
    @Test
    void anyMatchedLineWithoutPrefixAbortsBackfill() {
        String transcript = "张三：明天下午三点前把方案发到群里。\n"
                + "另外，把方案发到群里这件事再确认一下。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(), "存在无前缀命中行 → 不猜");
    }

    /** 已有 owner 是模型给的依据（TodoGrounding 已校验过），不得覆盖。 */
    @Test
    void existingOwnerIsNotOverwritten() {
        String transcript = "张三：明天下午三点前把方案发到群里。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", "王五", null));

        List<TodoService.TodoItem> resolved = TodoOwnerResolver.resolve(transcript, todos);

        assertEquals("王五", resolved.get(0).owner(), "已有 owner 一个字不改");
    }

    /** 只命中 1 个 token 不算同一句动作（避免"材料"这类泛词误配）。 */
    @Test
    void singleTokenHitIsNotEnough() {
        String transcript = "张三：材料已收到，我看看。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("整理材料", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(), "只命中'材料'1 个 token → null");
    }

    /** 关键 token 不足 2 个（两字 action 只有一个 2-gram）→ 证据不足，不猜。 */
    @Test
    void tooFewTokensCannotBackfill() {
        String transcript = "张三：跟进一下这个事。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("跟进", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(), "只有 1 个 token → null");
    }

    /** 提示语前缀（注意/待办/我们…）不是人名，沿用 TodoService 的黑名单。 */
    @Test
    void nonPersonPrefixIsNotUsedAsOwner() {
        String transcript = "注意：明天下午三点前把方案发到群里。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", null, null));

        assertNull(TodoOwnerResolver.resolve(transcript, todos).get(0).owner(), "注意/待办类前缀不得当负责人");
    }

    /** 英文说话人（≤4 字母前缀）+ 英文 token 也支持。 */
    @Test
    void englishSpeakerAndTokensAreSupported() {
        String transcript = "Alex: please send the report by Friday.";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("send the report", null, "Friday"));

        assertEquals("Alex", TodoOwnerResolver.resolve(transcript, todos).get(0).owner());
    }

    /** owner 是空白串（不是 null）同样视为缺失并回补。 */
    @Test
    void blankOwnerIsTreatedAsMissing() {
        String transcript = "张三：明天下午三点前把方案发到群里。";
        List<TodoService.TodoItem> todos = List.of(new TodoService.TodoItem("把方案发到群里", "   ", null));

        assertEquals("张三", TodoOwnerResolver.resolve(transcript, todos).get(0).owner());
    }

    /** 无匹配行 → 原样返回；空 transcript/null todos 不抛、不改行为。 */
    @Test
    void noMatchAndNullSafety() {
        List<TodoService.TodoItem> todos = List.of(
                new TodoService.TodoItem("把方案发到群里", null, null),
                new TodoService.TodoItem("整理材料", null, null));

        List<TodoService.TodoItem> noMatch = TodoOwnerResolver.resolve("今天天气不错。", todos);
        assertEquals(2, noMatch.size());
        assertNull(noMatch.get(0).owner());
        assertNull(noMatch.get(1).owner());

        assertEquals(todos, TodoOwnerResolver.resolve(null, todos), "null transcript → 原值返回");
        assertEquals(todos, TodoOwnerResolver.resolve("", todos), "空 transcript → 原值返回");
        assertTrue(TodoOwnerResolver.resolve("张三：把方案发到群里。", null).isEmpty(), "null todos → 空列表");
        assertTrue(TodoOwnerResolver.resolve("张三：把方案发到群里。", List.of()).isEmpty(), "空 todos → 空列表");
    }

    /** token 口径：中文 2-gram（不跨标点/数字）+ 英文词（≥2 字符、小写、去重保序）。 */
    @Test
    void tokensAreChineseBigramsAndEnglishWords() {
        assertEquals(List.of("把方", "方案", "案发", "发到", "到群", "群里",
                        "send", "the", "report", "q3"),
                TodoOwnerResolver.tokens("把方案发到群里 send the report Q3"));
        assertTrue(TodoOwnerResolver.tokens("   ").isEmpty(), "空白 action 没有 token");
    }

    /** 不修改入参列表（返回新列表），调用方可以继续持有原对象。 */
    @Test
    void doesNotMutateInputList() {
        List<TodoService.TodoItem> todos = new ArrayList<>();
        todos.add(new TodoService.TodoItem("把方案发到群里", null, null));

        TodoOwnerResolver.resolve("张三：明天下午三点前把方案发到群里。", todos);

        assertNull(todos.get(0).owner(), "入参保持原样（返回新列表）");
    }
}