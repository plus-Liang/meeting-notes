package com.meetingnotes.model;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * P2-C3：执行侧读取的**任务级模型选型**（{@code task.asr_model} / {@code task.llm_model} 两列）。
 *
 * <p>口径写死（与卡片一致，避免执行侧与快照各算各的）：
 * <ul>
 *   <li>{@code llm_model == null/blank} = <b>纯离线</b>：本任务不发起任何 LLM 调用，结构化直接 EXTRACTIVE、
 *       标点跳过；即使平台 Key 可用也不许调；</li>
 *   <li>{@code llm_model} 的模型名按单向下调链执行：{@code deepseek-v4-pro → deepseek-flash → EXTRACTIVE}、
 *       {@code deepseek-flash → EXTRACTIVE}；任何路径都不升档（P2 不做"失败自动升级"开关）；</li>
 *   <li>{@code asr_model == null/blank} = 沿用部署配置默认 ASR；非空时只有 {@code provider=local} 才可执行，
 *       指向云 ASR（P2 未配置）→ worker 抛 {@code MODEL_UNAVAILABLE}，不静默回退本地。</li>
 * </ul>
 *
 * <p>{@link #load(JdbcTemplate, long)} 返回 {@code null} 表示**查不到任务行**（旧调用方/单测直调）：调用方据此
 * 保持 P2-C3 之前的全局配置语义；查到行但 {@code llm_model=null} 才是卡面定义的"纯离线"。
 * 任务行在真实执行链路里必然存在，这个区分只影响不经过数据库的单元测试与历史重跑入口。
 */
public record TaskRuntimeModels(String asrModel, String llmModel) {

    /** P2 唯一可执行 ASR provider：本地 Whisper（云 ASR 未配置）。 */
    public static final String PROVIDER_LOCAL = "local";
    /** 单向下调链里的便宜档（V20 种子唯一低于 pro 的 LLM 行）。 */
    public static final String LLM_FLASH = "deepseek-flash";
    /** 单向下调链的起点档（高质量预设）。 */
    public static final String LLM_PRO = "deepseek-v4-pro";

    public static final String SELECT_TASK_MODELS = "SELECT asr_model, llm_model FROM task WHERE id = ?";

    /** 查任务级模型两列（SQL 包级可见供测试复用）；任务行不存在返回 null（调用方回退旧行为），
     *  存在但列为 null 原样保留（= 纯离线/默认 ASR）。 */
    public static TaskRuntimeModels load(JdbcTemplate jdbc, long taskId) {
        List<Map<String, Object>> rows = jdbc.queryForList(SELECT_TASK_MODELS, taskId);
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        return new TaskRuntimeModels(trimToNull(stringValue(row, "asr_model")),
                trimToNull(stringValue(row, "llm_model")));
    }

    /** 直接构造（单测 / worker 从认领行解析用），空串归一化为 null。 */
    public static TaskRuntimeModels of(String asrModel, String llmModel) {
        return new TaskRuntimeModels(trimToNull(asrModel), trimToNull(llmModel));
    }

    /**
     * 执行侧 ASR 守卫（P2-C3）：任务选型为空/本地返回 null（可执行）；指向云 ASR（P2 未配置）返回
     * 用户可读的失败原因，由 worker 映射为 {@code MODEL_UNAVAILABLE}，绝不静默回退本地。
     */
    public static String asrUnavailableReason(String selector) {
        return of(selector, null).asrLocal()
                ? null : "所选语音识别模型在当前部署不可用（仅支持本地 ASR），请改用本地模型后重试";
    }

    /** 纯离线：任务明确选了"不调用 LLM"（llm_model 列 NULL）。 */
    public boolean llmOffline() {
        return llmModel == null;
    }

    /** LLM 模型名（去掉 {@code provider/} 前缀）；纯离线为 null。 */
    public String llmModelName() {
        return bareModel(llmModel);
    }

    /** LLM provider（{@code provider/model} 的前缀）；裸模型名或纯离线为 null。 */
    public String llmProvider() {
        return provider(llmModel);
    }

    /** 每任务是否显式选了 ASR（空 = 沿用配置默认）。 */
    public boolean asrSelected() {
        return asrModel != null;
    }

    /** ASR 模型名（去掉 provider 前缀）；未选为 null。 */
    public String asrModelName() {
        return bareModel(asrModel);
    }

    /** ASR provider；裸模型名/未选为 null。 */
    public String asrProvider() {
        return provider(asrModel);
    }

    /**
     * 执行侧是否可走本地 ASR：未选（沿用默认）或 {@code provider=local} 为 true；
     * 指向其它 provider（云 ASR）为 false（P2 只有本地 ASR 落地）。
     */
    public boolean asrLocal() {
        if (!asrSelected()) {
            return true;
        }
        String provider = asrProvider();
        // 裸模型名（无 provider 前缀）按本地处理：C2 写入的永远是 provider/model，裸名只会来自历史/手工数据
        return provider == null || PROVIDER_LOCAL.equalsIgnoreCase(provider);
    }

    /**
     * 单向下调链（写死）：pro → [pro, flash]；flash → [flash]；纯离线 → []。
     * 其它模型名只尝试自身（不猜、不升档）；模型链耗尽后由调用方降级到 EXTRACTIVE。
     */
    public List<String> llmDowngradeChain() {
        if (llmOffline()) {
            return List.of();
        }
        String name = llmModelName();
        if (LLM_PRO.equalsIgnoreCase(name)) {
            return List.of(name, LLM_FLASH);
        }
        return List.of(name);
    }

    private static String bareModel(String selector) {
        if (selector == null) {
            return null;
        }
        int slash = selector.lastIndexOf('/');
        return slash >= 0 && slash < selector.length() - 1 ? selector.substring(slash + 1) : selector;
    }

    private static String provider(String selector) {
        if (selector == null) {
            return null;
        }
        int slash = selector.indexOf('/');
        return slash > 0 ? selector.substring(0, slash) : null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 列标签大小写归一（PG 小写 / H2 大写都兼容）；列不存在按 null。 */
    private static Object value(Map<String, Object> row, String key) {
        if (row.containsKey(key)) {
            return row.get(key);
        }
        return row.get(key.toUpperCase(Locale.ROOT));
    }

    private static String stringValue(Map<String, Object> row, String key) {
        Object value = value(row, key);
        return value == null ? null : value.toString();
    }
}