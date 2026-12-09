package com.meetingnotes.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 固定 4 个预设（P2-C1 卡面写死，改动须走新卡）：
 *
 * <ul>
 *   <li>{@code budget} 省钱 = 本地 ASR + deepseek-flash</li>
 *   <li>{@code balanced} 均衡 = 本地 ASR + deepseek-flash（长稿靠分段，模型组合与省钱同）</li>
 *   <li>{@code quality} 高质量 = 云 ASR（deepseek/asr）+ deepseek-v4-pro；云 ASR 未配置即不可用</li>
 *   <li>{@code offline} 纯离线 = 本地 ASR + 抽取式（llmModel=null，不产生 LLM 费用）</li>
 * </ul>
 *
 * <p>预设本身不存价格：可用性只看引用行「是否在启用目录里」+ 「行级可用性」，
 * 单价仍由目录行现算（{@link ModelCatalogService} / {@link ModelEstimateService}）。
 */
public final class ModelPresets {

    /** 一个预设的静态定义；llmProvider/llmModel 为 null 表示纯离线（抽取式）。 */
    public record Definition(String id, String name,
                             String asrProvider, String asrModel,
                             String llmProvider, String llmModel) {
    }

    static final String REASON_NOT_IN_CATALOG = "模型未在目录中";

    private static final List<Definition> DEFINITIONS = List.of(
            new Definition("budget", "省钱",
                    ModelRow.PROVIDER_LOCAL, "faster-whisper-small", "deepseek", "deepseek-flash"),
            new Definition("balanced", "均衡",
                    ModelRow.PROVIDER_LOCAL, "faster-whisper-small", "deepseek", "deepseek-flash"),
            new Definition("quality", "高质量",
                    "deepseek", "asr", "deepseek", "deepseek-v4-pro"),
            new Definition("offline", "纯离线",
                    ModelRow.PROVIDER_LOCAL, "faster-whisper-small", null, null));

    private ModelPresets() {
    }

    public static List<Definition> definitions() {
        return DEFINITIONS;
    }

    /** 生成响应里的预设列表：可用性 = 每个引用行存在、kind 匹配且可用；原因按行去重后拼接。 */
    public static List<ModelCatalogResponse.PresetView> views(CatalogIndex index, ModelAvailability availability) {
        List<ModelCatalogResponse.PresetView> views = new ArrayList<>(DEFINITIONS.size());
        for (Definition def : DEFINITIONS) {
            views.add(view(def, index, availability));
        }
        return views;
    }

    private static ModelCatalogResponse.PresetView view(Definition def, CatalogIndex index,
                                                        ModelAvailability availability) {
        List<String> reasons = new ArrayList<>();
        collectReason(index, availability, def.asrProvider(), def.asrModel(), ModelRow.KIND_ASR, reasons);
        if (def.llmProvider() != null) {
            collectReason(index, availability, def.llmProvider(), def.llmModel(), ModelRow.KIND_LLM, reasons);
        }
        String reason = reasons.isEmpty() ? null : String.join("；", reasons);
        return new ModelCatalogResponse.PresetView(def.id(), def.name(), selector(def.asrProvider(), def.asrModel()),
                selector(def.llmProvider(), def.llmModel()), reason == null, reason);
    }

    private static void collectReason(CatalogIndex index, ModelAvailability availability,
                                      String provider, String model, String expectedKind, List<String> reasons) {
        Optional<ModelRow> row = index.exact(provider, model)
                .filter(found -> expectedKind.equals(found.kind()));
        String reason;
        if (row.isEmpty()) {
            reason = REASON_NOT_IN_CATALOG + "：" + selector(provider, model);
        } else {
            reason = availability.reasonOf(row.get());
        }
        if (reason != null && !reasons.contains(reason)) {
            reasons.add(reason);
        }
    }

    static String selector(String provider, String model) {
        return provider == null || model == null ? null : provider + "/" + model;
    }
}
