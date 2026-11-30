package com.meetingnotes.worker;

import com.meetingnotes.asr.AsrClient;
import com.meetingnotes.asr.AsrResponseParser;
import com.meetingnotes.task.AudioSlicer;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * T4.99/C5：转写步骤独立组件——拿任务行里的语言调 ASR，并在**这一处**把 ASR 异常包装成
 * {@link ProcessingException}("ASR_ERROR")。抽出的原因：TranscriptionWorker 已顶满 M-3 的 300 行
 * 上限，任何新增必须挪出去；同时把「用户可见失败原因」的脱敏收敛到单点（见下）。
 *
 * <p>脱敏纪律（T4.99/C6）：{@code dead_letter.reason} 是给用户看的，**不得**出现内部地址、
 * 容器名、异常类名或 {@code e.getMessage()} 原文——所以这里只给一句完整人话，异常链（cause）
 * 原样保留：worker 的 {@code log.error("处理异常", e)} 仍输出完整堆栈，排障能力不丢。
 *
 * <p>T4.115/C3：长音频多片转写 {@link #transcribeAll}——先经 {@link AudioSlicer} 切片，
 * 逐片顺序调 ASR（不并行），segments 按 offset 平移回原时间轴、文本用 "\n" 连接；
 * 每完成一片回调 {@code onSliceDone}（worker 落进度）。切片数 == 1 时**直接走原
 * {@link #transcribe}**——单片段路径一行行为都不变（A 场景逐字回归的锚）。
 */
@Component
public class TaskTranscriber {

    /** ASR 不可用时给用户的人话（逐字，Lead 验收 A6 会比对 dead_letter.reason）。 */
    static final String ASR_FAILURE_MESSAGE = "语音识别服务调用失败，请检查 ASR 服务是否正常（详见服务端日志）";

    private final AsrClient asrClient;
    private final AudioSlicer audioSlicer;

    public TaskTranscriber(AsrClient asrClient, AudioSlicer audioSlicer) {
        this.asrClient = asrClient;
        this.audioSlicer = audioSlicer;
    }

    /** 转写结果：text 拼接全文 + segments（可能为 null）。 */
    public record Result(String text, List<AsrResponseParser.Segment> segments) {
    }

    /**
     * 调 ASR 转写一个 16k 单声道 wav。
     *
     * @param language 任务级语言（worker 从 task.language 带出，''=NULL=部署级默认；auto=自动检测），
     *                 透传 {@link AsrClient#transcribe(Path, String)}
     * @throws ProcessingException code=ASR_ERROR（message 为脱敏人话，cause 保留原异常）
     */
    public Result transcribe(String language, Path wav) {
        try {
            AsrClient.Transcription result = asrClient.transcribe(wav, normalize(language));
            return new Result(result.text(), result.segments());
        } catch (RuntimeException e) {
            throw new ProcessingException("ASR_ERROR", ASR_FAILURE_MESSAGE, e);
        }
    }

    /**
     * T4.115/C3：多片转写入口。切片（含单片段例外）→ 逐片顺序调 ASR → 合并。
     *
     * @param onSliceDone 每完成一片回调（参数 1 = 已完成片数从 1 起，参数 2 = 总片数）；worker 用它落进度。
     *                    卡面原写 IntConsumer，但 C4 的进度 SQL 需要同时写 slice_done 与 slice_total，
     *                    单参回调拿不到总数——改 BiConsumer（偏差已在回报 §5 声明）
     * @throws ProcessingException 任一片失败 → ASR_ERROR（脱敏人话 + cause 保留）；切片失败由
     *                              AudioSlicer 抛 PROCESSING_ERROR
     */
    public Result transcribeAll(String language, Path wav, Path workDir, int sliceSec, int snapWindowSec,
                                BiConsumer<Integer, Integer> onSliceDone) throws Exception {
        List<AudioSlicer.Slice> slices = audioSlicer.slice(wav, workDir, sliceSec, snapWindowSec);
        if (slices.size() <= 1) {
            return transcribe(language, wav); // 单片段：原路径原参数，一行行为都不许变
        }
        StringBuilder text = new StringBuilder();
        List<AsrResponseParser.Segment> segments = new ArrayList<>();
        for (int i = 0; i < slices.size(); i++) {
            AudioSlicer.Slice slice = slices.get(i);
            AsrClient.Transcription part;
            try {
                part = asrClient.transcribe(slice.file(), normalize(language));
            } catch (RuntimeException e) {
                throw new ProcessingException("ASR_ERROR", ASR_FAILURE_MESSAGE, e);
            }
            if (part.text() != null && !part.text().isBlank()) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append(part.text());
            }
            if (part.segments() != null) {
                for (AsrResponseParser.Segment s : part.segments()) {
                    segments.add(new AsrResponseParser.Segment(
                            s.start() + slice.offsetSec(), s.end() + slice.offsetSec(), s.text()));
                }
            }
            onSliceDone.accept(i + 1, slices.size());
        }
        return new Result(text.toString(), segments.isEmpty() ? null : segments);
    }

    /** ''（COALESCE 占位）/空白 → null（不加 language 字段，走部署级默认）；其余原样透传。 */
    private static String normalize(String language) {
        if (language == null || language.isBlank()) {
            return null;
        }
        return language;
    }
}
