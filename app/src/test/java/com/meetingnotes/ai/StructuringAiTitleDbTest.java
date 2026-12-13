package com.meetingnotes.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * P6 卡片：AI 标题「只写一次」的**真实 SQL 语义**（H2 MODE=PostgreSQL，不是 mock 假绿）。
 *
 * <p>口径：{@code ai_title} 为空（NULL/空串）时才写；已有值一律保留——重跑/重新生成不覆盖首值。
 * 用户重命名在 {@code task.display_name}（{@link com.meetingnotes.task.TaskRenameService} 另一列），
 * 与 AI 标题互不覆写；卡片展示优先级 display_name &gt; ai_title &gt; original_name。
 */
class StructuringAiTitleDbTest {

    private static final String URL = "jdbc:h2:mem:aititle;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";

    private JdbcTemplate jdbc;
    private StructuringService service;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP TABLE IF EXISTS task_result");
        jdbc.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, ai_title VARCHAR(30))");
        jdbc.update("INSERT INTO task_result (task_id) VALUES (1)");
        // 只测 ai_title 落库语义，不触发 LLM / 场景路由：依赖传 null 即可（构造器不 deref）
        service = new StructuringService(null, null, null, new TodoService(), null, jdbc, true, 8000, null);
    }

    @Test
    void firstAiTitleWinsAndRerunNeverOverwrites() {
        assertEquals(1, service.writeAiTitleOnce(1L, "第一次标题"), "首次写入生效");
        assertEquals(0, service.writeAiTitleOnce(1L, "重跑新标题"), "已有值 → 0 行受影响（不覆盖）");
        assertEquals("第一次标题",
                jdbc.queryForObject("SELECT ai_title FROM task_result WHERE task_id = 1", String.class),
                "重跑/重新生成后仍是首次 AI 标题");
    }

    @Test
    void emptyExistingValueCanBeFilledOnceAndNullCandidateNeverWrites() {
        assertEquals(0, service.writeAiTitleOnce(1L, null), "无标题候选 → 不写");
        assertNull(jdbc.queryForObject("SELECT ai_title FROM task_result WHERE task_id = 1", String.class),
                "未写保持 NULL（前端回退 original_name）");

        jdbc.update("UPDATE task_result SET ai_title = '' WHERE task_id = 1");
        assertEquals(1, service.writeAiTitleOnce(1L, "补写标题"), "空串视同未写，允许补一次");
        assertEquals(0, service.writeAiTitleOnce(1L, "再写一次"), "补写后即锁定");
        assertEquals("补写标题",
                jdbc.queryForObject("SELECT ai_title FROM task_result WHERE task_id = 1", String.class));
    }
}