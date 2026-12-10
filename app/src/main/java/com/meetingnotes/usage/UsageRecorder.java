package com.meetingnotes.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把一次任务的 {@link UsageSnapshot} 落成 usage_record 两行（ASR + LLM，P1-C2 判据要求 ≥2 行）。
 *
 * <p>写入口径（与任务卡一致）：
 * <ul>
 *   <li>ASR：units_in = 音频秒数，unit_price_in = price_per_audio_hour/60×60，units_out/price_out=0；
 *       行里的 provider/model 用**任务选的** {@code task.asr_model} 匹配 catalog（未选才回退配置值）；</li>
 *   <li>LLM：units_in/out = prompt/completion tokens，单价 = catalog 的每百万 token 价 /1e6；
 *       **P2-C3 起行里的 model 用实际调用的模型**（{@code UsageSnapshot.llmModel}，降级后即 flash），
 *       单价按该行取，账单不按任务快照的 pro 价；</li>
 *   <li>funded_by：ASR 行恒 {@code platform}（本地 ASR 平台承担）；LLM 行 P4-C3b 起按
 *       {@code UsageSnapshot.userFunded()}——用用户自带 Key → {@code user}（金额照记、平台成本/预算排除），
 *       否则 {@code platform}；零 LLM 调用占位行恒 {@code platform}。estimated 只由 LLM 估算状态决定，
 *       ASR 秒数是实测值。</li>
 * </ul>
 *
 * <p><b>P2-C3 纯离线/零调用</b>：{@code llmCalls == 0}（含纯离线任务）仍写一条 llm 行以保持
 * 「每任务 ≥2 行」不变量，但 units/单价/金额全 0、estimated=false、{@code provider=local, model=extractive}
 * ——**不按字符估算伪造费用**（P1 的估算口径只在真实调用发生后才使用）。
 *
 * <p>写库失败只由 worker 捕获并 WARN，不影响任务终态（计量是旁路，不能把 DONE 拖成失败）。
 */
@Component
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    /** 一次 INSERT 写两行：任一行失败整条回滚，避免只落半套账。 */
    static final String INSERT_SQL = """
            INSERT INTO usage_record (task_id, user_id, provider, model, kind, units_in, units_out,
                                      unit_price_in, unit_price_out, amount_cny, funded_by, estimated)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?),
                   (?,?,?,?,?,?,?,?,?,?,?,?)
            """;

    /** P2-C3：一次查出归属 + 任务级模型两列（执行侧计量按任务选型匹配 catalog）。 */
    static final String SELECT_TASK = "SELECT user_id, asr_model, llm_model FROM task WHERE id = ?";

    /** 纯离线/零 LLM 调用的占位行（不伪造费用，仍保持每任务两行不变量）。 */
    static final String EXTRACTIVE_PROVIDER = "local";
    static final String EXTRACTIVE_MODEL = "extractive";

    private final JdbcTemplate jdbc;
    private final ModelCatalogRepository catalog;
    private final String llmModel;
    private final String asrModel;

    public UsageRecorder(JdbcTemplate jdbc, ModelCatalogRepository catalog,
                         @Value("${spring.ai.openai.chat.options.model:}") String llmModel,
                         @Value("${spring.ai.openai.audio.transcription.options.model:}") String asrModel) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.llmModel = llmModel == null ? "" : llmModel.trim();
        this.asrModel = asrModel == null ? "" : asrModel.trim();
    }

    /**
     * 静默写计量（worker 收口用）：recorder 为 null（测试直接 new worker）或没用量的任务直接跳过，
     * 写库失败只 WARN——计量是旁路，不能把 DONE 拖成失败。
     */
    public static void recordQuietly(UsageRecorder recorder, long taskId, String transcript, UsageSnapshot snapshot) {
        if (recorder == null || snapshot == null) {
            return;
        }
        try {
            recorder.record(taskId, transcript, snapshot);
        } catch (RuntimeException e) {
            log.warn("usage_record 写入失败（不影响任务完成）", e);
        }
    }

    /**
     * 写任务计量。snapshot 为 null（无计量上下文）时直接跳过。
     *
     * @param transcript 任务全文（P2-C3 起零调用不再用它估算 token，只为兼容签名保留）
     */
    public void record(long taskId, String transcript, UsageSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        TaskUsage task = taskOf(taskId);
        if (task == null) {
            log.warn("任务 {} 不存在，跳过 usage_record 写入", taskId);
            return;
        }
        List<CatalogRow> asrRows = catalog.load("asr");
        CatalogRow asr = pickExact(asrRows, task.asrModel(), true);
        if (asr == null) {
            asr = pickExact(asrRows, asrModel, true);
        }
        if (asr == null || !asr.hasAsrPrice()) {
            log.warn("model_catalog 缺少可用的 asr 单价行（task.asr_model={}, 配置={}），跳过 usage_record 写入：task={}",
                    task.asrModel(), asrModel, taskId);
            return;
        }
        BigDecimal asrUnits = Pricing.audioSeconds(snapshot.asrSeconds());
        BigDecimal asrUnitPrice = Pricing.asrUnitPrice(asr.pricePerAudioHour());
        BigDecimal asrAmount = Pricing.amount(asrUnits, asrUnitPrice, BigDecimal.ZERO, BigDecimal.ZERO);

        if (snapshot.llmCalls() == 0) {
            // P2-C3：纯离线 / 未发生任何 LLM 调用 → 零费用占位行，绝不按字符估算伪造费用
            jdbc.update(INSERT_SQL,
                    taskId, task.userId(), asr.provider(), asr.model(), "asr",
                    asrUnits, BigDecimal.ZERO, asrUnitPrice, BigDecimal.ZERO, asrAmount, "platform", false,
                    taskId, task.userId(), EXTRACTIVE_PROVIDER, EXTRACTIVE_MODEL, "llm",
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    "platform", false);
            log.info("usage_record 已写入（零 LLM 调用）：task={} asr={}s/{}元（{}），llm=0tok/0元（local/extractive）",
                    taskId, asrUnits, asrAmount, asr.provider() + "/" + asr.model());
            return;
        }

        // 账单按实际：优先快照记录的实际模型（降级到 flash 时即 flash），否则任务选型，最后回退配置值
        String llmSelector = snapshot.llmModel() != null ? snapshot.llmModel()
                : task.llmModel() != null ? task.llmModel() : llmModel;
        List<CatalogRow> llmRows = catalog.load("llm");
        CatalogRow llm = pickExact(llmRows, llmSelector, false);
        if (llm == null) {
            llm = pickExact(llmRows, llmModel, false);
        }
        if (llm == null || !llm.hasLlmPrice()) {
            log.warn("model_catalog 缺少可用的 llm 单价行（实际模型={}, 配置={}），跳过 usage_record 写入：task={}",
                    llmSelector, llmModel, taskId);
            return;
        }
        boolean llmEstimated = snapshot.estimated();
        long promptTokens = snapshot.promptTokens();
        long completionTokens = snapshot.completionTokens();
        BigDecimal llmUnitsIn = BigDecimal.valueOf(promptTokens);
        BigDecimal llmUnitsOut = BigDecimal.valueOf(completionTokens);
        BigDecimal llmPriceIn = Pricing.llmUnitPrice(llm.priceInPerM());
        BigDecimal llmPriceOut = Pricing.llmUnitPrice(llm.priceOutPerM());
        BigDecimal llmAmount = Pricing.amount(llmUnitsIn, llmPriceIn, llmUnitsOut, llmPriceOut);

        jdbc.update(INSERT_SQL,
                taskId, task.userId(), asr.provider(), asr.model(), "asr",
                asrUnits, BigDecimal.ZERO, asrUnitPrice, BigDecimal.ZERO, asrAmount, "platform", false,
                taskId, task.userId(), llm.provider(), llm.model(), "llm",
                llmUnitsIn, llmUnitsOut, llmPriceIn, llmPriceOut, llmAmount,
                snapshot.userFunded() ? "user" : "platform", llmEstimated);
        log.info("usage_record 已写入：task={} asr={}s/{}元（{}），llm={}+{}tok/{}元（{}，funded_by={}，estimated={}）",
                taskId, asrUnits, asrAmount, asr.provider() + "/" + asr.model(),
                llmUnitsIn, llmUnitsOut, llmAmount, llm.provider() + "/" + llm.model(),
                snapshot.userFunded() ? "user" : "platform", llmEstimated);
    }

    /**
     * 选 catalog 行：选择器带 {@code provider/model} 时先按 provider+model 精确命中（任务选型就是这种写法）；
     * 否则/未命中时走 P1-C2 的 {@link CatalogMatcher}（裸模型名/配置值的精确→包含→最低价规则）。
     */
    private static CatalogRow pickExact(List<CatalogRow> rows, String selector, boolean asr) {
        String needle = selector == null ? "" : selector.trim();
        if (needle.isEmpty() || rows == null || rows.isEmpty()) {
            return null;
        }
        int slash = needle.indexOf('/');
        if (slash > 0 && slash < needle.length() - 1) {
            String provider = needle.substring(0, slash).trim();
            String model = needle.substring(slash + 1).trim();
            CatalogRow exact = rows.stream()
                    .filter(row -> provider.equals(row.provider()) && model.equals(row.model()))
                    .findFirst().orElse(null);
            if (exact != null) {
                return exact;
            }
        }
        return asr ? CatalogMatcher.pickAsr(rows, needle) : CatalogMatcher.pickLlm(rows, needle);
    }

    /** 查归属 + 任务级模型两列；行不存在返回 null（worker 侧会 WARN 跳过）。 */
    private TaskUsage taskOf(long taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT_TASK, taskId);
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        return new TaskUsage(numberValue(row, "user_id"), stringValue(row, "asr_model"),
                stringValue(row, "llm_model"));
    }

    /** 列标签大小写归一（PG 小写 / H2 大写都兼容）。 */
    private static Object value(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        return row.get(key.toUpperCase(Locale.ROOT));
    }

    private static String stringValue(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value == null ? null : value.toString();
    }

    private static long numberValue(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 任务归属 + 模型两列（包级可见供单测构造）。 */
    record TaskUsage(long userId, String asrModel, String llmModel) {
    }
}
