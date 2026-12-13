package com.meetingnotes.task;

import com.meetingnotes.ai.TemplatePrompts;
import com.meetingnotes.common.ApiException;

import java.util.Locale;

/**
 * 模板解析（T3.9 → P6 内容优先）：显式指定优先 → 默认 {@code content}（内容总结）。
 *
 * <p><b>P6 内容优先（用户 2026-12-14 决定）</b>：所有新建任务（PASTE / 上传 / 直链 / 字幕 / 批量）
 * 不再按文件名关键字自动推荐模板，也不再默认 meeting；未显式传 template 一律 {@code content}。
 * 用户显式传 5 个场景模板之一仍可用（{@link TemplatePrompts#SUPPORTED}）。
 *
 * <p>解析口径：{@code trim() + toLowerCase(Locale.ROOT)}（土耳其 locale 不坏，T3.7 遗留修复同口径）。
 * 非法显式值 → 400 {@code INVALID_PARAM}，message 逐字固定（D-085），**不静默回落**（US-12 case 4）。
 * 来源（显式/默认）随结果返回，由调用方打成一行可追溯日志：{@code 模板：content（来源：默认）}。
 *
 * <p>重新生成（{@code POST /tasks/{id}/restructure}）用 {@link #validateRestructureExplicit}：
 * 只接受 5 个场景模板，{@code content} 只用于首次生成（见 {@link TemplatePrompts#RESTRUCTURE_SUPPORTED}）。
 */
public final class TemplateResolver {

    /** 解析结果：template（已规范化）+ source（显式 / 默认，日志可追溯）。 */
    public record Resolution(String template, String source) {
    }

    public static final String SOURCE_EXPLICIT = "显式";
    public static final String SOURCE_DEFAULT = "默认";

    private TemplateResolver() {
    }

    /** 校验并规范化显式值（可空/空白 → null 表示未指定）；非法 → 400 INVALID_PARAM（不静默回落）。 */
    public static String validateExplicit(String explicit) {
        if (explicit == null || explicit.isBlank()) {
            return null;
        }
        String normalized = explicit.trim().toLowerCase(Locale.ROOT);
        if (!TemplatePrompts.SUPPORTED.contains(normalized)) {
            throw new ApiException(400, "INVALID_PARAM", TemplatePrompts.INVALID_MESSAGE);
        }
        return normalized;
    }

    /**
     * 重新生成接口的模板校验：只接受 5 个场景模板（{@code content} 只作首次默认）。
     * 空白 → null（controller 报「必填」）；非法/ content → 400，message 逐字固定（D-085 同口径）。
     */
    public static String validateRestructureExplicit(String explicit) {
        if (explicit == null || explicit.isBlank()) {
            return null;
        }
        String normalized = explicit.trim().toLowerCase(Locale.ROOT);
        if (!TemplatePrompts.RESTRUCTURE_SUPPORTED.contains(normalized)) {
            throw new ApiException(400, "INVALID_PARAM", TemplatePrompts.RESTRUCTURE_INVALID_MESSAGE);
        }
        return normalized;
    }

    /** 新建任务：显式优先 → 默认 content。**不做**文件名自动推荐（P6 内容优先）。 */
    public static Resolution resolve(String explicit) {
        String normalized = validateExplicit(explicit);
        if (normalized != null) {
            return new Resolution(normalized, SOURCE_EXPLICIT);
        }
        return new Resolution(TemplatePrompts.DEFAULT_TEMPLATE, SOURCE_DEFAULT);
    }

    /** 文本 PASTE / 字幕入口（与音频同一口径：显式值否则 content，不做文件名推荐）。 */
    public static Resolution resolveText(String explicit) {
        return resolve(explicit);
    }
}
