package com.meetingnotes.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T3.3 / F-5：待办解析口径——提示词"最多 20 条"（模型不遵守，实测 21 条）、
 * 代码层截断 20 条、空 action 丢弃、owner/deadline 缺失归一化为 null、缺 todos 数组按解析失败处理。
 *
 * <p>T3.3 起 {@link TodoService} 不再自己发起 LLM 调用（摘要+关键词+待办已合并成一次调用，F-7），
 * 只负责"解析一次 JSON 里的 todos"；"不重试/只调用一次"的可证伪断言在
 * {@link StructuringServiceTest}（{@code verify(model, times(1)).call(...)}）。
 *
 * <p>P6-C2e：解析后做说话人前缀清洗（"王五：正文" → owner=王五、action=正文），
 * 不改提示词、不摘要/改写/截断/拆条；owner 依据仍由 {@link TodoGrounding} 校验。
 *
 * <p>P6-B：提示词选择口径——只列可交付/可验收行动，纯沟通子步骤合并、同一事项最多一条、优先 2–5 条
 * （task 947 实测 9 条含发群/收集意见/同步等过程项，人工 expected 只要 4 条）。
 */
class TodoServiceTest {

    private final TodoService service = new TodoService();
    private final ObjectMapper mapper = new ObjectMapper();

    private List<TodoService.TodoItem> parse(String json) throws Exception {
        return service.parse(mapper.readTree(json));
    }

    @Test
    void promptSectionRequiresStrictJsonNoGuessAndAtMost20() {
        String prompt = TodoService.promptSection();

        assertTrue(prompt.contains("todos"), "输出形状必须是 todos 数组");
        assertTrue(prompt.contains("最多 20 条"), "F-5：硬上限必须是 20 条（P6-B 仅提示词引导优先 2–5 条，MAX_TODOS=20 不变）");
        assertTrue(prompt.contains("严禁猜测"), "owner/deadline 未知必须为 null，不许猜");
        assertTrue(prompt.contains("不得编造或引申"), "action 必须有 transcript 依据");
        assertTrue(prompt.contains("不要换算成具体日期"), "D-076：相对时间词保留原词");
        /* T4.16b/D-107：待办语义收紧——讲者演示动作/举例/知识点罗列/流程讲解不算待办 */
        assertTrue(prompt.contains("明确要求听众/参会者去做的行动项"), "必须只列听众的行动项");
        assertTrue(prompt.contains("演示动作"), "演示动作不得算待办（s2 实测误判：登录账号给观众看）");
        assertTrue(prompt.contains("宁少不滥"), "教程类 0-8 条，宁少不滥");
        /* T4.19/D-110：三类区分——已议定才列入；讨论中未定与纯知识/观点/资讯不列入；owner 未点名一律 null */
        assertTrue(prompt.contains("区分三类"), "三类区分口径必须进提示词");
        assertTrue(prompt.contains("已议定的待办"), "已议定待办才列入");
        assertTrue(prompt.contains("讨论中未定"), "讨论中未定（可以考虑/再看看）不列入");
        assertTrue(prompt.contains("纯知识/观点/资讯"), "纯知识/观点/资讯不列入");
        assertTrue(prompt.contains("未点名一律 null"), "owner 未点名一律 null（D-110 实测：观念条不得带人名）");
        /* P6-B：只列可交付/可验收行动；发群/同步/收集意见等过程项不单独成条；同一事项不拆碎；优先 2–5 条 */
        assertTrue(prompt.contains("只列可交付/可验收的行动"), "P6-B：todos 只列可交付/可验收行动");
        assertTrue(prompt.contains("纯沟通动作不单独列"), "P6-B：发群/同步/通知等纯沟通动作不单独列");
        assertTrue(prompt.contains("发群") && prompt.contains("同步") && prompt.contains("收集意见"),
                "P6-B：纯沟通动作示例必须进提示词（task 947：今晚发群/明天收集意见被拆成多条）");
        assertTrue(prompt.contains("除非它本身就是唯一交付物"), "P6-B：纯沟通动作仅在自身即唯一交付物时列入");
        assertTrue(prompt.contains("同一事项最多一条"), "P6-B：同一事项不得拆成多条");
        assertTrue(prompt.contains("今晚发群 / 明天收集意见 / 后天实现"), "P6-B：反例必须显式禁止（拆分口径/收集意见/实现）");
        assertTrue(prompt.contains("2–5 条优先"), "P6-B：输出条数优先 2–5 条（MAX_TODOS=20 硬上限不变）");
        assertTrue(prompt.contains("只保留最重要的 5 条"), "P6-B：超过 5 条时只保留最重要的 5 条");
    }

    @Test
    void validTodosJsonParsesAllFields() throws Exception {
        List<TodoService.TodoItem> todos = parse(
                "{\"todos\":[{\"action\":\"整理会议纪要\",\"owner\":\"张三\",\"deadline\":\"周五\"}]}");

        assertEquals(1, todos.size());
        assertEquals(new TodoService.TodoItem("整理会议纪要", "张三", "周五"), todos.get(0));
    }

    @Test
    void missingOwnerDeadlineToleratedAsNull() throws Exception {
        List<TodoService.TodoItem> todos = parse("{\"todos\":[{\"action\":\"发周报\"}]}");

        assertEquals(new TodoService.TodoItem("发周报", null, null), todos.get(0));
    }

    @Test
    void blankActionEntriesDroppedRatherThanGuessed() throws Exception {
        List<TodoService.TodoItem> todos = parse(
                "{\"todos\":[{\"action\":\"\",\"owner\":\"张三\"},{\"action\":\"发周报\"}]}");

        assertEquals(1, todos.size(), "空 action 的条目丢弃");
        assertEquals("发周报", todos.get(0).action());
    }

    @Test
    void emptyTodosArrayIsValidBusinessResult() throws Exception {
        assertTrue(parse("{\"todos\":[]}").isEmpty(), "合法的空 todos 是正常结果（[] 而不是解析失败）");
    }

    @Test
    void todosTruncatedTo20InCode() throws Exception {
        StringBuilder json = new StringBuilder("{\"todos\":[");
        for (int i = 1; i <= 25; i++) {
            json.append(i == 1 ? "" : ",").append("{\"action\":\"事项").append(i).append("\"}");
        }
        json.append("]}");

        List<TodoService.TodoItem> todos = parse(json.toString());

        assertEquals(TodoService.MAX_TODOS, todos.size(), "F-5：代码层必须截断到 20 条（模型会输出 21+ 条）");
        assertEquals("事项1", todos.get(0).action());
        assertEquals("事项20", todos.get(19).action());
    }

    @Test
    void missingTodosArrayTreatedAsParseFailure() {
        assertThrows(IllegalArgumentException.class, () -> service.parse(mapper.readTree("{\"summary\":\"形状不对\"}")),
                "缺 todos 数组 = 解析失败（上层三字段一起留空并降级）");
    }

    /* ---- P6-C2e：说话人前缀后处理（task 947 实测 action="王五：直播预告文案…"、owner=null） ---- */

    @Test
    void speakerPrefixMovesIntoOwnerForTask947Shape() throws Exception {
        List<TodoService.TodoItem> todos = parse("{\"todos\":[{\"action\":\"王五：直播预告文案周五之前肯定给，别拖到下周。\","
                + "\"owner\":null,\"deadline\":\"周五\"}]}");

        assertEquals(1, todos.size());
        assertEquals(new TodoService.TodoItem("直播预告文案周五之前肯定给，别拖到下周。", "王五", "周五"),
                todos.get(0), "前缀搬成 owner，正文去掉前缀（不摘要、不改标点），deadline 原样");
    }

    @Test
    void existingOwnerNotOverwrittenByPrefix() throws Exception {
        List<TodoService.TodoItem> todos = parse(
                "{\"todos\":[{\"action\":\"王五：直播预告文案\",\"owner\":\"赵六\"}]}");

        assertEquals(new TodoService.TodoItem("王五：直播预告文案", "赵六", null), todos.get(0),
                "已有非空 owner 时 action 一个字不动（不覆盖、不二次清洗）");
    }

    @Test
    void halfWidthColonPrefixAlsoNormalized() throws Exception {
        List<TodoService.TodoItem> todos = parse("{\"todos\":[{\"action\":\"李四: 整理直播数据\"}]}");

        assertEquals(new TodoService.TodoItem("整理直播数据", "李四", null), todos.get(0),
                "半角冒号同样适用（模型两种冒号都会输出）");
    }

    @Test
    void nonPersonPrefixesLeftUntouched() throws Exception {
        List<TodoService.TodoItem> todos = parse("{\"todos\":["
                + "{\"action\":\"注意：周五前交周报\"},"
                + "{\"action\":\"备注：会议室改到 3 楼\"},"
                + "{\"action\":\"待办：整理纪要\"},"
                + "{\"action\":\"TODO: 发预告\"},"
                + "{\"action\":\"Note: 录音已上传\"},"
                + "{\"action\":\"我们：下周一起过一遍\"}]}");

        assertEquals(6, todos.size());
        for (TodoService.TodoItem todo : todos) {
            assertNull(todo.owner(), "提示语/标签/代词前缀不是人名，不得搬成 owner：" + todo.action());
        }
        assertEquals("注意：周五前交周报", todos.get(0).action());
        assertEquals("TODO: 发预告", todos.get(3).action(), "非人名前缀时 action 保持原样，不做任何改写");
        assertEquals("我们：下周一起过一遍", todos.get(5).action(), "代词不是负责人（D-110：owner 必须点名）");
    }

    @Test
    void emptyBodyAfterPrefixNotTreatedAsOwner() throws Exception {
        List<TodoService.TodoItem> todos = parse(
                "{\"todos\":[{\"action\":\"王五：\"},{\"action\":\"王五：   \"}]}");

        assertEquals(2, todos.size());
        assertNull(todos.get(0).owner(), "冒号后无正文：不搬 owner");
        assertEquals("王五：", todos.get(0).action());
        assertEquals("王五：", todos.get(1).action(),
                "只有空白正文同样不处理（既有 parse 本就会 trim 首尾空白，不新增行为）");
        assertNull(todos.get(1).owner());
    }

    @Test
    void numericOrSingleCharPrefixNotTreatedAsOwner() throws Exception {
        List<TodoService.TodoItem> todos = parse(
                "{\"todos\":[{\"action\":\"1：整理纪要\"},{\"action\":\"王：整理纪要\"}]}");

        assertNull(todos.get(0).owner(), "数字前缀不是人名");
        assertEquals("1：整理纪要", todos.get(0).action());
        assertNull(todos.get(1).owner(), "单字前缀不按人名处理（避免把语气词/编号当人名）");
        assertEquals("王：整理纪要", todos.get(1).action());
    }

    @Test
    void multiSentenceBodyStaysOneTodo() throws Exception {
        List<TodoService.TodoItem> todos = parse("{\"todos\":["
                + "{\"action\":\"王五：先出海报，再发预告。周四前给我。\"},"
                + "{\"action\":\"李四：第一句。\\n第二句。\"}]}");

        assertEquals(2, todos.size(), "多句/多行正文不拆条");
        assertEquals(new TodoService.TodoItem("先出海报，再发预告。周四前给我。", "王五", null), todos.get(0),
                "正文保留句号与多句");
        assertEquals(new TodoService.TodoItem("第一句。\n第二句。", "李四", null), todos.get(1),
                "换行正文整段保留（只去首尾空白）");
    }

    @Test
    void prefixDerivedOwnerSurvivesGrounding() throws Exception {
        String transcript = "王五：直播预告文案周五之前肯定给，别拖到下周。";
        List<TodoService.TodoItem> parsed = parse(
                "{\"todos\":[{\"action\":\"王五：直播预告文案周五之前肯定给，别拖到下周。\"}]}");

        List<TodoService.TodoItem> kept = TodoGrounding.validate(parsed, transcript);

        assertEquals(1, kept.size(), "清洗后的 action 仍有原文依据，不被 D-076 误杀");
        assertEquals("王五", kept.get(0).owner(), "owner 来自 transcript 前缀 → 依据校验通过并保留");
        assertEquals("直播预告文案周五之前肯定给，别拖到下周。", kept.get(0).action());
    }
}
