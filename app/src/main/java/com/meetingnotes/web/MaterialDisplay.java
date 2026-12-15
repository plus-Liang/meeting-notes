package com.meetingnotes.web;

/**
 * 材料展示字段（与 {@link AgentMaterialsController} 同口径，只读；从 {@link CollectionStore} 拆出）。
 *
 * <p>title 兜底顺序：display_name → ai_title → source_uri 文件名 → {@code "材料 #id"}；
 * summary 截断到 {@link AgentMaterialsController#SUMMARY_CHARS} 字符。
 */
final class MaterialDisplay {

    private MaterialDisplay() {
    }

    static String title(String displayName, String aiTitle, String sourceUri, long id) {
        String value = firstText(displayName, aiTitle, fileName(sourceUri));
        return value != null ? value : "材料 #" + id;
    }

    private static String fileName(String sourceUri) {
        if (sourceUri == null || sourceUri.isBlank()) {
            return null;
        }
        int slash = sourceUri.lastIndexOf('/');
        String name = slash >= 0 ? sourceUri.substring(slash + 1) : sourceUri;
        return name.isBlank() ? null : name;
    }

    private static String firstText(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }

    static String clip(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= AgentMaterialsController.SUMMARY_CHARS
                ? trimmed : trimmed.substring(0, AgentMaterialsController.SUMMARY_CHARS);
    }
}
