package com.meetingnotes.usage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 把一次任务的 {@link UsageSnapshot} 落成 usage_record 两行（ASR + LLM，P1-C2 判据要求 ≥2 行）。
 *
 * <p>写入口径（与任务卡一致）：
 * <ul>
 *   <li>ASR：units_in = 音频秒数，unit_price_in = price_per_audio_hour/60×60，units_out/price_out=0；</li>
 *   <li>LLM：units_in/out = prompt/completion tokens，单价 = catalog 的每百万 token 价 /1e6；</li>
 *   <li>funded_by 恒 platform（BYOK 在 P4）；estimated 只由 LLM 估算状态决定，ASR 秒数是实测值。</li>
 * </ul>
 *
 * <p>取不到真实 LLM 调用（llmCalls=0，如空 Key / EXTRACTIVE 兜底）：仍写 LLM 行，
 * tokens 按字符估算、estimated=true——**不伪装成精确值**。
 * 写库失败只由 worker 捕获并 WARN，不影响任务终态（计量是旁路，不能把 DONE 拖成失败）。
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

    private static final String SELECT_USER_ID = "SELECT user_id FROM task WHERE id = ?";

    private final JdbcTemplate jdbc;
    private final ModelCatalogRepository catalog;
    private final String llmModel;
    private final String asrModel;

    public UsageRecorder(JdbcTemplate jdbc, ModelCatalogRepository catalog,
                         @Value("${spring.ai.openai.chat.options.model:}") String llmModel,
                         @Value("${spring.ai.openai.audio.transcription.options.model:}") String asrModel) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.llmModel = llmModel;
        this.asrModel = asrModel;
    }

    /**
     * 写任务计量。snapshot 为 null（无计量上下文）时直接跳过。
     *
     * @param transcript 任务全文，仅在 llmCalls=0 时用于估算 prompt tokens
     */
    public void record(long taskId, String transcript, UsageSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        Long userId = userIdOf(taskId);
        if (userId == null) {
            log.warn("任务 {} 不存在，跳过 usage_record 写入", taskId);
            return;
        }
        CatalogRow asr = catalog.findAsr(asrModel);
        CatalogRow llm = catalog.findLlm(llmModel);
        if (asr == null || !asr.hasAsrPrice() || llm == null || !llm.hasLlmPrice()) {
            log.warn("model_catalog 缺少可用的 asr/llm 单价行（asr={}, llm={}），跳过 usage_record 写入：task={}",
                    asr, llm, taskId);
            return;
        }
        boolean llmEstimated = snapshot.estimated();
        long promptTokens = snapshot.promptTokens();
        long completionTokens = snapshot.completionTokens();
        if (snapshot.llmCalls() == 0) {
            promptTokens = TokenEstimator.estimate(transcript);
            completionTokens = 0;
            llmEstimated = true;
        }
        BigDecimal asrUnits = Pricing.audioSeconds(snapshot.asrSeconds());
        BigDecimal asrUnitPrice = Pricing.asrUnitPrice(asr.pricePerAudioHour());
        BigDecimal asrAmount = Pricing.amount(asrUnits, asrUnitPrice, BigDecimal.ZERO, BigDecimal.ZERO);
        BigDecimal llmUnitsIn = BigDecimal.valueOf(promptTokens);
        BigDecimal llmUnitsOut = BigDecimal.valueOf(completionTokens);
        BigDecimal llmPriceIn = Pricing.llmUnitPrice(llm.priceInPerM());
        BigDecimal llmPriceOut = Pricing.llmUnitPrice(llm.priceOutPerM());
        BigDecimal llmAmount = Pricing.amount(llmUnitsIn, llmPriceIn, llmUnitsOut, llmPriceOut);

        jdbc.update(INSERT_SQL,
                taskId, userId, asr.provider(), asr.model(), "asr",
                asrUnits, BigDecimal.ZERO, asrUnitPrice, BigDecimal.ZERO, asrAmount, "platform", false,
                taskId, userId, llm.provider(), llm.model(), "llm",
                llmUnitsIn, llmUnitsOut, llmPriceIn, llmPriceOut, llmAmount, "platform", llmEstimated);
        log.info("usage_record 已写入：task={} asr={}s/{}元（{}），llm={}+{}tok/{}元（{}，estimated={}）",
                taskId, asrUnits, asrAmount, asr.provider() + "/" + asr.model(),
                llmUnitsIn, llmUnitsOut, llmAmount, llm.provider() + "/" + llm.model(), llmEstimated);
    }

    private Long userIdOf(long taskId) {
        try {
            return jdbc.queryForObject(SELECT_USER_ID, Long.class, taskId);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }
}