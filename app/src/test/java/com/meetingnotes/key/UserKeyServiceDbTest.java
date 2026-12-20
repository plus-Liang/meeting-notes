package com.meetingnotes.key;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P4-C2：user_model_key 的**真实 SQL** 语义（mock jdbc 会假绿）——H2（MODE=PostgreSQL）执行 V22 里
 * user_model_key 的 CREATE TABLE 本体，钉住：①UPSERT 覆盖后仅一行且重加密；②只存密文/掩码，
 * cipher 为 v1:... 且不含明文；③删除幂等；④verify 状态流转（active/invalid + 400）；⑤主密钥缺失
 * 写入全 503；⑥日志与异常不回显 Key/密文。真 PG 类型/唯一约束由隔离栈在库副本上验证。
 */
class UserKeyServiceDbTest {

    private static final String URL = "jdbc:h2:mem:userkey;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final String MASTER = Base64.getEncoder().encodeToString(KeyCipherTest.masterKey());
    private static final String API_KEY = "sk-dbtest-abcdef1234";

    private JdbcTemplate jdbc;
    private UserKeyService service;

    @BeforeEach
    void applyV22Table() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(URL));
        jdbc.execute("DROP ALL OBJECTS");
        boolean created = false;
        for (String statement : readUserKeyTableStatements()) {
            jdbc.execute(statement);
            created = true;
        }
        assertTrue(created, "必须执行 V22 的 user_model_key CREATE TABLE（SQL 是唯一事实源）");
        service = new UserKeyService(jdbc, new ByokMasterKey(MASTER));
    }

    /** 从 classpath 读 V22 迁移本体，只取 user_model_key 的 CREATE TABLE（不复制 DDL）。 */
    private List<String> readUserKeyTableStatements() throws Exception {
        InputStream stream = UserKeyServiceDbTest.class.getResourceAsStream(
                "/db/migration/V22__user_model_key_and_task_scene.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V22 迁移文件");
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            for (String line; (line = reader.readLine()) != null; ) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                    continue;
                }
                sb.append(line.replace("TIMESTAMPTZ", "TIMESTAMP WITH TIME ZONE")).append('\n');
                if (trimmed.endsWith(";")) {
                    String statement = sb.toString().trim();
                    if (statement.toLowerCase().startsWith("create table user_model_key")) {
                        out.add(statement);
                    }
                    sb.setLength(0);
                }
            }
        }
        return out;
    }

    private Map<String, Object> row(long userId, String provider) {
        return jdbc.queryForMap("SELECT key_cipher, key_mask, status, verified_at FROM user_model_key"
                + " WHERE user_id = ? AND provider = ?", userId, provider);
    }

    private int count(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_model_key WHERE user_id = ?",
                Integer.class, userId);
    }

    @Test
    void upsertStoresOnlyCipherAndMask() {
        UserKeyService.KeyRow saved = service.upsert(7L, "deepseek", API_KEY);

        assertEquals("deepseek", saved.provider());
        assertEquals("sk-****1234", saved.keyMask());
        assertEquals("unverified", saved.status());
        assertNotNull(saved.createdAt());
        assertTrue(saved.verifiedAt() == null, "刚保存未校验 verified_at 必须为 null");

        Map<String, Object> row = row(7L, "deepseek");
        String cipher = (String) row.get("key_cipher");
        assertTrue(cipher.startsWith(KeyCipher.VERSION_PREFIX), cipher);
        assertFalse(cipher.contains(API_KEY), "key_cipher 不得包含明文");
        assertEquals("sk-****1234", row.get("key_mask"));
        assertEquals("unverified", row.get("status"));
        assertTrue(row.get("verified_at") == null);
        assertEquals(1, count(7L));
    }

    @Test
    void upsertSameProviderOverwritesSingleRowAndReEncrypts() {
        service.upsert(7L, "deepseek", API_KEY);
        String firstCipher = (String) row(7L, "deepseek").get("key_cipher");

        service.upsert(7L, "deepseek", "sk-second-key-5678");

        assertEquals(1, count(7L), "同用户同 provider 只能一行");
        String secondCipher = (String) row(7L, "deepseek").get("key_cipher");
        assertFalse(firstCipher.equals(secondCipher), "覆盖必须重新加密（随机 IV）");
        assertEquals("sk-****5678", row(7L, "deepseek").get("key_mask"));
        assertEquals("unverified", row(7L, "deepseek").get("status"));
    }

    @Test
    void overwriteResetsActiveStatusToUnverified() {
        service.upsert(7L, "deepseek", API_KEY);
        service.verify(7L, "deepseek");
        assertEquals("active", row(7L, "deepseek").get("status"));

        service.upsert(7L, "deepseek", "sk-replaced-9999");

        assertEquals("unverified", row(7L, "deepseek").get("status"), "新 Key 不能继承旧 Key 的 active");
        assertTrue(row(7L, "deepseek").get("verified_at") == null);
    }

    @Test
    void listNeverExposesCipherAndIsScopedByUser() {
        service.upsert(7L, "deepseek", API_KEY);

        List<UserKeyService.KeyRow> mine = service.list(7L);
        assertEquals(1, mine.size());
        assertEquals("deepseek", mine.get(0).provider());
        assertEquals(5, UserKeyService.KeyRow.class.getRecordComponents().length);
        assertEquals(List.of("provider", "keyMask", "status", "verifiedAt", "createdAt"),
                List.of(UserKeyService.KeyRow.class.getRecordComponents()).stream()
                        .map(java.lang.reflect.RecordComponent::getName).toList(),
                "KeyRow 结构上不得有 cipher/明文组件");
    }

    @Test
    void deleteIsIdempotent() {
        service.upsert(7L, "deepseek", API_KEY);

        assertTrue(service.delete(7L, "deepseek"));
        assertEquals(0, count(7L));
        assertTrue(service.delete(7L, "deepseek"), "不存在也返回 true（幂等）");
    }

    @Test
    void verifyValidKeyMarksActiveWithTimestamp() {
        service.upsert(7L, "deepseek", API_KEY);

        UserKeyService.KeyRow verified = service.verify(7L, "deepseek");

        assertEquals("active", verified.status());
        assertNotNull(verified.verifiedAt());
        assertEquals("active", row(7L, "deepseek").get("status"));
        assertNotNull(row(7L, "deepseek").get("verified_at"));
    }

    @Test
    void verifyInvalidFormatMarksInvalidAndReturns400WithoutEchoingKey() {
        String badKey = "notsk-but-long-enough";
        service.upsert(7L, "deepseek", badKey);

        ApiException e = assertThrows(ApiException.class, () -> service.verify(7L, "deepseek"));

        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertFalse(e.getMessage().contains(badKey), "异常 message 不得回显 Key");
        assertEquals("invalid", row(7L, "deepseek").get("status"));
        assertTrue(row(7L, "deepseek").get("verified_at") == null);
    }

    @Test
    void asrProviderIsRejectedAfterSunset() {
        ApiException e = assertThrows(ApiException.class,
                () -> service.upsert(7L, "asr", "asr-key-xyz-1234"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void unknownProviderIs400() {
        ApiException e = assertThrows(ApiException.class, () -> service.upsert(7L, "openai", API_KEY));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
    }

    @Test
    void verifyWithoutSavedKeyIs404() {
        ApiException e = assertThrows(ApiException.class, () -> service.verify(7L, "deepseek"));
        assertEquals(404, e.getStatus());
        assertEquals("NOT_FOUND", e.getCode());
    }

    @Test
    void verifyWithRotatedMasterKeyMarksInvalidWithoutLeakingCipher() {
        service.upsert(7L, "deepseek", API_KEY);
        byte[] rotated = KeyCipherTest.masterKey();
        rotated[5] ^= 0x7f;
        UserKeyService rotatedService = new UserKeyService(jdbc,
                new ByokMasterKey(Base64.getEncoder().encodeToString(rotated)));

        ApiException e = assertThrows(ApiException.class, () -> rotatedService.verify(7L, "deepseek"));

        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertFalse(e.getMessage().contains(API_KEY), "换主密钥后解密失败不得回显明文");
        assertEquals("invalid", row(7L, "deepseek").get("status"), "解不开的密文按 invalid 处理");
    }

    @Test
    void disabledMasterKeyRejectsAllWritesWith503() {
        UserKeyService disabled = new UserKeyService(jdbc, new ByokMasterKey(""));

        assertFalse(disabled.enabled());
        assertDisabled(() -> disabled.upsert(7L, "deepseek", API_KEY));
        assertDisabled(() -> disabled.delete(7L, "deepseek"));
        assertDisabled(() -> disabled.verify(7L, "deepseek"));
    }

    @Test
    void logsAndExceptionsNeverContainKeyOrCipher() {
        Logger logger = (Logger) LoggerFactory.getLogger(UserKeyService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.upsert(7L, "deepseek", API_KEY);
            String cipher = (String) row(7L, "deepseek").get("key_cipher");
            service.verify(7L, "deepseek");
            service.delete(7L, "deepseek");

            List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertEquals(3, messages.size(), "保存/校验/删除各一条（不含 Key）：" + messages);
            for (String message : messages) {
                assertFalse(message.contains(API_KEY), "日志不得出现明文：" + message);
                assertFalse(message.contains(cipher), "日志不得出现密文：" + message);
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static void assertDisabled(org.junit.jupiter.api.function.Executable action) {
        ApiException e = assertThrows(ApiException.class, action);
        assertEquals(503, e.getStatus());
        assertEquals("BYOK_DISABLED", e.getCode());
    }

    /* ---------------- D-419：真实探测结果决定是否 active ---------------- */

    private UserKeyService withProbe(DeepSeekKeyProbe.Status status) {
        DeepSeekKeyProbe stub = new DeepSeekKeyProbe("", java.time.Duration.ofMillis(100),
                java.net.http.HttpClient.newHttpClient()) {
            @Override
            public Result probe(String apiKey) {
                int http = status == Status.OK ? 200 : status == Status.INVALID ? 401 : 500;
                return new Result(status, http);
            }
        };
        return new UserKeyService(jdbc, new ByokMasterKey(MASTER), stub);
    }

    @Test
    void verifyMarksActiveOnlyWhenProbeOk() {
        service.upsert(7L, "deepseek", API_KEY);

        UserKeyService.KeyRow verified = withProbe(DeepSeekKeyProbe.Status.OK).verify(7L, "deepseek");

        assertEquals("active", verified.status());
        assertEquals("active", row(7L, "deepseek").get("status"));
    }

    @Test
    void verifyMarksInvalidWhenProbeRejectsKey() {
        service.upsert(7L, "deepseek", API_KEY);

        ApiException e = assertThrows(ApiException.class,
                () -> withProbe(DeepSeekKeyProbe.Status.INVALID).verify(7L, "deepseek"));

        assertEquals(400, e.getStatus());
        assertEquals("invalid", row(7L, "deepseek").get("status"));
        assertFalse(e.getMessage().contains(API_KEY), "异常消息不得回显 Key");
    }

    @Test
    void verifyRejectsWhenProbeCannotReachModelService() {
        service.upsert(7L, "deepseek", API_KEY);

        ApiException e = assertThrows(ApiException.class,
                () -> withProbe(DeepSeekKeyProbe.Status.UNREACHABLE).verify(7L, "deepseek"));

        assertEquals(503, e.getStatus());
        assertEquals("unverified", row(7L, "deepseek").get("status"));
    }
}
