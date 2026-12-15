package com.meetingnotes.web;

/**
 * P3a：持久笔记集的**冻结契约常量**（字段上限 / 错误码 / 固定文案）。
 *
 * <p>API 与 Agent 会话共用同一份码与文案，避免「集合页与提问入口对同一失败给出两种说法」。
 * 三个上限写死：name 1..40、description ≤200、单次加材料 1..50；列表 limit 默认 20、上限 50。
 *
 * <p>归属口径：集合不存在 / 非本人 / 已软删一律 404 {@code COLLECTION_NOT_FOUND}（不泄露存在性）；
 * 集合存在但当前没有可用成员（全部软删或不再是 DONE）→ 409 {@code COLLECTION_EMPTY}。
 */
public final class CollectionContract {

    private CollectionContract() {
    }

    /* ---------------- 字段上限 ---------------- */

    public static final int NAME_MAX_CHARS = 40;
    public static final int DESCRIPTION_MAX_CHARS = 200;
    public static final int MAX_ITEMS_PER_REQUEST = 50;
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    /** Agent 集合提问取的成员数（集合内最近 N 条 DONE，与多选上限同口径）。 */
    public static final int AGENT_MATERIALS = 5;

    /* ---------------- 错误码与固定文案 ---------------- */

    public static final String CODE_INVALID_PARAM = "INVALID_PARAM";
    public static final String MSG_INVALID_PARAM = "请求参数不合法";

    public static final String CODE_COLLECTION_NOT_FOUND = "COLLECTION_NOT_FOUND";
    public static final String MSG_COLLECTION_NOT_FOUND = "笔记集不存在或无权访问";

    public static final String CODE_COLLECTION_EMPTY = "COLLECTION_EMPTY";
    public static final String MSG_COLLECTION_EMPTY = "这个笔记集里还没有已完成的材料";

    /** 名称非法（空 / 超过 40 字符）与描述超长都走 400 INVALID_PARAM，原因只进日志。 */
    public static String invalidNameReason() {
        return "name 必须是 1.." + NAME_MAX_CHARS + " 字符";
    }

    public static String invalidDescriptionReason() {
        return "description 最长 " + DESCRIPTION_MAX_CHARS + " 字符";
    }
}