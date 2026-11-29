package com.meetingnotes.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.task.QueuePositionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T4.112/C6-⑦（standalone MockMvc，不拉全上下文）：五个键逐字、null 必须保留（不配 NON_NULL）、
 * 无令牌 401、Redis 降级（queue_depth=-1）也照常 200（K-250：状态在 body 里）。
 * standalone 的 Jackson 转换器要显式配 SNAKE_CASE（application.yml:23 的全局策略在 standalone
 * MockMvc 里不生效——不配的话键名会变 camelCase，合同测试就测了个寂寞）。
 */
class QueueControllerTest {

    private static final String TOKEN = "test-token-123";

    private MockMvc mvc;
    private QueuePositionService service;

    @BeforeEach
    void setUp() {
        service = Mockito.mock(QueuePositionService.class);
        ObjectMapper snakeMapper = new ObjectMapper()
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mvc = MockMvcBuilders.standaloneSetup(new QueueController(service))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(snakeMapper))
                .addFilters(new ApiTokenFilter(TOKEN, Mockito.mock(JdbcTemplate.class), snakeMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 五键逐字 + null 保留：ahead/est_wait_seconds 为 null 时键必须在（值是 JSON null）。 */
    @Test
    void fiveKeysVerbatimWithNullsPreserved() throws Exception {
        when(service.snapshot(1L)).thenReturn(new QueuePositionService.Snapshot(3, 90,
                List.of(new QueuePositionService.Item(12, "PENDING", 0L, 0L),
                        new QueuePositionService.Item(13, "PENDING", null, null))));

        mvc.perform(get("/api/v1/tasks/queue").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queue_depth").value(3))
                .andExpect(jsonPath("$.avg_seconds").value(90))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].task_id").value(12))
                .andExpect(jsonPath("$.items[0].status").value("PENDING"))
                .andExpect(jsonPath("$.items[0].ahead").value(0))
                .andExpect(jsonPath("$.items[0].est_wait_seconds").value(0))
                .andExpect(jsonPath("$.items[1].task_id").value(13))
                .andExpect(jsonPath("$.items[1].status").value("PENDING"))
                .andExpect(jsonPath("$.items[1].ahead").value(nullValue()))
                .andExpect(jsonPath("$.items[1].est_wait_seconds").value(nullValue()));

        /* 映射层直调双保险：controller 的 response 记录与 service 快照逐字段一致（null 原样搬运）。
         * 直调不经 MockMvc 过滤器链 → 手动设 UserContext（@AfterEach 清理）。 */
        UserContext.set(1L);
        QueueController.QueueSnapshotResponse direct = new QueueController(service).queue();
        org.junit.jupiter.api.Assertions.assertEquals(3, direct.queueDepth());
        org.junit.jupiter.api.Assertions.assertEquals(90, direct.avgSeconds());
        org.junit.jupiter.api.Assertions.assertEquals(2, direct.items().size());
        org.junit.jupiter.api.Assertions.assertNull(direct.items().get(1).ahead());
        org.junit.jupiter.api.Assertions.assertNull(direct.items().get(1).estWaitSeconds());
    }

    /** 无令牌 → 401 统一口径（走既有 ApiTokenFilter，无豁免）。 */
    @Test
    void missingTokenIsUnauthorized() throws Exception {
        mvc.perform(get("/api/v1/tasks/queue"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    /** Redis 降级（queue_depth=-1、ahead=null）也必须 200——K-250：状态在 body 里，不 500。 */
    @Test
    void redisDownStillReturns200WithMinusOne() throws Exception {
        when(service.snapshot(1L)).thenReturn(new QueuePositionService.Snapshot(-1, 90,
                List.of(new QueuePositionService.Item(7, "RUNNING", null, null))));

        mvc.perform(get("/api/v1/tasks/queue").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.queue_depth").value(-1))
                .andExpect(jsonPath("$.items[0].ahead").value(nullValue()));
    }
}
