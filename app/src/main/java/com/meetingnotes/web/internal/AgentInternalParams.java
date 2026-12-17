package com.meetingnotes.web.internal;

import com.meetingnotes.common.ApiException;
import com.meetingnotes.scene.Scene;

import java.util.regex.Pattern;

/**
 * 内网 Agent 接口的**入参解析**（从 {@link AgentAuthFilter} 拆出：过滤器只保留鉴权与分发）。
 *
 * <p>所有非法输入一律 400 {@code INVALID_PARAM}，文案只说规则、不回显用户输入；
 * 数字 id 用 {@code ≤19 位数字} 形状先挡，避免 {@link NumberFormatException} 冒泡成 500。
 */
final class AgentInternalParams {

    static final String CODE_INVALID_PARAM = "INVALID_PARAM";

    /** 数字 ID 形状：≤19 位（Long.MAX 是 19 位；19 位超上界由 parseLong 兜住 → 400，K-76）。 */
    private static final Pattern ID_DIGITS = Pattern.compile("^\\d{1,19}$");

    private AgentInternalParams() {
    }

    static long parseUserId(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new ApiException(400, CODE_INVALID_PARAM, "缺少 X-User-Id");
        }
        return parseId(raw, "X-User-Id");
    }

    /** 纯数字且 ≤19 位才解析；0/超长/非数字 → 400（绝不让 NumberFormatException 冒泡成 500）。 */
    static long parseId(String raw, String name) {
        if (raw == null || !ID_DIGITS.matcher(raw).matches()) {
            throw new ApiException(400, CODE_INVALID_PARAM, name + " 必须是正整数");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new ApiException(400, CODE_INVALID_PARAM, name + " 必须是正整数");
        }
    }

    /** limit 缺省 5；只接受 1..5 的整数，其余（0/6/负数/非数字/超长）→ 400。 */
    static int parseSiblingsLimit(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentInternalController.DEFAULT_SIBLINGS_LIMIT;
        }
        if (!raw.matches("\\d{1,9}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..5 的整数");
        }
        int limit = Integer.parseInt(raw);
        if (limit < 1 || limit > AgentInternalController.DEFAULT_SIBLINGS_LIMIT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..5 的整数");
        }
        return limit;
    }

    /** materials：scene 缺省/空白 = 全部；否则只认 4 个场景（大小写不敏感），非法 → 400。 */
    static String parseMaterialsScene(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Scene scene = Scene.fromApi(raw);
        if (scene == null) {
            throw new ApiException(400, CODE_INVALID_PARAM, "scene 只支持 meeting/course/shortvideo/generic");
        }
        return scene.code();
    }

    /** materials：limit 缺省 20；只接受 1..100 的整数，其余 → 400。 */
    static int parseMaterialsLimit(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentInternalController.DEFAULT_MATERIALS_LIMIT;
        }
        if (!raw.matches("\\d{1,3}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..100 的整数");
        }
        int limit = Integer.parseInt(raw);
        if (limit < 1 || limit > AgentInternalController.MAX_MATERIALS_LIMIT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..100 的整数");
        }
        return limit;
    }

    /** D-370 segments：from 缺省 1；只接受 1..100000，其余 → 400。 */
    static int parseSliceFrom(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 1;
        }
        if (!raw.matches("\\d{1,6}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "from 必须是 1..100000 的整数");
        }
        int from = Integer.parseInt(raw);
        if (from < 1 || from > 100000) {
            throw new ApiException(400, CODE_INVALID_PARAM, "from 必须是 1..100000 的整数");
        }
        return from;
    }

    /** D-370 segments：count 缺省 20；只接受 1..20，其余 → 400。 */
    static int parseSliceCount(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentInternalController.DEFAULT_SLICE_COUNT;
        }
        if (!raw.matches("\\d{1,3}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "count 必须是 1..20 的整数");
        }
        int count = Integer.parseInt(raw);
        if (count < 1 || count > AgentInternalController.MAX_SLICE_COUNT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "count 必须是 1..20 的整数");
        }
        return count;
    }

    /** D-382 recent materials：offset 缺省 0；只接受 0..1000000，其余 → 400。 */
    static int parseRecentOffset(String raw) {
        if (raw == null || raw.isEmpty()) {
            return 0;
        }
        if (!raw.matches("\\d{1,7}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "offset 必须是 0..1000000 的整数");
        }
        int offset = Integer.parseInt(raw);
        if (offset < 0 || offset > 1_000_000) {
            throw new ApiException(400, CODE_INVALID_PARAM, "offset 必须是 0..1000000 的整数");
        }
        return offset;
    }

    /** P3b recent：q 去空白；空 → 不过滤；超过 100 字符 → 400（与公开弹窗同口径）。 */
    static String parseRecentQ(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > AgentRecentMaterialsController.Q_MAX_CHARS) {
            throw new ApiException(400, CODE_INVALID_PARAM, "q 最长 100 字符");
        }
        return trimmed;
    }

    /** P3b recent：limit 缺省 50；只接受 1..50 的整数，其余 → 400。 */
    static int parseRecentLimit(String raw) {
        if (raw == null || raw.isEmpty()) {
            return AgentRecentMaterialsController.DEFAULT_LIMIT;
        }
        if (!raw.matches("\\d{1,2}")) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..50 的整数");
        }
        int limit = Integer.parseInt(raw);
        if (limit < 1 || limit > AgentRecentMaterialsController.MAX_LIMIT) {
            throw new ApiException(400, CODE_INVALID_PARAM, "limit 必须是 1..50 的整数");
        }
        return limit;
    }
}
