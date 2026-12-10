package com.meetingnotes.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * P5-C2：内部 LLM 代理的单次调用记账——**调用成功才写，且只写 1 行**。
 *
 * <p>口径（与任务卡逐字一致）：
 * <ul>
 *   <li>{@code source='agent'}、{@code kind='llm'}：与 task/scene/quiz 分开对账，也是免费用户
 *       「月 30 次」的计数来源（见 {@code AgentLlmController}）；</li>
 *   <li>{@code funded_by}：用用户自带 Key → {@code user}（金额照记、平台成本/预算排除），
 *       否则 {@code platform}；</li>
 *   <li>单价取 {@code model_catalog} **写入当时**的快照；金额仍走 P1 的 {@link Pricing#amount}
 *       （{@code units_in×price_in + units_out×price_out}），不改公式；</li>
 *   <li>usage 缺失时由调用方先按 {@link TokenEstimator} 估算并置 {@code estimated=true}；本类只忠实落库。</li>
 * </ul>
 *
 * <p>失败/4xx 路径不调用本类（调用方保证）；写库异常**不吞**——调用已经产生费用，
 * 记账失败必须暴露成 500，而不是悄悄返回成功（钱与账不能静默分叉）。
 */
@Component
public class AgentUsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(AgentUsageRecorder.class);

    /** 内部代理的 source 值（V26 扩的 CHECK 允许值）。 */
    public static final String SOURCE_AGENT = "agent";

    static final String INSERT_SQL = """
            INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out,
                                      unit_price_in, unit_price_out, amount_cny, funded_by, estimated, source)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    /** catalog 缺行时的占位 provider（金额/单价只能记 0，同时 WARN，绝不冒充某个真实单价）。 */
    static final String UNKNOWN_PROVIDER = "unknown";

    private final JdbcTemplate jdbc;
    private final ModelCatalogRepository catalog;

    public AgentUsageRecorder(JdbcTemplate jdbc, ModelCatalogRepository catalog) {
        this.jdbc = jdbc;
        this.catalog = catalog;
    }

    /** 一次调用的计量输入（模型名取响应里的实际模型，缺失时由调用方回退请求模型）。 */
    public record AgentCallUsage(long taskId, long userId, String model,
                                 long promptTokens, long completionTokens,
                                 boolean estimated, boolean userFunded) {
    }

    /** 写 1 行 {@code source='agent'} 的 LLM 用量；单价为本次写入时的 catalog 快照。 */
    public void record(AgentCallUsage usage) {
        CatalogRow row = findLlmRow(usage.model());
        BigDecimal unitsIn = BigDecimal.valueOf(usage.promptTokens());
        BigDecimal unitsOut = BigDecimal.valueOf(usage.completionTokens());
        String fundedBy = usage.userFunded() ? "user" : "platform";
        if (row == null || !row.hasLlmPrice()) {
            // 没有快照就记不了价：仍写 1 行保持「每次成功调用都有账」，但单价/金额为 0 并 WARN。
            jdbc.update(INSERT_SQL,
                    usage.taskId(), usage.userId(), UNKNOWN_PROVIDER, safeModel(usage.model()), "llm",
                    unitsIn, unitsOut, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    fundedBy, true, SOURCE_AGENT);
            log.warn("agent 用量已记账但缺少 model_catalog 快照（model={}，task={}）：单价/金额记 0，estimated=true",
                    safeModel(usage.model()), usage.taskId());
            return;
        }
        BigDecimal priceIn = Pricing.llmUnitPrice(row.priceInPerM());
        BigDecimal priceOut = Pricing.llmUnitPrice(row.priceOutPerM());
        BigDecimal amount = Pricing.amount(unitsIn, priceIn, unitsOut, priceOut);
        jdbc.update(INSERT_SQL,
                usage.taskId(), usage.userId(), row.provider(), row.model(), "llm",
                unitsIn, unitsOut, priceIn, priceOut, amount,
                fundedBy, usage.estimated(), SOURCE_AGENT);
        log.info("agent 用量已记账：provider/model={}/{}，{}+{} tok，{} 元（funded_by={}，estimated={}，task={}）",
                row.provider(), row.model(), unitsIn, unitsOut, amount, fundedBy, usage.estimated(), usage.taskId());
    }

    /** 先按模型名精确匹配（不把 pro 记成 flash 的价）；找不到才走 P1 的确定性 catalog 匹配兜底。 */
    private CatalogRow findLlmRow(String model) {
        List<CatalogRow> rows = catalog.load("llm");
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        String needle = model == null ? "" : model.trim();
        if (!needle.isEmpty()) {
            for (CatalogRow row : rows) {
                if (needle.equalsIgnoreCase(row.model())) {
                    return row;
                }
            }
        }
        return catalog.findLlm(needle);
    }

    private static String safeModel(String model) {
        return model == null || model.isBlank() ? "unknown" : model;
    }
}