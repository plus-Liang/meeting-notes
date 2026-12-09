package com.meetingnotes.model;

import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * GET /api/v1/models 的组装（P2-C1）。
 *
 * <p>只做三件事：读启用目录 → 按 kind 分组 → 逐行补展示名/价格形状/可用性（外加固定预设）。
 * 不缓存：目录与价格以**请求当时**的库值为准（价格随时可能调整，缓存会造成预估与账单口径漂移）。
 */
@Service
public class ModelCatalogService {

    private final ModelCatalogReader reader;
    private final ModelAvailability availability;

    public ModelCatalogService(ModelCatalogReader reader, ModelAvailability availability) {
        this.reader = reader;
        this.availability = availability;
    }

    public ModelCatalogResponse catalog() {
        CatalogIndex index = CatalogIndex.of(reader.loadEnabled());
        return new ModelCatalogResponse(
                views(index, ModelRow.KIND_ASR),
                views(index, ModelRow.KIND_LLM),
                ModelPresets.views(index, availability));
    }

    private List<ModelCatalogResponse.ModelView> views(CatalogIndex index, String kind) {
        return index.byKind(kind).stream().map(this::toView).toList();
    }

    private ModelCatalogResponse.ModelView toView(ModelRow row) {
        return new ModelCatalogResponse.ModelView(
                row.provider(),
                row.model(),
                ModelDisplayName.of(row),
                row.kind(),
                row.currency(),
                price(row),
                row.capabilities() == null ? Map.of() : row.capabilities(),
                availability.isAvailable(row),
                availability.reasonOf(row));
    }

    /** 价格形状随 kind 变化；键名是 snake_case 字面量（Map 键不受全局命名策略影响），值全部来自 model_catalog。 */
    static Map<String, Object> price(ModelRow row) {
        Map<String, Object> price = new LinkedHashMap<>(2);
        if (ModelRow.KIND_ASR.equals(row.kind())) {
            price.put("per_audio_hour", row.pricePerAudioHour());
        } else if (ModelRow.KIND_LLM.equals(row.kind())) {
            price.put("in_per_m", row.priceInPerM());
            price.put("out_per_m", row.priceOutPerM());
        }
        return price;
    }
}
