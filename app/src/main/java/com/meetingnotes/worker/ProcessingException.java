package com.meetingnotes.worker;

/** 处理失败携带稳定错误码（task.error_code VARCHAR(64) 只放得下码，原因进 dead_letter.reason TEXT）。
 *  T4.35a 从 TranscriptionWorker 内部类提为同包独立文件（M3 行数上限），语义逐字不变。
 *  T4.115：类与构造器改 public——卡面把 AudioSlicer 放在 task 包且要求抛本异常（连带改动，回报已声明）。 */
public final class ProcessingException extends RuntimeException {

    /** 稳定错误码；T4.115 改 public——task 包的 AudioSlicerTest 断言需要读它（连带改动）。 */
    public final String code;

    public ProcessingException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
