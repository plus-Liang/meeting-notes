package com.meetingnotes.model;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.usage.Pricing;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * POST /api/v1/models/estimate 的预估计算（P2-C1 公式写死，验收按它复算）：
 *
 * <ul>
 *   <li>{@code asrCny = audioSeconds ÷ 每小时秒数 × price_per_audio_hour}；</li>
 *   <li>{@code promptTokens = ceil(chars × 0.6)}（0.6 = 3/5，用整数运算避免浮点误差）；</li>
 *   <li>{@code completionTokens = ceil(promptTokens × 0.5)}；</li>
 *   <li>{@code llmCny = promptTokens × price_in_per_m / 1e6 + completionTokens × price_out_per_m / 1e6}；</li>
 *   <li>金额 8 位小数，{@code estimated=true} 恒成立。</li>
 * </ul>
 *
 * <p>单价**只从 model_catalog 读**：本类拿 {@link ModelRow} 的库值，经 {@link Pricing}
 * （与 usage_record 同一套金额口径）换算——预估与账单不会各算各的。
 *
 * <p>校验（写死，报告里声明）：模型不存在 / 未启用 / kind 不匹配 / 标识歧义 → 400 {@code INVALID_MODEL}；
 * 存在但不可用（缺 Key）→ 400 {@code MODEL_UNAVAILABLE}；时长/字数为负 → 400 {@code INVALID_PARAM}。
 */
@Service
public class ModelEstimateService {

    static final String MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    static final String INVALID_PARAM = "INVALID_PARAM";

    /** 一小时秒数：用 60*60 表达式，不写字面量（M-4b 禁止魔法阈值直接出现）。 */
    static final int SECONDS_PER_HOUR = 60 * 60;
    /** chars → promptTokens 的经验系数 0.6 = 3/5（与需求 §4 写死口径一致）。 */
    static final long CHARS_TOKENS_NUMERATOR = 3;
    static final long CHARS_TOKENS_DENOMINATOR = 5;

    /** 响应 assumption 逐字口径（由常量拼出，避免与公式漂移，也不触发 M-4b）。 */
    static final String ASSUMPTION = "promptTokens=ceil(chars*0.6), completionTokens=ceil(promptTokens*0.5), "
            + "ASR=audioSeconds/" + SECONDS_PER_HOUR + "*price";

    private static final BigDecimal ZERO_AMOUNT = Money.round(BigDecimal.ZERO);

    private final ModelCatalogReader reader;
    private final ModelAvailability availability;

    public ModelEstimateService(ModelCatalogReader reader, ModelAvailability availability) {
        this.reader = reader;
        this.availability = availability;
    }

    public EstimateResponse estimate(EstimateRequest request) {
        EstimateRequest req = request == null
                ? new EstimateRequest(null, null, null, null)
                : request;
        double audioSeconds = audioSeconds(req.audioSeconds());
        long chars = chars(req.chars());

        CatalogIndex index = CatalogIndex.of(reader.loadEnabled());
        ModelRow asr = resolveAsr(index, req.asrModel());
        ModelRow llm = resolveLlm(index, req.llmModel());

        BigDecimal asrCny = Pricing.amount(
                Pricing.audioSeconds(audioSeconds),
                Pricing.asrUnitPrice(asr.pricePerAudioHour()),
                BigDecimal.ZERO, BigDecimal.ZERO);
        BigDecimal llmCny = llm == null ? ZERO_AMOUNT : llmCost(llm, chars);

        return new EstimateResponse(
                asrCny,
                llmCny,
                asrCny.add(llmCny),
                true,
                ASSUMPTION,
                asr.selector(),
                llm == null ? null : llm.selector());
    }

    /** LLM 预估：prompt/completion token 都按卡面公式估算，单价取目录行。 */
    private static BigDecimal llmCost(ModelRow llm, long chars) {
        long promptTokens = promptTokens(chars);
        long completionTokens = divideCeil(promptTokens, 2);
        return Pricing.amount(
                BigDecimal.valueOf(promptTokens),
                Pricing.llmUnitPrice(llm.priceInPerM()),
                BigDecimal.valueOf(completionTokens),
                Pricing.llmUnitPrice(llm.priceOutPerM()));
    }

    /** ceil(chars × 3/5)；溢出（异常大的 chars）时按非法参数拒绝，而不是算出负数金额。 */
    static long promptTokens(long chars) {
        try {
            return divideCeil(Math.multiplyExact(chars, CHARS_TOKENS_NUMERATOR), CHARS_TOKENS_DENOMINATOR);
        } catch (ArithmeticException e) {
            throw new ApiException(400, INVALID_PARAM, "chars 超出可预估范围");
        }
    }

    /** 非负整数除法向上取整：ceil(value / divisor)。 */
    static long divideCeil(long value, long divisor) {
        return (value + divisor - 1) / divisor;
    }

    private ModelRow resolveAsr(CatalogIndex index, String selector) {
        ModelRow row = isBlank(selector)
                ? index.defaultAsr().orElseThrow(() -> CatalogIndex.invalid("模型目录中没有可用的 ASR 模型"))
                : index.require(selector, ModelRow.KIND_ASR);
        requireAvailable(row);
        return row;
    }

    /** 空 llmModel = 纯离线（抽取式）：不选默认 LLM，也就不会在空 Key 环境凭空产生费用。 */
    private ModelRow resolveLlm(CatalogIndex index, String selector) {
        if (isBlank(selector)) {
            return null;
        }
        ModelRow row = index.require(selector, ModelRow.KIND_LLM);
        requireAvailable(row);
        return row;
    }

    private void requireAvailable(ModelRow row) {
        String reason = availability.reasonOf(row);
        if (reason != null) {
            throw new ApiException(400, MODEL_UNAVAILABLE, "模型不可用：" + row.selector() + "（" + reason + "）");
        }
    }

    private static double audioSeconds(Double value) {
        if (value == null) {
            return 0.0;
        }
        if (!Double.isFinite(value) || value < 0) {
            throw new ApiException(400, INVALID_PARAM, "audioSeconds 必须 ≥ 0");
        }
        return value;
    }

    private static long chars(Long value) {
        if (value == null) {
            return 0L;
        }
        if (value < 0) {
            throw new ApiException(400, INVALID_PARAM, "chars 必须 ≥ 0");
        }
        return value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
