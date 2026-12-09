package com.meetingnotes.model;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * P2-C2：一个任务创建时**解析完成**的模型选型（值对象，不依赖 Spring）。
 *
 * <p>三个字段就是写入 {@code task} 的三列：{@link #asrModel()} / {@link #llmModel()} /
 * {@link #snapshotJson()}。{@code llmModel == null} 是**纯离线（抽取式）**的合法语义，
 * 不是"没选"；{@code snapshotJson == null} 才是"目录匹配不到 / 不写快照"。
 *
 * <p>{@link #apply(JdbcTemplate, long, TaskModelSelection)} 在**任务创建同一事务**内调用
 * （各入口 service 在 INSERT task 之后、事务提交之前执行），一次写入、永不更新：
 * 快照是创建当时的证据，之后改价不改它。
 */
public record TaskModelSelection(String asrModel, String llmModel, String snapshotJson) {

    /** 目录匹配不到（或旧调用方不传选型）：不写任何列，任务照常创建。 */
    public static TaskModelSelection none() {
        return new TaskModelSelection(null, null, null);
    }

    public boolean hasSnapshot() {
        return snapshotJson != null;
    }

    /**
     * 把选型写进已建好的 task 行（同一事务）。{@code selection == null}（旧调用方）或
     * 无快照时是 no-op——保证历史入口与"目录缺失不阻塞主流程"两条口径都不变。
     *
     * <p>JSONB 参数用 {@code ?::jsonb}：驱动按字符串传，由 PostgreSQL 在服务端解析，
     * 不依赖 JDBC 厂商类型（与 V22 的 JSONB 列配套）。
     */
    public static void apply(JdbcTemplate jdbc, long taskId, TaskModelSelection selection) {
        if (selection == null || !selection.hasSnapshot()) {
            return;
        }
        jdbc.update("""
                        UPDATE task
                        SET asr_model = ?, llm_model = ?, model_selection_snapshot = ?::jsonb
                        WHERE id = ?
                        """,
                selection.asrModel(), selection.llmModel(), selection.snapshotJson(), taskId);
    }
}