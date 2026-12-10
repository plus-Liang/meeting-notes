package com.meetingnotes.scene;

import java.util.Locale;

/**
 * P3-C1 场景枚举：4 个可落库值（meeting / course / shortvideo / generic）。
 *
 * <p>访谈、播客按需求确认单 §2「3+2」降级：不单独成为场景，统一落 {@link #GENERIC}
 * （V20 的 scene_template 保留 interview 行，但本卡不产出该值）。
 *
 * <p>与模板名**不是**同一集合：{@code generic} 没有独立提示词模板，改判时复用默认 meeting 模板；
 * 按 scene_template 做模板路由是 P3-C2 的范围，本卡不引入。
 */
public enum Scene {

    MEETING("meeting"),
    COURSE("course"),
    SHORTVIDEO("shortvideo"),
    GENERIC("generic");

    private final String code;

    Scene(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    /** 改判重跑时使用的既有模板名：generic 走默认 meeting（C1 不新增模板）。 */
    public String template() {
        return this == GENERIC ? "meeting" : code;
    }

    /** API 入参校验：只认 4 个合法值（大小写不敏感）；null/空白/interview/未知 → null（调用方转 400）。 */
    public static Scene fromApi(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (Scene scene : values()) {
            if (scene.code.equals(normalized)) {
                return scene;
            }
        }
        return null;
    }

    /** LLM 输出解析：interview / podcast 按需求降级为 generic；未知值返回 null（调用方按分类失败处理）。 */
    public static Scene fromLlm(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("interview".equals(normalized) || "podcast".equals(normalized)) {
            return GENERIC;
        }
        return fromApi(normalized);
    }
}