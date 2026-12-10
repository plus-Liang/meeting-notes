package com.meetingnotes.key;

import com.meetingnotes.common.ApiException;

/**
 * P4-C3b：用户自带 Key 在**执行期**不可用（调用失败 401/403/5xx/超时，或密文解不开）。
 *
 * <p>语义写死：**绝不静默回退平台 Key**（那会把平台的钱记到用户头上），任务按固定错误码
 * {@link #CODE} 失败，可走既有重试/死信语义。message 是固定文案——不含 Key、不含 cipher、
 * 不挂 cause（K-63：日志/异常/响应三处都不许出现密钥材料）。
 *
 * <p>继承 {@link ApiException} 是有意为之：异步路径由 worker 的 markFailure 映射成
 * {@code error_code=BYOK_UNAVAILABLE}；同步重跑入口（改模板/改判）则由既有 ApiExceptionHandler
 * 输出 **503 + 固定文案**，不会冒泡成 500、也不会带 cause 出站（D-292 口径）。
 */
public class ByokUnavailableException extends ApiException {

    /** 任务失败错误码（worker 写 error_code；同步入口也是这个 code）。 */
    public static final String CODE = "BYOK_UNAVAILABLE";

    /** 用户可见固定文案（只说明该做什么，不回显任何密钥信息）。 */
    public static final String MESSAGE = "自带 Key 不可用：请到「设置 → 我的密钥」重新校验 Key 后重试";

    public ByokUnavailableException() {
        super(503, CODE, MESSAGE);
    }
}
