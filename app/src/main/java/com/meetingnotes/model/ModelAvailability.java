package com.meetingnotes.model;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 可用性判定（P2-C1 写死口径）：
 *
 * <ul>
 *   <li><b>llm</b>：只有平台 Key 三件套齐全（{@code app.llm.enabled=true}，由
 *       {@code LlmModelSwitchEnvironmentPostProcessor} 在启动早期算好）才可用，
 *       否则不可用 + 原因「{@value #LLM_NOT_CONFIGURED}」；</li>
 *   <li><b>asr</b>：{@code provider=local} 恒可用（本地 Whisper，不依赖 Key）；其它（云 ASR）
 *       只有显式开启 {@code app.asr.cloud.enabled=true} 才可用，否则不可用 + 原因
 *       「{@value #CLOUD_ASR_NOT_CONFIGURED}」。该键默认 false（P2 只有本地 ASR 落地），
 *       本卡不改 application.yml，只按 Spring 宽松绑定从环境变量
 *       {@code APP_ASR_CLOUD_ENABLED} 读取。</li>
 * </ul>
 *
 * <p>注意：可用性是**目录展示与预估拦截**的依据（不可用 → 预估 400 MODEL_UNAVAILABLE），
 * 与实际调用是否成功无关（后者由 P2-C3 的执行侧兜底）。
 */
@Component
public class ModelAvailability {

    /** 目录里展示的不可用原因（逐字，P2-C2 前端按它置灰 + 引导去填 Key）。 */
    static final String LLM_NOT_CONFIGURED = "未配置平台 LLM Key";
    static final String CLOUD_ASR_NOT_CONFIGURED = "未配置云端 ASR";

    private final boolean llmEnabled;
    private final boolean cloudAsrEnabled;

    public ModelAvailability(@Value("${app.llm.enabled:false}") boolean llmEnabled,
                             @Value("${app.asr.cloud.enabled:false}") boolean cloudAsrEnabled) {
        this.llmEnabled = llmEnabled;
        this.cloudAsrEnabled = cloudAsrEnabled;
    }

    /** 不可用原因；可用返回 null（响应里的 unavailableReason 就是这个值）。 */
    public String reasonOf(ModelRow row) {
        if (ModelRow.KIND_LLM.equals(row.kind())) {
            return llmEnabled ? null : LLM_NOT_CONFIGURED;
        }
        if (ModelRow.KIND_ASR.equals(row.kind())) {
            if (ModelRow.PROVIDER_LOCAL.equals(row.provider())) {
                return null;
            }
            return cloudAsrEnabled ? null : CLOUD_ASR_NOT_CONFIGURED;
        }
        return "不支持的模型类型：" + row.kind();
    }

    public boolean isAvailable(ModelRow row) {
        return reasonOf(row) == null;
    }

    public boolean llmEnabled() {
        return llmEnabled;
    }

    public boolean cloudAsrEnabled() {
        return cloudAsrEnabled;
    }
}
