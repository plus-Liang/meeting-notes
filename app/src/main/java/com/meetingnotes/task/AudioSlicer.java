package com.meetingnotes.task;

import com.meetingnotes.worker.ProcessingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * T4.115/C2：长音频在静音处切片。两步走——先 {@code silencedetect} 扫全段静音，再把理想等分切点
 * 向附近静音中点吸附；窗口内没有静音就用理想点硬切（等分兜底）。单片段（总长 ≤ sliceSec）
 * 不做静音扫描直接原样返回——切片是长会议专属路径，30 秒素材在 A 场景要逐字回归。
 *
 * <p>静音口径：低于 -35dB 且持续 0.8s 视为静音（常量即契约，语音会议口径；容器内 ffmpeg 8.0.1 实测支持）。
 * 解析健壮性：stderr 格式不符/无静音 → 空列表，不抛异常。ffmpeg 失败 → {@link ProcessingException}
 * ("PROCESSING_ERROR")（cause 只进日志，人话给用户）；进程纪律沿用 MonoWavExtractor 范本。
 */
@Component
public class AudioSlicer {

    private static final Logger log = LoggerFactory.getLogger(AudioSlicer.class);
    /** 静音阈值：低于 -35dB 且持续 0.8 秒视为静音（语音会议口径；固定值，不配置化）。 */
    static final String SILENCE_FILTER = "silencedetect=noise=-35dB:d=0.8";
    private static final Pattern START = Pattern.compile("silence_start\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern END = Pattern.compile("silence_end\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final int FALLBACK_SLICE_SEC = 1800, FALLBACK_SNAP_SEC = 60;
    /** 片长上限（秒）：60×60 = 1 小时——防误配把单片切到 ASR 每片预算之外（门禁 M4b 禁超时预算字面量）。 */
    private static final int MAX_SLICE_SEC = 60 * 60;
    /** 相邻切点最小间隔参与值：max(30, sliceSec/4)——两刀过近的片没有转写价值。 */
    private static final int MIN_GAP_FLOOR_SEC = 30;

    private final String ffmpegBin;
    private final String ffprobeBin;
    private final long timeoutSec;

    public AudioSlicer(@Value("${app.media.ffmpeg-bin:ffmpeg}") String ffmpegBin,
                       @Value("${app.media.ffprobe-bin:ffprobe}") String ffprobeBin,
                       @Value("${app.media.ffmpeg-timeout-sec:600}") long timeoutSec) {
        this.ffmpegBin = ffmpegBin; this.ffprobeBin = ffprobeBin; this.timeoutSec = timeoutSec;
    }

    /** 一片：文件 + 在原音频里的起点/时长（秒，吸附后各片不再等长，精确到毫秒）。 */
    public record Slice(Path file, double offsetSec, double lengthSec) { }

    /** 误配护栏：sliceSec ≤0 或超 1 小时上限 → WARN 回退 30 分钟片；snap <0 → 回退 60。 */
    static int normalizeSliceSec(int v) {
        if (v <= 0 || v > MAX_SLICE_SEC) { log.warn("ASR_SLICE_SEC={} 超出 (0,{}]，回退 {}", v, MAX_SLICE_SEC, FALLBACK_SLICE_SEC); return FALLBACK_SLICE_SEC; }
        return v;
    }

    static int normalizeSnapSec(int v) {
        if (v < 0) { log.warn("ASR_SLICE_SNAP_SEC={} 为负，回退 {}", v, FALLBACK_SNAP_SEC); return FALLBACK_SNAP_SEC; }
        return v;
    }

    public List<Slice> slice(Path wav, Path outDir, int sliceSec, int snapWindowSec) throws Exception {
        int slice = normalizeSliceSec(sliceSec);
        int snap = normalizeSnapSec(snapWindowSec);
        double total = probeDuration(wav);
        if (total <= slice) {
            return List.of(new Slice(wav, 0.0, total)); // 单片段例外：不扫描不落盘
        }
        List<double[]> silences = detectSilences(wav, total);
        List<Double> cuts = planCuts(total, slice, snap, silences);
        List<Slice> slices = new ArrayList<>();
        double prev = 0.0;
        for (int i = 0; i < cuts.size(); i++) {
            slices.add(writeSlice(wav, outDir, i, prev, cuts.get(i)));
            prev = cuts.get(i);
        }
        slices.add(writeSlice(wav, outDir, cuts.size(), prev, total));
        return slices;
    }

    /** ffprobe 取总时长（秒）。探测失败视为媒体不可切片，抛 PROCESSING_ERROR。 */
    private double probeDuration(Path wav) throws Exception {
        ProcResult r = run(List.of(ffprobeBin, "-v", "error", "-show_entries", "format=duration",
                "-of", "default=nw=1:nk=1", wav.toAbsolutePath().toString()));
        try {
            if (r.exitCode() != 0) { throw new IllegalStateException("ffprobe exit=" + r.exitCode()); }
            return Double.parseDouble(r.stdout().trim());
        } catch (RuntimeException e) {
            throw new ProcessingException("PROCESSING_ERROR", "音频切分失败，请重试或更换文件", e);
        }
    }

    /** 静音扫描（一次覆盖整段）：解析 stderr 的 silence_start/silence_end 对；无静音或格式不符 → 空列表。 */
    private List<double[]> detectSilences(Path wav, double total) throws Exception {
        ProcResult r = run(List.of(ffmpegBin, "-hide_banner", "-nostats", "-i", wav.toAbsolutePath().toString(),
                "-af", SILENCE_FILTER, "-f", "null", "-"));
        List<double[]> out = new ArrayList<>();
        Double openStart = null;
        for (String line : r.stderr().split("\\r?\\n")) {
            Matcher s = START.matcher(line);
            if (s.find()) { openStart = Double.parseDouble(s.group(1)); continue; }
            Matcher e = END.matcher(line);
            if (e.find() && openStart != null) { out.add(new double[] { openStart, Double.parseDouble(e.group(1)) }); openStart = null; }
        }
        if (openStart != null) {
            out.add(new double[] { openStart, total }); // 静音持续到结尾没等到 end：按 EOF 收口
        }
        return out;
    }

    /** 理想切点 k×sliceSec 逐个吸附 ±snap 内最近的静音中点；吸附点破坏单调或最小间隔 → 放弃吸附用理想点。 */
    static List<Double> planCuts(double total, int sliceSec, int snapWindowSec, List<double[]> silences) {
        double minGap = Math.max(MIN_GAP_FLOOR_SEC, sliceSec / 4.0);
        List<Double> cuts = new ArrayList<>();
        for (double ideal = sliceSec; ideal < total; ideal += sliceSec) {
            double picked = ideal, bestDist = Double.MAX_VALUE;
            for (double[] s : silences) {
                double mid = (s[0] + s[1]) / 2.0, dist = Math.abs(mid - ideal);
                if (dist <= snapWindowSec && dist < bestDist) { bestDist = dist; picked = mid; }
            }
            double prev = cuts.isEmpty() ? 0.0 : cuts.get(cuts.size() - 1);
            if (picked <= prev + minGap || picked >= total - minGap) {
                picked = ideal; // 吸附点过密/贴尾：放弃吸附（理想点天然满足等分间隔）
            }
            if (picked > prev + minGap && picked < total) {
                cuts.add(picked);
            }
        }
        return cuts;
    }

    /** 落盘一片：-ss/-t 前置（输入侧快 seek），PCM wav -c copy 无损。失败 → PROCESSING_ERROR。 */
    private Slice writeSlice(Path wav, Path outDir, int index, double start, double end) throws Exception {
        Files.createDirectories(outDir);
        double len = end - start;
        Path out = outDir.resolve(String.format("slice-%03d.wav", index));
        ProcResult r = run(List.of(ffmpegBin, "-y", "-ss", fmt(start), "-t", fmt(len),
                "-i", wav.toAbsolutePath().toString(), "-c", "copy", out.toAbsolutePath().toString()));
        if (r.exitCode() != 0) {
            log.error("切片 {} 落盘失败（exit={}，stderr 尾部：{}）", index, r.exitCode(), tail(r.stderr()));
            throw new ProcessingException("PROCESSING_ERROR", "音频切分失败，请重试或更换文件", null);
        }
        return new Slice(out, round3(start), round3(len));
    }

    /** 进程运行范本（MonoWavExtractor 同款纪律）：旁路排空双流 + waitFor 预算 + 超时强杀。 */
    private ProcResult run(List<String> args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(false).start();
        StringBuilder out = new StringBuilder(), err = new StringBuilder();
        Thread tOut = drain(p.getInputStream(), out), tErr = drain(p.getErrorStream(), err);
        boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
        }
        tOut.join(2000);
        tErr.join(2000);
        if (!finished) {
            throw new ProcessingException("PROCESSING_ERROR", "音频切分失败，请重试或更换文件", null);
        }
        return new ProcResult(p.exitValue(), out.toString(), err.toString());
    }

    private Thread drain(InputStream in, StringBuilder sink) {
        Thread t = new Thread(() -> {
            try (InputStream is = in) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) {
                    sink.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // 进程终止时流关闭，属正常路径
            }
        }, "slicer-drain");
        t.setDaemon(true); t.start(); return t;
    }

    private record ProcResult(int exitCode, String stdout, String stderr) { }

    private static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }

    private static String fmt(double v) { return Double.toString(round3(v)); }

    private static String tail(String s) { return s.length() <= 300 ? s : s.substring(s.length() - 300); }
}
