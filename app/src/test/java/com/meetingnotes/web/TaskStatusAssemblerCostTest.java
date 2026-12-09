package com.meetingnotes.web;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-C2 详情费用汇总口径（纯函数）：有 usage 且 DONE → 求和 + settled；未完成/无 usage → null + pending。
 */
class TaskStatusAssemblerCostTest {

    @Test
    void runningTaskIsPendingEvenWithUsageRows() {
        TaskStatusAssembler.Cost cost = TaskStatusAssembler.costOf(
                new BigDecimal("0.12"), 2, true, "RUNNING");

        assertNull(cost.cny(), "任务没跑完 → cost_cny=null");
        assertEquals("pending", cost.state());
        assertNull(cost.estimated());
    }

    @Test
    void doneTaskWithoutUsageIsPending() {
        TaskStatusAssembler.Cost cost = TaskStatusAssembler.costOf(BigDecimal.ZERO, 0, false, "DONE");

        assertNull(cost.cny(), "无 usage → cost_cny=null（与纯离线/纯文本零计量同语义）");
        assertEquals("pending", cost.state());
    }

    @Test
    void doneTaskWithUsageSumsAndFlagsEstimated() {
        TaskStatusAssembler.Cost cost = TaskStatusAssembler.costOf(
                new BigDecimal("0.00123456"), 3, true, "DONE");

        assertEquals(new BigDecimal("0.00123456"), cost.cny(), "金额 = usage_record.amount_cny 求和（8 位）");
        assertEquals("settled", cost.state());
        assertTrue(cost.estimated(), "任一行 estimated → true");
    }

    @Test
    void doneTaskWithExactUsageIsNotEstimated() {
        TaskStatusAssembler.Cost cost = TaskStatusAssembler.costOf(
                new BigDecimal("0.5"), 1, false, "DONE");

        assertFalse(cost.estimated());
        assertEquals(0, new BigDecimal("0.5").compareTo(cost.cny()));
    }
}