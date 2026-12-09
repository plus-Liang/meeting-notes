package com.meetingnotes.usage;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 配置模型名 → model_catalog 行 的匹配规则（P1-C2，写死并可在报告里解释）。
 *
 * <p>LLM：{@code LLM_MODEL} 与 kind='llm' 行做**精确匹配**（忽略大小写）；配了 catalog 外的模型名
 * （或 LLM_MODEL 为空，例如空 Key / EXTRACTIVE）时，回退到「输入单价最低」的启用 llm 行——
 * V20 种子里即 deepseek/deepseek-flash。回退是确定性的，不随机挑。
 *
 * <p>ASR：配置是 {@code ASR_MODEL=small}，而 catalog 的本地行叫 {@code faster-whisper-small}，
 * 所以按 ①精确 → ②包含（忽略大小写）→ ③最低音频单价 三级匹配；V20 种子里 'small' 会命中
 * local/faster-whisper-small（0.01 元/小时，离线估算价）。选中行的 provider/model 原样写进 usage_record。
 */
final class CatalogMatcher {

    private CatalogMatcher() {
    }

    static CatalogRow pickLlm(List<CatalogRow> rows, String configuredModel) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        CatalogRow exact = exactMatch(rows, configuredModel);
        if (exact != null) {
            return exact;
        }
        // 输入单价最低；同价按输出单价、id 收敛，保证多实例/多次重跑选同一行。
        return rows.stream().min(Comparator
                .comparing(CatalogRow::priceInPerM, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CatalogRow::priceOutPerM, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(CatalogRow::id)).orElse(rows.get(0));
    }

    static CatalogRow pickAsr(List<CatalogRow> rows, String configuredModel) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        CatalogRow exact = exactMatch(rows, configuredModel);
        if (exact != null) {
            return exact;
        }
        String needle = normalize(configuredModel);
        if (!needle.isEmpty()) {
            CatalogRow contains = rows.stream()
                    .filter(row -> normalize(row.model()).contains(needle))
                    .min(asrPriceOrder()).orElse(null);
            if (contains != null) {
                return contains;
            }
        }
        return rows.stream().min(asrPriceOrder()).orElse(rows.get(0));
    }

    private static CatalogRow exactMatch(List<CatalogRow> rows, String configuredModel) {
        String want = normalize(configuredModel);
        if (want.isEmpty()) {
            return null;
        }
        return rows.stream().filter(row -> want.equals(normalize(row.model()))).findFirst().orElse(null);
    }

    private static Comparator<CatalogRow> asrPriceOrder() {
        return Comparator
                .comparing(CatalogRow::pricePerAudioHour, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(CatalogRow::id);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}