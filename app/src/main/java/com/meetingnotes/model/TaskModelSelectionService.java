package com.meetingnotes.model;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meetingnotes.common.ApiException;
import com.meetingnotes.common.UserContext;
import com.meetingnotes.quota.BudgetGate;
import com.meetingnotes.usage.CatalogRow;
import com.meetingnotes.usage.ModelCatalogRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * P2-C2：把「创建入口传了什么模型」解析成 {@link TaskModelSelection}（asr/llm 两列 + 快照 JSON）。
 *
 * <p>三个来源，优先级从高到低（口径写死，避免验收争议）：
 * <ol>
 *   <li><b>preset</b>：{@link ModelPresets} 的固定定义（省钱/均衡/高质量/纯离线）；
 *       预设不可用（引用行不在目录 / 缺 Key）→ 400 {@code MODEL_UNAVAILABLE}，原因原样透传；</li>
 *   <li><b>显式模型</b> {@code asr_model}/{@code llm_model}：走 C1 的 {@link CatalogIndex#require}
 *       （不存在 / 未启用 / kind 错 → 400 {@code INVALID_MODEL}），命中但不可用 → 400
 *       {@code MODEL_UNAVAILABLE}。{@code llm_model} 显式空串/null = <b>纯离线</b>（llm=null）；
 *       {@code asr_model} 空串按"没传"处理（回退默认 ASR）；</li>
 *   <li><b>default</b>：用当前配置值（{@code ASR_MODEL} / {@code LLM_MODEL}，即
 *       {@code spring.ai.openai.*.options.model}）按 <b>P1-C2 的 CatalogMatcher 规则</b>匹配
 *       （精确 → 包含 → 最低价）——与 {@code usage_record} 的匹配同一套实现，保证
 *       {@code task.*_model} 与将来写入的用量行不会各算各的。目录里连对应 kind 的启用行都没有时
 *       才「匹配不到」：记 WARN、快照为 null、任务照常创建。</li>
 * </ol>
 *
 * <p>互斥：{@code preset} 与任一显式模型字段同时出现 → 400 {@code INVALID_PARAM}（三选一）。
 * LLM 未配置（{@code app.llm.enabled=false}）时默认来源按纯离线处理，避免把不可调用的模型写进任务。
 */
@Service
public class TaskModelSelectionService {

    private static final Logger log = LoggerFactory.getLogger(TaskModelSelectionService.class);

    static final String INVALID_PARAM = "INVALID_PARAM";
    static final String MODEL_UNAVAILABLE = "MODEL_UNAVAILABLE";
    static final String REASON_NOT_IN_CATALOG = "模型未在目录中";

    static final String SOURCE_USER = "user";
    static final String SOURCE_PRESET = "preset";
    static final String SOURCE_DEFAULT = "default";

    private final ModelCatalogReader reader;
    private final ModelAvailability availability;
    /** P1-C2 的默认匹配规则（精确 → 包含 → 最低价）；与 usage_record 共用，避免两套口径。 */
    private final ModelCatalogRepository defaultCatalog;
    private final ObjectMapper mapper;
    private final String configuredAsr;
    private final String configuredLlm;
    private final ZoneId zone;
    /** D-423：免费额度（平台成本）用尽时强制离线；测试直调可为 null。 */
    private BudgetGate budgetGate;

    public TaskModelSelectionService(ModelCatalogReader reader,
                                     ModelAvailability availability,
                                     ModelCatalogRepository defaultCatalog,
                                     ObjectMapper mapper,
                                     @Value("${spring.ai.openai.audio.transcription.options.model:}") String configuredAsr,
                                     @Value("${spring.ai.openai.chat.options.model:}") String configuredLlm,
                                     @Value("${TZ:Asia/Shanghai}") String configuredZone) {
        this.reader = reader;
        this.availability = availability;
        this.defaultCatalog = defaultCatalog;
        this.mapper = mapper;
        this.configuredAsr = configuredAsr == null ? "" : configuredAsr.trim();
        this.configuredLlm = configuredLlm == null ? "" : configuredLlm.trim();
        this.zone = parseZone(configuredZone);
    }

    /** Spring 注入（测试可直接 new，不触发降级）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBudgetGate(BudgetGate budgetGate) {
        this.budgetGate = budgetGate;
    }

    /**
     * @param asrModel   入口传的 {@code asr_model}（可空）
     * @param asrExplicit 该字段是否**出现**（multipart/JSON 都算；空串按"没传"处理见实现）
     * @param llmModel   入口传的 {@code llm_model}（显式空串/null = 纯离线）
     * @param llmExplicit 该字段是否出现；出现且为空 → 纯离线
     * @param preset      预设 id（budget/balanced/quality/offline），空 = 未用预设
     */
    public TaskModelSelection select(String asrModel, boolean asrExplicit,
                                     String llmModel, boolean llmExplicit,
                                     String preset) {
        // D-423：免费额度用尽 → 强制抽取式（离线），任务仍继续转写
        if (degradedToOffline()) {
            return offlineSelection();
        }
        String presetId = trimToNull(preset);
        if (presetId != null && (asrExplicit || llmExplicit)) {
            throw new ApiException(400, INVALID_PARAM,
                    "preset 与 asr_model/llm_model 不能同时指定（三选一：preset 或显式模型或默认）");
        }
        CatalogIndex index = CatalogIndex.of(reader.loadEnabled());
        if (presetId != null) {
            return presetSelection(index, presetId);
        }
        if (asrExplicit || llmExplicit) {
            return explicitSelection(index, asrModel, llmModel, llmExplicit);
        }
        return defaultSelection(index);
    }

    private boolean degradedToOffline() {
        if (budgetGate == null) {
            return false;
        }
        try {
            long userId = UserContext.current();
            return budgetGate.exhausted(userId) && !budgetGate.hasActiveUserKey(userId);
        } catch (RuntimeException e) {
            return false; // 无请求上下文（测试/后台）不降级
        }
    }

    /** 免费额度用尽时的选型：LLM 置空（抽取式），ASR 仍按默认本地。 */
    private TaskModelSelection offlineSelection() {
        try {
            CatalogIndex index = CatalogIndex.of(reader.loadEnabled());
            return build(SOURCE_DEFAULT, "offline-quota", defaultAsrRow(index), null);
        } catch (RuntimeException e) {
            log.warn("免费额度降级时解析默认 ASR 失败，任务按无选型创建（仍为离线）", e);
            return TaskModelSelection.none();
        }
    }

    private TaskModelSelection presetSelection(CatalogIndex index, String presetId) {
        ModelPresets.Definition definition = ModelPresets.definitions().stream()
                .filter(def -> def.id().equals(presetId))
                .findFirst()
                .orElseThrow(() -> new ApiException(400, INVALID_PARAM,
                        "未知预设：" + presetId + "（可用：budget/balanced/quality/offline）"));
        ModelRow asr = requirePresetRow(index, definition.asrProvider(), definition.asrModel(),
                ModelRow.KIND_ASR);
        ModelRow llm = definition.llmProvider() == null
                ? null
                : requirePresetRow(index, definition.llmProvider(), definition.llmModel(),
                        ModelRow.KIND_LLM);
        return build(SOURCE_PRESET, definition.id(), asr, llm);
    }

    private TaskModelSelection explicitSelection(CatalogIndex index, String asrModel,
                                                 String llmModel, boolean llmExplicit) {
        String asrSelector = trimToNull(asrModel);
        // asr_model 显式空串 = 没传（回退默认 ASR）；llm_model 显式空串 = 纯离线（下面 llm 保持 null）
        ModelRow asr = asrSelector == null
                ? defaultAsrRow(index)
                : requireAvailable(index.require(asrSelector, ModelRow.KIND_ASR));
        if (asr == null) {
            log.warn("显式选型缺少可匹配目录的 ASR 模型（配置 {}），本任务不写模型快照", configuredAsr);
            return TaskModelSelection.none();
        }
        ModelRow llm = null;
        String llmSelector = trimToNull(llmModel);
        if (llmExplicit && llmSelector != null) {
            llm = requireAvailable(index.require(llmSelector, ModelRow.KIND_LLM));
        }
        return build(SOURCE_USER, null, asr, llm);
    }

    private TaskModelSelection defaultSelection(CatalogIndex index) {
        ModelRow asr = defaultAsrRow(index);
        if (asr == null) {
            log.warn("默认 ASR 模型匹配不到 model_catalog（ASR_MODEL={}），本任务不写模型快照", configuredAsr);
            return TaskModelSelection.none();
        }
        ModelRow llm = null;
        // LLM 未配置（空 Key）或 LLM_MODEL 为空：默认即纯离线，不写不可调用的模型
        if (availability.llmEnabled() && !configuredLlm.isEmpty()) {
            llm = mapMatched(index, defaultCatalog.findLlm(configuredLlm));
            if (llm == null) {
                log.warn("默认 LLM 模型匹配不到 model_catalog（LLM_MODEL={}），本任务不写模型快照", configuredLlm);
                return TaskModelSelection.none();
            }
        }
        return build(SOURCE_DEFAULT, null, asr, llm);
    }

    /** 默认 ASR：配置为空 → 目录里的本地行；否则按 P1-C2 规则匹配。 */
    private ModelRow defaultAsrRow(CatalogIndex index) {
        if (configuredAsr.isEmpty()) {
            return index.defaultAsr().orElse(null);
        }
        return mapMatched(index, defaultCatalog.findAsr(configuredAsr));
    }

    /** CatalogRow（计费口径的匹配结果）→ ModelRow（带 capabilities/currency）；目录里找不到则 null。 */
    private static ModelRow mapMatched(CatalogIndex index, CatalogRow matched) {
        if (matched == null) {
            return null;
        }
        return index.exact(matched.provider(), matched.model()).orElse(null);
    }

    private ModelRow requirePresetRow(CatalogIndex index, String provider, String model, String kind) {
        String selector = provider + "/" + model;
        Optional<ModelRow> row = index.exact(provider, model).filter(found -> kind.equals(found.kind()));
        if (row.isEmpty()) {
            throw new ApiException(400, MODEL_UNAVAILABLE,
                    "模型不可用：" + selector + "（" + REASON_NOT_IN_CATALOG + "）");
        }
        return requireAvailable(row.get());
    }

    private ModelRow requireAvailable(ModelRow row) {
        String reason = availability.reasonOf(row);
        if (reason != null) {
            throw new ApiException(400, MODEL_UNAVAILABLE,
                    "模型不可用：" + row.selector() + "：" + reason);
        }
        return row;
    }

    /** 快照（JSON 键一律 snake_case，D-041）：来源/预设/模型/provider/单价/能力/时间。 */
    private TaskModelSelection build(String source, String presetId, ModelRow asr, ModelRow llm) {
        Map<String, Object> provider = new LinkedHashMap<>(2);
        provider.put("asr", asr.provider());
        provider.put("llm", llm == null ? null : llm.provider());

        Map<String, Object> capabilities = new LinkedHashMap<>(2);
        capabilities.put("asr", asr.capabilities() == null ? Map.of() : asr.capabilities());
        capabilities.put("llm", llm == null ? null : llm.capabilities());

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("source", source);
        snapshot.put("preset_id", presetId);
        snapshot.put("asr_model", asr.selector());
        snapshot.put("llm_model", llm == null ? null : llm.selector());
        snapshot.put("provider", provider);
        snapshot.put("price_per_audio_hour", asr.pricePerAudioHour());
        snapshot.put("price_in_per_m", llm == null ? null : llm.priceInPerM());
        snapshot.put("price_out_per_m", llm == null ? null : llm.priceOutPerM());
        snapshot.put("capabilities", capabilities);
        snapshot.put("selected_at", OffsetDateTime.now(zone).toString());
        try {
            return new TaskModelSelection(asr.selector(), llm == null ? null : llm.selector(),
                    mapper.writeValueAsString(snapshot));
        } catch (JsonProcessingException e) {
            // 目录值是原始类型，理论不可达；真发生也绝不阻塞建任务（按"匹配不到"降级）
            log.warn("模型选型快照序列化失败，本任务不写快照", e);
            return TaskModelSelection.none();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static ZoneId parseZone(String configuredZone) {
        try {
            return ZoneId.of(configuredZone == null ? "" : configuredZone.trim());
        } catch (RuntimeException e) {
            return ZoneOffset.ofHours(8); // 与部署默认 TZ=Asia/Shanghai 同偏移；坏配置不阻塞建任务
        }
    }
}
