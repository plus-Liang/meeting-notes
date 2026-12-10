package com.meetingnotes.task;

import com.meetingnotes.ai.StructuringService;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.scene.Scene;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Set;

/**
 * 换模板 / 改场景重跑（T4.26 / F-17 / P3-C1）：同一任务用**已存 transcript** 重跑结构化，换模板出新摘要/关键词/待办/要点。
 * 边界：不重跑 ASR、不新建任务、不扣任务配额（不触任何配额表）。
 *
 * <p>P3-C1 场景改判：{@link #changeScene} 先写 {@code task.scene}（{@code scene_confidence} 清 NULL——人工判断没有模型置信度，
 * 保留旧值会让前端显示与场景不符的百分比），再按 scene→既有模板映射（generic 走默认 meeting）**只触发一次**结构化；
 * 不改 task_result.transcript、不调用 ASR、不新增 ASR 用量行。模板路由到 scene_template 是 P3-C2 的范围。
 *
 * <p>事务（TransactionTemplate 显式包裹）+ 并发：先 {@code SELECT ... FOR UPDATE NOWAIT} 锁任务行——
 * 第二个并发请求拿不到锁立即失败 → 409 {@code TASK_BUSY}（快速失败，不排队）；
 * 拿到锁后读写状态与 transcript（result 行同事务再锁），全程同一事务：结构化失败抛异常 → 回滚，
 * 旧结果 + 旧模板（改判时还有旧 scene）原样保留，**不写半截**。LLM 调用在事务内持行锁（v1 单用户，冲突面只有并发重跑本身）。
 *
 * <p>错误口径：不存在/非本人 → 404 {@code TASK_NOT_FOUND}；非 DONE → 409 {@code TASK_BUSY}；
 * 空/空转写 → 400 {@code INVALID_PARAM}；非法 scene → 400 {@code INVALID_PARAM}；
 * 结构化降级链耗尽 → 500 {@code INTERNAL_ERROR}（明确说明已保留原结果）。
 */
@Service
public class RestructureService {

    private static final Logger log = LoggerFactory.getLogger(RestructureService.class);

    /** K-79：NOWAIT 锁冲突在生产里以 {@code UncategorizedSQLException}(SQLState 55P03) 出现——Spring 的
     *  异常翻译只把少数场景翻成 {@link CannotAcquireLockException}，**只认异常类会漏**（单测 mock 对、生产红）。
     *  因此按 most specific cause 的 SQLState 判：55P03（lock_not_available）/40001（serialization_failure）/
     *  40P01（deadlock_detected）→ 409；其余 DataAccessException **原样抛出**（保持 500，禁止 catch-all 吞异常）。 */
    private static final Set<String> LOCK_CONFLICT_SQLSTATES = Set.of("55P03", "40001", "40P01");

    private static final String SCENE_INVALID_MESSAGE =
            "scene 必填且只支持 meeting/course/shortvideo/generic（interview 归入 generic）";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final StructuringService structuringService;

    /** 重跑响应（snake_case：task_id/template/ai_tier，前端拿后刷新详情）。 */
    public record RestructureResponse(long taskId, String template, String aiTier) {
    }

    /** 改判响应（202）：任务 id + 新场景 + 当前状态（同步重跑完成后恒 DONE）。 */
    public record SceneChangeResponse(long taskId, String scene, String status) {
    }

    public RestructureService(JdbcTemplate jdbc, TransactionTemplate tx, StructuringService structuringService) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.structuringService = structuringService;
    }

    /** template 已由 controller 经 {@link TemplateResolver#validateExplicit} 校验并规范化（非空）。 */
    public RestructureResponse restructure(long userId, long taskId, String template) {
        RestructureResponse resp = tx.execute(status -> restructureInTx(userId, taskId, template));
        return resp == null
                ? new RestructureResponse(taskId, template, null) : resp;
    }

    /**
     * P3-C1 场景改判：写 task.scene → 一次结构化重跑（不重跑 ASR）。scene 由 controller 先校验，
     * 这里再防御性校验一次（service 也可能被其它入口调用）。
     */
    public SceneChangeResponse changeScene(long userId, long taskId, String scene) {
        Scene target = Scene.fromApi(scene);
        if (target == null) {
            throw new ApiException(400, "INVALID_PARAM", SCENE_INVALID_MESSAGE);
        }
        SceneChangeResponse resp = tx.execute(status -> changeSceneInTx(userId, taskId, target));
        return resp == null ? new SceneChangeResponse(taskId, target.code(), "DONE") : resp;
    }

    private RestructureResponse restructureInTx(long userId, long taskId, String template) {
        lockDoneTask(userId, taskId);
        String transcript = lockedTranscript(taskId);
        if (transcript == null || transcript.isBlank()) {
            throw new ApiException(400, "INVALID_PARAM", "该任务没有可重新生成的转写内容");
        }
        boolean ok = structuringService.structure(taskId, transcript, template);
        if (!ok) {
            throw new ApiException(500, "INTERNAL_ERROR", "重新生成失败（结构化未产出结果），已保留原摘要/关键词/待办/要点与模板");
        }
        String aiTier = jdbc.queryForObject("SELECT ai_tier FROM task_result WHERE task_id = ?", String.class, taskId);
        return new RestructureResponse(taskId, template, aiTier);
    }

    private SceneChangeResponse changeSceneInTx(long userId, long taskId, Scene target) {
        lockDoneTask(userId, taskId);
        String transcript = lockedTranscript(taskId);
        if (transcript == null || transcript.isBlank()) {
            throw new ApiException(400, "INVALID_PARAM", "该任务没有可重新生成的转写内容");
        }
        // 人工改判没有模型置信度：清 NULL，避免前端显示「会议 92%」这类与新场景不符的旧百分比
        jdbc.update("UPDATE task SET scene = ?, scene_confidence = NULL, updated_at = now() WHERE id = ? AND user_id = ?",
                target.code(), taskId, userId);
        log.info("场景改判：task={} → {}（scene_confidence 清空），触发一次结构化重跑（不重跑 ASR）",
                taskId, target.code());
        boolean ok = structuringService.structure(taskId, transcript, target.template());
        if (!ok) {
            throw new ApiException(500, "INTERNAL_ERROR",
                    "改判后重新生成失败（结构化未产出结果），已保留原摘要/关键词/待办/要点与场景");
        }
        return new SceneChangeResponse(taskId, target.code(), "DONE");
    }

    /** 锁任务行并校验「存在/本人 + DONE」；锁冲突 → 409（K-79 口径）。 */
    private void lockDoneTask(long userId, long taskId) {
        String status;
        try {
            status = jdbc.query("SELECT status FROM task WHERE id = ? AND user_id = ? AND deleted_at IS NULL FOR UPDATE NOWAIT",
                    rs -> rs.next() ? rs.getString(1) : null, taskId, userId);
        } catch (CannotAcquireLockException e) {
            /* Spring 已翻译为锁获取失败的兼容分支（非 PG NOWAIT 场景） */
            throw lockConflict();
        } catch (DataAccessException e) {
            if (isLockConflict(e)) {
                throw lockConflict();
            }
            throw e; /* 非锁冲突原样抛（保持 500，禁止 catch-all 吞异常——K-79 教训的反向纪律） */
        }
        if (status == null) {
            throw new ApiException(404, "TASK_NOT_FOUND", "任务 " + taskId + " 不存在");
        }
        if (!"DONE".equals(status)) {
            throw new ApiException(409, "TASK_BUSY", "任务未完成（" + status + "），只有 DONE 任务可以按模板重新生成");
        }
    }

    /** 同事务锁 result 行并取 transcript（旧任务可能没有 result 行 → null）。 */
    private String lockedTranscript(long taskId) {
        return jdbc.query("SELECT transcript FROM task_result WHERE task_id = ? FOR UPDATE",
                rs -> rs.next() ? rs.getString(1) : null, taskId);
    }

    private static ApiException lockConflict() {
        return new ApiException(409, "TASK_BUSY", "该任务正被其他操作锁定（可能在重新生成中），请稍后再试");
    }

    /** 沿 most specific cause 取 SQLException.getSQLState() 判锁冲突（见 LOCK_CONFLICT_SQLSTATES 注释）。 */
    private static boolean isLockConflict(DataAccessException e) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(e);
        if (cause instanceof SQLException sql) {
            String state = sql.getSQLState();
            return state != null && LOCK_CONFLICT_SQLSTATES.contains(state);
        }
        return false;
    }
}