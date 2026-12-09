package com.meetingnotes.model;

import com.meetingnotes.common.ApiException;

import java.util.List;
import java.util.Optional;

/**
 * 一次请求内的「启用目录快照」+ 模型标识解析（P2-C1 写死口径）。
 *
 * <p>对外模型标识两种写法：
 * <ul>
 *   <li>{@code provider/model}（推荐，预设与响应都用它）；</li>
 *   <li>裸 {@code model}（兼容 P2-C2 卡片里 {@code task.llm_model='deepseek-v4-pro'} 这种写法）——
 *       同名多行时判歧义（400），不猜。</li>
 * </ul>
 *
 * <p>校验顺序与错误码（写死，避免验收争议）：
 * 不存在 / 未启用 / 类型不匹配 / 标识歧义 → 400 {@code INVALID_MODEL}；
 * 存在但不可用（缺 Key）由调用方检查可用性 → 400 {@code MODEL_UNAVAILABLE}。
 */
public final class CatalogIndex {

    static final String INVALID_MODEL = "INVALID_MODEL";

    private final List<ModelRow> rows;

    private CatalogIndex(List<ModelRow> rows) {
        this.rows = List.copyOf(rows);
    }

    public static CatalogIndex of(List<ModelRow> rows) {
        return new CatalogIndex(rows == null ? List.of() : rows);
    }

    public List<ModelRow> rows() {
        return rows;
    }

    /** 某个 kind 的启用行（保持 SQL 的 id 顺序）。 */
    public List<ModelRow> byKind(String kind) {
        return rows.stream().filter(row -> kind.equals(row.kind())).toList();
    }

    /** 按 provider + model 精确定位（不看 kind；kind 由调用方判断）。 */
    public Optional<ModelRow> exact(String provider, String model) {
        return rows.stream()
                .filter(row -> provider.equals(row.provider()) && model.equals(row.model()))
                .findFirst();
    }

    /**
     * 解析选择器并要求 kind 匹配。
     *
     * @param selector     用户传入的 {@code provider/model} 或裸 model
     * @param expectedKind {@link ModelRow#KIND_ASR} / {@link ModelRow#KIND_LLM}
     * @throws ApiException 400 INVALID_MODEL：空 / 不存在或未启用 / 类型不匹配 / 裸 model 有歧义
     */
    public ModelRow require(String selector, String expectedKind) {
        String trimmed = selector == null ? "" : selector.trim();
        if (trimmed.isEmpty()) {
            throw invalid("模型标识为空");
        }
        ModelRow row = lookup(trimmed);
        if (row == null) {
            throw invalid("模型不存在或未启用：" + trimmed);
        }
        if (!expectedKind.equals(row.kind())) {
            throw invalid("模型类型不匹配：" + trimmed + " 的 kind 是 " + row.kind()
                    + "，此处只接受 " + expectedKind + " 模型");
        }
        return row;
    }

    /** 缺省 ASR：优先本地 provider，其次目录里第一条启用 asr（空目录返回 empty，由调用方报错）。 */
    public Optional<ModelRow> defaultAsr() {
        List<ModelRow> asr = byKind(ModelRow.KIND_ASR);
        return asr.stream()
                .filter(row -> ModelRow.PROVIDER_LOCAL.equals(row.provider()))
                .findFirst()
                .or(() -> asr.stream().findFirst());
    }

    private ModelRow lookup(String selector) {
        int slash = selector.indexOf('/');
        if (slash > 0 && slash < selector.length() - 1) {
            String provider = selector.substring(0, slash).trim();
            String model = selector.substring(slash + 1).trim();
            return exact(provider, model).orElse(null);
        }
        if (slash >= 0) {
            return null; // 形状非法（"/model"、"provider/"）——按不存在处理
        }
        List<ModelRow> matches = rows.stream().filter(row -> row.model().equals(selector)).toList();
        if (matches.size() > 1) {
            throw invalid("模型标识有歧义，请写成 provider/model：" + selector);
        }
        return matches.isEmpty() ? null : matches.get(0);
    }

    static ApiException invalid(String message) {
        return new ApiException(400, INVALID_MODEL, message);
    }
}
