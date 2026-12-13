package com.meetingnotes.web;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.ShareTokens;
import com.meetingnotes.task.ShareService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** T4.28：匿名视图 404 口径（无效/撤销/过期统一 SHARE_NOT_FOUND）+ 12 键固定 + filter 豁免面收窄。 */
@ExtendWith(MockitoExtension.class)
class ShareControllerTest {

    @Mock
    private ShareService shareService;
    @Mock
    private JdbcTemplate jdbc;

    private ShareController newController() {
        return new ShareController(shareService, jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
    }

    private void stubViewRow(long taskId, String token) {
        stubViewRow(taskId, token, "meeting");
    }

    private void stubViewRow(long taskId, String token, String template) {
        // view() 按token 的 SHA256 查询——stub 参数必须是 hash 而非明文（K-46 口径）
        when(jdbc.query(contains("FROM share_link s"), ArgumentMatchers.<RowMapper<ShareController.SharedRow>>any(),
                eq(com.meetingnotes.common.ShareTokens.sha256Hex(token))))
                .thenReturn(List.of(new ShareController.SharedRow(taskId,
                        "s3://meetingnotes/tasks/" + taskId + "/lead.mp3", 90L,
                        java.time.OffsetDateTime.now(), "会议讨论了材料整理", "[\"材料整理\"]", "[]", null,
                        "由张三负责整理材料，下周三截止。", null, "CLOUD", template, null)));
    }

    @Test
    void viewForgedTokenReturns404ShareNotFound() {
        when(shareService.existsActiveByHash(any())).thenReturn(false);

        ApiException e = assertThrows(ApiException.class, () -> newController().view("forged-token"));
        assertEquals(404, e.getStatus());
        assertEquals("SHARE_NOT_FOUND", e.getCode());
    }

    @Test
    void viewRevokedOrExpiredReturnsSame404NoReasonLeak() {
        // 撤销/过期 → existsActiveByHash false → 与伪造同一 404 文案（防探测）
        when(shareService.existsActiveByHash(any())).thenReturn(false);
        ApiException e = assertThrows(ApiException.class, () -> newController().view("revoked-token"));
        assertEquals("SHARE_NOT_FOUND", e.getCode());
        assertTrue(e.getMessage().contains("无效或已过期"));
    }

    @Test
    void viewReturnsExactlyTwelveKeys() throws Exception {
        when(shareService.existsActiveByHash(com.meetingnotes.common.ShareTokens.sha256Hex("deadbeefhash"))).thenReturn(true);
        stubViewRow(7L, "deadbeefhash");

        ShareController.SharedTaskView view = newController().view("deadbeefhash");

        // 12 键 + T4.43 只增末尾 display_name（13 键；record 组件名即 JSON 键，snake_case）
        List<String> keys = List.of(java.util.Arrays.stream(ShareController.SharedTaskView.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).toArray(String[]::new));
        assertEquals(List.of("task_id", "original_name", "duration_sec", "created_at", "summary",
                "keywords", "keypoints", "todos", "transcript", "transcript_punctuated", "ai_tier", "template",
                "display_name"), keys);
        assertEquals(7L, view.task_id());
        assertEquals("lead.mp3", view.original_name());
        assertEquals("CLOUD", view.ai_tier());
        assertEquals("meeting", view.template());
    }

    @Test
    void viewPassesContentTemplateThrough() {
        when(shareService.existsActiveByHash(com.meetingnotes.common.ShareTokens.sha256Hex("contenthash"))).thenReturn(true);
        stubViewRow(8L, "contenthash", "content");

        ShareController.SharedTaskView view = newController().view("contenthash");

        assertEquals("content", view.template(), "P6：share 原样返回 content（前端映射「内容总结」）");
    }

    /* ===== ApiTokenFilter 豁免面（K-46：只放行 /api/v1/share/ 一条前缀） ===== */

    @Test
    void filterExemptsOnlySharePrefix() {
        com.meetingnotes.web.ApiTokenFilter filter =
                new com.meetingnotes.web.ApiTokenFilter("t", jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        HttpServletRequest shareReq = mock(HttpServletRequest.class);
        when(shareReq.getRequestURI()).thenReturn("/api/v1/share/abc-token");
        assertTrue(filter.shouldNotFilter(shareReq), "匿名只读分享前缀豁免");

        HttpServletRequest tasksReq = mock(HttpServletRequest.class);
        when(tasksReq.getRequestURI()).thenReturn("/api/v1/tasks");
        assertFalse(filter.shouldNotFilter(tasksReq), "列表仍需认证");

        HttpServletRequest shareTaskReq = mock(HttpServletRequest.class);
        when(shareTaskReq.getRequestURI()).thenReturn("/api/v1/tasks/7/share");
        assertFalse(filter.shouldNotFilter(shareTaskReq), "创建/撤销分享仍需认证");

        HttpServletRequest otherReq = mock(HttpServletRequest.class);
        when(otherReq.getRequestURI()).thenReturn("/share.html");
        assertTrue(filter.shouldNotFilter(otherReq), "静态页本就豁免");
    }

    /* ===== T4.113：生命周期端到端（真 H2 + standalone MockMvc + ApiTokenFilter + 真 ShareService） ===== */
    @Nested
    class LifecycleH2 {

        private static final String URL = "jdbc:h2:mem:sharetl;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        private static final String API_TOKEN = "api-token-t4113";
        private final JdbcTemplate h2 = new JdbcTemplate(new DriverManagerDataSource(URL));
        private final ShareService realSvc = new ShareService(h2, 7);
        private MockMvc mvc;
        private String plainToken;

        @BeforeEach
        void schema() {
            /* 生产 ObjectMapper 对齐（D-041 SNAKE_CASE + Boot 默认注册 jsr310 并关 WRITE_DATES_AS_TIMESTAMPS）；
             * standalone 的默认 converter 是裸 mapper——日期会写成 epoch 数字，必须显式 setMessageConverters */
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper()
                    .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                    .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE)
                    .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
            h2.execute("DROP TABLE IF EXISTS share_link");
            h2.execute("DROP TABLE IF EXISTS task");
            h2.execute("DROP TABLE IF EXISTS task_result");
            h2.execute("CREATE TABLE task (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, user_id BIGINT, "
                    + "status VARCHAR(16), source_uri VARCHAR(512), duration_sec BIGINT, "
                    + "created_at TIMESTAMP WITH TIME ZONE, display_name VARCHAR(120), deleted_at TIMESTAMP WITH TIME ZONE)");
            h2.execute("CREATE TABLE task_result (task_id BIGINT PRIMARY KEY, summary VARCHAR(2048), "
                    + "keywords VARCHAR(256), todos VARCHAR(256), keypoints VARCHAR(256), "
                    + "transcript VARCHAR(2048), transcript_punctuated VARCHAR(2048), "
                    + "ai_tier VARCHAR(16), template VARCHAR(16))");
            h2.execute("CREATE TABLE share_link (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                    + "task_id BIGINT NOT NULL, user_id BIGINT NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE, "
                    + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked_at TIMESTAMP WITH TIME ZONE, "
                    + "created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT now(), "
                    + "view_count INTEGER NOT NULL DEFAULT 0, last_viewed_at TIMESTAMP WITH TIME ZONE)");
            h2.update("INSERT INTO task (user_id, status, source_uri, duration_sec, created_at) "
                    + "VALUES (1, 'DONE', ?, 90, now())", "s3://meetingnotes/tasks/1/lead.mp3");
            plainToken = ShareTokens.generate();
            h2.update("INSERT INTO share_link (task_id, user_id, token_hash, expires_at) VALUES (1, 1, ?, "
                    + "TIMESTAMP WITH TIME ZONE '2099-01-01 00:00:00+00:00')", ShareTokens.sha256Hex(plainToken));
            com.meetingnotes.common.UserContext.set(1L);
            mvc = MockMvcBuilders.standaloneSetup(new ShareController(realSvc, h2, mapper))
                    .setControllerAdvice(new ApiExceptionHandler())
                    .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                    .addFilters(new ApiTokenFilter(API_TOKEN, Mockito.mock(JdbcTemplate.class), mapper))
                    .build();
        }

        @AfterEach
        void tearDown() {
            com.meetingnotes.common.UserContext.clear();
        }

        private long shareId() {
            return h2.queryForObject("SELECT MAX(id) FROM share_link", Long.class);
        }

        private int viewCount() {
            return h2.queryForObject("SELECT view_count FROM share_link WHERE token_hash = ?",
                    Integer.class, ShareTokens.sha256Hex(plainToken));
        }

        /** 匿名读取成功后 view_count +1、last_viewed_at 写入（真 H2 断言，卡面 C6）。 */
        @Test
        void anonymousReadIncrementsViewCount() throws Exception {
            assertEquals(0, viewCount(), "初始为 0（老口径兼容：V17 默认值）");
            mvc.perform(get("/api/v1/share/" + plainToken)).andExpect(status().isOk());
            mvc.perform(get("/api/v1/share/" + plainToken)).andExpect(status().isOk());
            assertEquals(2, viewCount(), "两次成功打开 → +2（只统计成功打开）");
            Integer seen = h2.queryForObject("SELECT COUNT(*) FROM share_link WHERE token_hash = ? "
                    + "AND last_viewed_at IS NOT NULL", Integer.class, ShareTokens.sha256Hex(plainToken));
            assertEquals(1, seen, "最近访问时间被写入");
        }

        /** 单条撤销后匿名读取 → 404 SHARE_NOT_FOUND（防探测口径不变）。 */
        @Test
        void revokedShareIsAnonymous404() throws Exception {
            long id = shareId();
            assertTrue(realSvc.revokeOne(1L, id), "单条撤销成功");
            mvc.perform(get("/api/v1/share/" + plainToken))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SHARE_NOT_FOUND"));
            assertEquals(0, viewCount(), "撤销后打开不计数");
        }

        /** 新列表端点：无令牌 401（不豁免，卡面 C3）；带令牌 200 + snake_case 七键且无 token_hash 泄露。 */
        @Test
        void listEndpointAuthAndContract() throws Exception {
            mvc.perform(get("/api/v1/tasks/1/shares"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
            mvc.perform(get("/api/v1/tasks/1/shares").header("Authorization", "Bearer " + API_TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].share_id").value(shareId()))
                    .andExpect(jsonPath("$.items[0].status").value("active"))
                    .andExpect(jsonPath("$.items[0].view_count").value(0))
                    .andExpect(jsonPath("$.items[0].expires_at").value("2099-01-01T00:00:00Z"))
                    .andExpect(jsonPath("$.items[0].token_hash").doesNotExist())
                    .andExpect(jsonPath("$.items[0].token").doesNotExist());
        }

        /** 单条撤销端点：真删走 DELETE /tasks/{id}/shares/{shareId}；不存在 → 404（advice 映射）。 */
        @Test
        void revokeOneEndpointRevolvesAndMissingIs404() throws Exception {
            long id = shareId();
            mvc.perform(delete("/api/v1/tasks/1/shares/" + id).header("Authorization", "Bearer " + API_TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.revoked").value(true));
            mvc.perform(delete("/api/v1/tasks/1/shares/" + id).header("Authorization", "Bearer " + API_TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.revoked").value(false)); /* 幂等 */
            mvc.perform(delete("/api/v1/tasks/1/shares/99999").header("Authorization", "Bearer " + API_TOKEN))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("SHARE_NOT_FOUND"));
        }

        /** 生成端点：days 越界 → 400 INVALID_PARAM；合法 days 走通（老四键响应不变）。 */
        @Test
        void createHonorsDaysAndRejectsOutOfRange() throws Exception {
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder bad =
                    org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/api/v1/tasks/1/share?days=366").header("Authorization", "Bearer " + API_TOKEN);
            mvc.perform(bad).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_PARAM"));
            var ok = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/api/v1/tasks/1/share?days=1").header("Authorization", "Bearer " + API_TOKEN);
            mvc.perform(ok).andExpect(status().isOk())
                    .andExpect(jsonPath("$.task_id").value(1))
                    .andExpect(jsonPath("$.token").exists())
                    .andExpect(jsonPath("$.url").exists())
                    .andExpect(jsonPath("$.expires_at").exists());
        }
    }
}
