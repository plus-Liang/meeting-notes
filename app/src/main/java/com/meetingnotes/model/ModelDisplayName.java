package com.meetingnotes.model;

/**
 * 模型展示名（P2-C1）。
 *
 * <p>model_catalog 没有 display_name 列（V20 未建，本卡不改迁移），所以展示名按
 * kind/provider 规则派生，**不读单价、不缓存**：
 * <ul>
 *   <li>llm：直接用 model 名（与需求确认单 §4.2 的 {@code deepseek-flash} / {@code deepseek-v4-pro} 一致）；</li>
 *   <li>asr 本地行：{@code 本地 <model 原名>}（不做连字符猜测，model 名保持与目录一致）；</li>
 *   <li>asr 云行：{@code <provider 品牌名> ASR}。</li>
 * </ul>
 * 目录将来加行时这里不需要改代码（未知 provider 走首字母大写兜底）。
 */
public final class ModelDisplayName {

    static final String LOCAL_BRAND = "本地";

    private ModelDisplayName() {
    }

    public static String of(ModelRow row) {
        if (ModelRow.KIND_LLM.equals(row.kind())) {
            return row.model();
        }
        if (ModelRow.KIND_ASR.equals(row.kind())) {
            if (ModelRow.PROVIDER_LOCAL.equals(row.provider())) {
                return LOCAL_BRAND + " " + row.model();
            }
            return brand(row.provider()) + " ASR";
        }
        return row.model();
    }

    /** provider 标识 → 展示品牌名；未知 provider 首字母大写，避免出现 "deepseek ASR" 这种半中半英。 */
    static String brand(String provider) {
        if ("deepseek".equals(provider)) {
            return "DeepSeek";
        }
        if (provider == null || provider.isEmpty()) {
            return provider == null ? "" : provider;
        }
        return Character.toUpperCase(provider.charAt(0)) + provider.substring(1);
    }
}
