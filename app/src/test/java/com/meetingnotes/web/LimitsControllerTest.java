package com.meetingnotes.web;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * T4.115/C6：公开限额端点——五键逐字（D-041 snake_case，值全读配置不写死）+ 无 token 也放行
 * （豁免落在 ApiTokenFilter.shouldNotFilter，与 /version 同级）。
 */
@ExtendWith(MockitoExtension.class)
class LimitsControllerTest {

    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private HttpServletRequest request;

    /** 五键逐字：键名与值全部来自构造参数（配置），不写死。 */
    @Test
    void returnsAllFiveLimitsVerbatimFromConfig() {
        Map<String, Object> body = new LimitsController(14400, 419430400L, 20, 1800, 60).limits();

        assertEquals(5, body.size());
        assertEquals(14400L, body.get("max_duration_sec"));
        assertEquals(419430400L, body.get("max_size_bytes"));
        assertEquals(20, body.get("batch_max_files"));
        assertEquals(1800, body.get("slice_sec"));
        assertEquals(60, body.get("slice_snap_sec"));
    }

    /** 无 token 也 200 的前提：GET /api/v1/limits 在 filter 的豁免面里（卡面判据为准，豁免落地在 filter）。 */
    @Test
    void getLimitsIsExemptFromTokenFilterLikeVersion() {
        ApiTokenFilter filter = new ApiTokenFilter("test-token", jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        when(request.getRequestURI()).thenReturn("/api/v1/limits");
        when(request.getMethod()).thenReturn("GET");

        assertTrue(filter.shouldNotFilter(request), "GET /api/v1/limits 必须免 token（无 token 也 200 的前提）");

        // 对照：同 URI 但 POST / 其它路径仍要认证（豁免面没有扩大）
        when(request.getMethod()).thenReturn("POST");
        assertTrue(!filter.shouldNotFilter(request), "POST /api/v1/limits 不豁免");
        when(request.getRequestURI()).thenReturn("/api/v1/tasks");
        when(request.getMethod()).thenReturn("GET");
        assertTrue(!filter.shouldNotFilter(request), "GET /api/v1/tasks 仍要认证");
    }
}
