package com.meetingnotes.task;

import com.meetingnotes.ai.TemplatePrompts;
import com.meetingnotes.common.ApiException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P6 内容优先模板解析：显式优先（大小写不敏感）→ 默认 content；**不再按文件名自动推荐**；
 * 非法显式值 400 INVALID_PARAM、message 逐字固定（不静默回落，US-12 case 4）；
 * 重新生成只接受 5 个场景模板（content → 400）。
 */
class TemplateResolverTest {

    @Test
    void explicitValueWinsAndIsNormalized() {
        TemplateResolver.Resolution r = TemplateResolver.resolve("course");
        assertEquals("course", r.template());
        assertEquals("显式", r.source());

        TemplateResolver.Resolution podcast = TemplateResolver.resolve("  PODCAST ");
        assertEquals("podcast", podcast.template(), "trim + toLowerCase(Locale.ROOT)");
        assertEquals("显式", podcast.source());
    }

    @Test
    void explicitContentIsAccepted() {
        assertEquals(new TemplateResolver.Resolution("content", "显式"),
                TemplateResolver.resolve(" CONTENT "), "内容总结可作为创建入参");
    }

    @Test
    void noExplicitTemplateDefaultsToContent() {
        assertEquals(new TemplateResolver.Resolution("content", "默认"), TemplateResolver.resolve(null));
        assertEquals(new TemplateResolver.Resolution("content", "默认"), TemplateResolver.resolve("  "));
        // 音频/字幕/直链同一口径：不传 template 一律 content，不再按文件名猜
        assertEquals("content", TemplateResolver.resolveText(null).template());
        assertEquals("默认", TemplateResolver.resolveText(null).source());
    }

    @Test
    void filenameIsNeverConsultedBecauseResolverHasNoFilenameInput() {
        // P6 起解析入口不再接收文件名（编译期即保证不按文件名推荐）；此处用反射兜底防回潮
        for (java.lang.reflect.Method method : TemplateResolver.class.getDeclaredMethods()) {
            if (!"resolve".equals(method.getName()) && !"resolveText".equals(method.getName())) {
                continue;
            }
            assertEquals(1, method.getParameterCount(),
                    "解析方法不应再接收文件名参数：" + method.getName());
        }
    }

    @Test
    void invalidExplicitValueRejectedWith400AndExactMessage() {
        ApiException e = assertThrows(ApiException.class, () -> TemplateResolver.resolve("weekly"));
        assertEquals(400, e.getStatus());
        assertEquals("INVALID_PARAM", e.getCode());
        assertEquals(TemplatePrompts.INVALID_MESSAGE, e.getMessage(),
                "错误提示逐字固定（D-085 契约）");
        assertEquals("template 只支持 content/meeting/course/interview/podcast/shortvideo", e.getMessage());
    }

    @Test
    void restructureRejectsContentAndKeepsFiveSceneTemplates() {
        ApiException content = assertThrows(ApiException.class,
                () -> TemplateResolver.validateRestructureExplicit("content"));
        assertEquals(400, content.getStatus());
        assertEquals("INVALID_PARAM", content.getCode());
        assertEquals(TemplatePrompts.RESTRUCTURE_INVALID_MESSAGE, content.getMessage(),
                "content 只用于首次生成，重新生成 → 400");
        assertTrue(content.getMessage().startsWith("template 只支持 meeting/course/interview/podcast/shortvideo"));

        assertEquals("course", TemplateResolver.validateRestructureExplicit(" COURSE "));
        assertNull(TemplateResolver.validateRestructureExplicit("  "));
        ApiException bogus = assertThrows(ApiException.class,
                () -> TemplateResolver.validateRestructureExplicit("bogus"));
        assertEquals(TemplatePrompts.RESTRUCTURE_INVALID_MESSAGE, bogus.getMessage());
    }
}