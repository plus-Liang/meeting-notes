package com.meetingnotes.key;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-C3b：执行期 BYOK 路由的**真实 SQL** 语义（mock jdbc 会假绿）——H2（MODE=PostgreSQL）建
 * task + user_model_key 两表，钉住：
 * ①只有 {@code provider='deepseek'} 且 {@code status='active'} 才路由（unverified / ASR Key / 已删除 → 平台路径）；
 * ②命中时把**解密后的明文**交给模型工厂（仅此一次，不缓存）；
 * ③主密钥轮换/密文篡改 → 该行置 invalid + verified_at=NULL，抛固定文案异常、无 cause、不回显密文；
 * ④作用域 close 后不可再取模型（一次性，不把 Key 带出调用）；
 * ⑤功能禁用/未配置 base-url/task 行缺失 → 平台路径；⑥日志不出现明文 Key 与 cipher。
 */
class UserKeyModelProviderTest {

    private static final String URL = "jdbc:h2:mem:byokruntime;MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    private static final String MASTER = Base64.getEncoder().encodeToString(KeyCipherTest.masterKey());
    private static final String API_KEY = "sk-p4c3b-user-key-1234";
    private static final long USER_ID = 7L;
    private static final long TASK_ID = 42L;

    private JdbcTemplate jdbc;
    private javax.sql.DataSource ds;
    private ChatModel chatModel;
    private ByokChatModelFactory factory;
    private UserKeyModelProvider provider;

    @BeforeEach
    void setUp() throws Exception {
        ds = new DriverManagerDataSource(URL);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("DROP ALL OBJECTS");
        jdbc.execute("CREATE TABLE task (id BIGINT PRIMARY KEY, user_id BIGINT)");
        jdbc.execute("INSERT INTO task (id, user_id) VALUES (" + TASK_ID + ", " + USER_ID + ")");
        for (String statement : readUserKeyTableStatements()) {
            jdbc.execute(statement);
        }
        chatModel = mock(ChatModel.class);
        factory = mock(ByokChatModelFactory.class);
        when(factory.configured()).thenReturn(true);
        when(factory.create(anyString())).thenReturn(chatModel);
        provider = new UserKeyModelProvider(jdbc, new ByokMasterKey(MASTER), factory, null);
    }

    /** 从 classpath 读 V22 迁移本体，只取 user_model_key 的 CREATE TABLE（不复制 DDL，K-55 同款）。 */
    private List<String> readUserKeyTableStatements() throws Exception {
        var stream = UserKeyModelProviderTest.class.getResourceAsStream(
                "/db/migration/V22__user_model_key_and_task_scene.sql");
        if (stream == null) {
            throw new IllegalStateException("classpath 找不到 V22 迁移文件");
        }
        List<String> out = new java.util.ArrayList<>();
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                stream, java.nio.charset.StandardCharsets.UTF_8))) {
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

    /** 走 C2 的真实写入路径存 Key 并置 active（不手写 cipher）。 */
    private void saveActiveKey(String apiKey) {
        UserKeyService keys = new UserKeyService(jdbc, new ByokMasterKey(MASTER));
        keys.upsert(USER_ID, "deepseek", apiKey);
        keys.verify(USER_ID, "deepseek");
    }

    private Map<String, Object> keyRow() {
        return jdbc.queryForMap("SELECT status, verified_at, key_cipher FROM user_model_key"
                + " WHERE user_id = ? AND provider = 'deepseek'", USER_ID);
    }

    @Test
    void activeKeyLendsDecryptedModelOnlyInsideScope() {
        saveActiveKey(API_KEY);

        UserKeyModelProvider.Scope scope = provider.openForTask(TASK_ID);

        assertNotNull(scope, "有 active Key → 必须走用户 Key");
        assertEquals(chatModel, scope.model());
        verify(factory).create(API_KEY); // 明文只交给工厂一次
        scope.close();
        assertThrows(IllegalStateException.class, scope::model, "close 后不得再取模型（Key 不带出调用作用域）");
    }

    @Test
    void noKeyOrUnverifiedKeyFallsBackToPlatform() {
        assertNull(provider.openForTask(TASK_ID), "没有 Key → 平台路径");

        UserKeyService keys = new UserKeyService(jdbc, new ByokMasterKey(MASTER));
        keys.upsert(USER_ID, "deepseek", API_KEY); // 只保存未校验 → unverified
        assertNull(provider.openForTask(TASK_ID), "unverified 不得当 active 用");

        verify(factory, never()).create(anyString());
    }

    @Test
    void asrProviderKeyNeverParticipatesInLlmRouting() {
        UserKeyService keys = new UserKeyService(jdbc, new ByokMasterKey(MASTER));
        keys.upsert(USER_ID, "asr", "asr-key-xyz-1234");
        keys.verify(USER_ID, "asr"); // ASR Key 存 active

        assertNull(provider.openForTask(TASK_ID), "ASR Key 只保留存储，本卡不参与执行");
        verify(factory, never()).create(anyString());
    }

    @Test
    void deletedKeyFallsBackToPlatformOnNextTask() {
        saveActiveKey(API_KEY);
        assertNotNull(provider.openForTask(TASK_ID));

        new UserKeyService(jdbc, new ByokMasterKey(MASTER)).delete(USER_ID, "deepseek");

        assertNull(provider.openForTask(TASK_ID), "删除 Key 后下一次回到平台路径");
    }

    @Test
    void rotatedMasterKeyMarksRowInvalidAndThrowsFixedMessageWithoutCause() {
        saveActiveKey(API_KEY);
        String cipher = (String) keyRow().get("key_cipher");
        byte[] rotated = KeyCipherTest.masterKey();
        rotated[3] ^= 0x5a;
        UserKeyModelProvider rotatedProvider = new UserKeyModelProvider(jdbc,
                new ByokMasterKey(Base64.getEncoder().encodeToString(rotated)), factory, null);

        ByokUnavailableException e = assertThrows(ByokUnavailableException.class,
                () -> rotatedProvider.openForTask(TASK_ID));

        assertEquals(ByokUnavailableException.MESSAGE, e.getMessage(), "固定文案");
        assertEquals(503, e.getStatus(), "同步入口（改模板/改判）由 ApiExceptionHandler 出 503，不是 500");
        assertEquals(ByokUnavailableException.CODE, e.getCode());
        assertNull(e.getCause(), "不得带 cause 出站（不冒泡 500）");
        assertFalse(e.getMessage().contains(API_KEY), "异常不得回显明文");
        assertFalse(e.getMessage().contains(cipher), "异常不得回显密文");
        assertEquals("invalid", keyRow().get("status"), "解不开的 Key 必须置 invalid");
        assertNull(keyRow().get("verified_at"), "并对 verified_at 清空");
        verify(factory, never()).create(anyString());
    }

    @Test
    void disabledMasterKeyIsPlatformPath() {
        UserKeyModelProvider disabled = new UserKeyModelProvider(jdbc, new ByokMasterKey(""), factory, null);

        assertNull(disabled.openForTask(TASK_ID));
        verify(factory, never()).create(anyString());
    }

    /** 同步重跑入口整体在事务里：invalid 标记必须走独立事务提交，不能被外层回滚吃掉。 */
    @Test
    void invalidMarkingSurvivesOuterTransactionRollback() {
        saveActiveKey(API_KEY);
        byte[] rotated = KeyCipherTest.masterKey();
        rotated[5] ^= 0x33;
        org.springframework.transaction.support.TransactionTemplate outer =
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        UserKeyModelProvider rotatedProvider = new UserKeyModelProvider(jdbc,
                new ByokMasterKey(Base64.getEncoder().encodeToString(rotated)), factory,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));

        assertThrows(ByokUnavailableException.class, () -> outer.executeWithoutResult(status -> {
            rotatedProvider.openForTask(TASK_ID);
            throw new IllegalStateException("事务内其它步骤失败（模拟重跑中止）");
        }));

        assertEquals("invalid", keyRow().get("status"), "外层事务回滚后 invalid 仍必须落库");
        assertNull(keyRow().get("verified_at"));
    }

    @Test
    void missingBaseUrlIsPlatformPathNotHalfWorkingByok() {
        saveActiveKey(API_KEY);
        when(factory.configured()).thenReturn(false);

        assertNull(provider.openForTask(TASK_ID), "没有 base-url 时 BYOK 无处可调，保持平台路径");
        verify(factory, never()).create(anyString());
    }

    @Test
    void missingTaskRowIsPlatformPath() {
        saveActiveKey(API_KEY);

        assertNull(provider.openForTask(9999L), "查不到任务归属 → 平台路径");
        verify(factory, never()).create(anyString());
    }

    @Test
    void logsNeverContainPlaintextKeyOrCipher() {
        Logger logger = (Logger) LoggerFactory.getLogger(UserKeyModelProvider.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            saveActiveKey(API_KEY);
            String cipher = (String) keyRow().get("key_cipher");
            try (UserKeyModelProvider.Scope ignored = provider.openForTask(TASK_ID)) {
                assertNotNull(ignored);
            }
            List<String> messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertTrue(messages.stream().anyMatch(m -> m.contains("BYOK 执行路由")), "成功路由要留一条 INFO：" + messages);
            for (String message : messages) {
                assertFalse(message.contains(API_KEY), "日志不得出现明文：" + message);
                assertFalse(message.contains(cipher), "日志不得出现密文：" + message);
            }
        } finally {
            logger.detachAppender(appender);
        }
    }
}
