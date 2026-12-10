package com.meetingnotes.key;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * P4-C3b：执行期 BYOK 路由——当前任务归属用户对 {@code provider='deepseek'} 是否有
 * {@code status='active'} 的 Key，有就解出明文现场构建用户 Key 模型，没有就返回 null（走平台 Key）。
 *
 * <p>安全口径（K-63：密钥泄露面 = 日志 / 异常 / 响应）：
 * <ul>
 *   <li>明文只在 {@link #openForTask} 的栈里出现，交给 {@link ByokChatModelFactory} 后不再被本类持有；
 *       不写字段、不缓存、不进日志、不进异常 message；</li>
 *   <li>返回的 {@link Scope} 是**一次性作用域**：调用方 try-with-resources 用完即 {@link Scope#close()}，
 *       之后 {@link Scope#model()} 不可再取（引用已被丢弃）；</li>
 *   <li>密文解不开（主密钥轮换 / 被篡改）→ 该行置 {@code status='invalid'}、{@code verified_at=NULL}，
 *       抛固定文案 {@link ByokUnavailableException}——**不冒泡 500、不带 cause**；invalid 标记走**独立事务**
 *       （REQUIRES_NEW）提交：同步重跑入口整段在事务里，标记不能被它的回滚吃掉；</li>
 *   <li>有 active Key 但调用失败时由调用方抛同一个异常，**绝不静默回退平台 Key**（那会把平台的钱记到用户账上）。</li>
 * </ul>
 *
 * <p>本类不做任何网络探测；Key 可用性在真实调用时才知道（P4-C2 的 verify 只做格式校验）。
 */
@Component
public class UserKeyModelProvider {

    private static final Logger log = LoggerFactory.getLogger(UserKeyModelProvider.class);

    /** LLM 的 Key provider（首批只有 deepseek；ASR Key 本卡只保留存储，不参与执行）。 */
    public static final String PROVIDER = "deepseek";

    static final String SELECT_TASK_OWNER = "SELECT user_id FROM task WHERE id = ?";
    static final String SELECT_ACTIVE_CIPHER = "SELECT key_cipher FROM user_model_key"
            + " WHERE user_id = ? AND provider = '" + PROVIDER + "' AND status = 'active'";
    static final String MARK_INVALID = "UPDATE user_model_key SET status = 'invalid', verified_at = NULL"
            + " WHERE user_id = ? AND provider = '" + PROVIDER + "'";

    private final JdbcTemplate jdbc;
    private final ByokMasterKey masterKey;
    private final ByokChatModelFactory factory;
    /** 独立事务：同步重跑入口（改模板/改判）整体在事务里，解密失败要靠它把 invalid 提交出去。 */
    private final TransactionTemplate requiresNew;

    public UserKeyModelProvider(JdbcTemplate jdbc, ByokMasterKey masterKey, ByokChatModelFactory factory,
                                PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.masterKey = masterKey;
        this.factory = factory;
        this.requiresNew = txManager == null ? null : new TransactionTemplate(txManager);
        if (this.requiresNew != null) {
            this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    /**
     * 解析本任务可用的用户 Key 模型。
     *
     * @return 非 null = 本次调用必须用用户 Key；null = 没有 active Key（或功能未启用），走平台 Key 路径
     * @throws ByokUnavailableException 有 active Key 但密文解不开（已把该行置 invalid，固定文案、无 cause）
     */
    public Scope openForTask(long taskId) {
        if (!masterKey.enabled()) {
            return null;
        }
        Long userId = ownerOf(taskId);
        if (userId == null) {
            return null;
        }
        String cipherText = activeCipher(userId);
        if (cipherText == null) {
            return null;
        }
        if (!factory.configured()) {
            log.warn("BYOK 未生效：本部署未配置云档 base-url，用户 Key 无处可调；任务保持平台路径（user_id={} task={}）",
                    userId, taskId);
            return null;
        }
        String apiKey;
        try {
            apiKey = masterKey.cipher().decrypt(cipherText);
        } catch (ByokCryptoException e) {
            markInvalid(userId);
            log.warn("BYOK 密文解不开（主密钥轮换/篡改）：user_id={} task={} → 该行置 invalid，"
                    + "任务按 BYOK_UNAVAILABLE 失败（不回显密文）", userId, taskId);
            throw new ByokUnavailableException();
        }
        log.info("BYOK 执行路由：task={} user_id={} provider={} 使用用户自带 Key（不缓存明文、不落日志）",
                taskId, userId, PROVIDER);
        return new Scope(factory.create(apiKey));
    }

    private Long ownerOf(long taskId) {
        List<Long> rows;
        try {
            rows = jdbc.queryForList(SELECT_TASK_OWNER, Long.class, taskId);
        } catch (RuntimeException e) {
            log.warn("BYOK 解析任务归属失败（按平台路径继续）：task={}，{}", taskId, e.getClass().getSimpleName());
            return null;
        }
        return rows == null || rows.isEmpty() ? null : rows.get(0);
    }

    private String activeCipher(long userId) {
        try {
            List<String> rows = jdbc.queryForList(SELECT_ACTIVE_CIPHER, String.class, userId);
            return rows == null || rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.warn("BYOK 读取用户 Key 失败（按平台路径继续）：user_id={}，{}", userId, e.getClass().getSimpleName());
            return null;
        }
    }

    private void markInvalid(long userId) {
        try {
            if (requiresNew != null) {
                requiresNew.executeWithoutResult(status -> jdbc.update(MARK_INVALID, userId));
            } else {
                jdbc.update(MARK_INVALID, userId);
            }
        } catch (RuntimeException e) {
            log.warn("BYOK 把解不开的 Key 置 invalid 失败（任务仍按 BYOK_UNAVAILABLE 失败）：user_id={}，{}",
                    userId, e.getClass().getSimpleName());
        }
    }

    /**
     * 一次性作用域：持有「用用户 Key 构建的 model」直到 close；close 后引用被丢弃，
     * 线程池/异步代码拿不到 Key（本类不缓存、不放 ThreadLocal）。
     */
    public static final class Scope implements AutoCloseable {

        private ChatModel model;

        public Scope(ChatModel model) {
            this.model = model;
        }

        /** 取本次调用用的模型；已 close 后调用属于编程错误。 */
        public ChatModel model() {
            if (model == null) {
                throw new IllegalStateException("BYOK 作用域已关闭，不得再用用户 Key 模型");
            }
            return model;
        }

        @Override
        public void close() {
            model = null;
        }
    }
}
