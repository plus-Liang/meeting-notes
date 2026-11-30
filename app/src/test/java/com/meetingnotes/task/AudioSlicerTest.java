package com.meetingnotes.task;

import com.meetingnotes.worker.ProcessingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * T4.115/C2：切片器单测（跨平台假 ffmpeg/ffprobe 脚本，Windows 用 .bat、POSIX 用 .sh——
 * 范式同 MonoWavExtractorTest；单测不依赖容器内真 ffmpeg，真切片由隔离栈 B 场景对账）。
 * 卡面用例：单片段不触发静音扫描 / 无静音硬切 3 片 offsets 0/120/240 / 静音（118–121s）吸附 /
 * 两刀过近放弃吸附（纯函数直测）/ ffmpeg 非 0 → PROCESSING_ERROR；另加护栏与探测失败两条。
 */
class AudioSlicerTest {

    private static final boolean WINDOWS =
            System.getProperty("os.name").toLowerCase().contains("win");

    @TempDir
    Path tmp;

    /** 写假脚本（bat/sh 分平台各自只写自己的语法），返回 [ffmpegPath, ffprobePath]。 */
    private Path[] scripts(String duration, String batBody, String posixBody) throws Exception {
        Path ff = tmp.resolve("fake-ffmpeg." + (WINDOWS ? "bat" : "sh"));
        Path fp = tmp.resolve("fake-ffprobe." + (WINDOWS ? "bat" : "sh"));
        if (WINDOWS) {
            Files.writeString(ff, "@echo off\r\n" + batBody.replace("\n", "\r\n") + "\r\n");
            Files.writeString(fp, "@echo off\r\necho " + duration + "\r\n");
        } else {
            Files.writeString(ff, "#!/bin/sh\n" + posixBody + "\n");
            Files.setPosixFilePermissions(ff, PosixFilePermissions.fromString("rwxr-xr-x"));
            Files.writeString(fp, "#!/bin/sh\necho " + duration + "\n");
            Files.setPosixFilePermissions(fp, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        return new Path[] { ff, fp };
    }

    private AudioSlicer slicer(Path[] bins) {
        return new AudioSlicer(bins[0].toString(), bins[1].toString(), 30);
    }

    private Path wav() throws Exception {
        Path wav = tmp.resolve("in.wav");
        Files.writeString(wav, "x");
        return wav;
    }

    /** 单片段（总长 ≤ sliceSec）→ 不做静音扫描、不落盘：原 wav 原样返回（A 场景逐字回归的锚）。
     *  ffmpeg 一被调用就 exit 7——切片器若真跑了扫描/落盘，这里会炸。 */
    @Test
    void singleSliceSkipsSilenceScanAndReturnsOriginalWav() throws Exception {
        Path[] bins = scripts("30", "exit /b 7", "exit 7");
        Path wav = wav();

        List<AudioSlicer.Slice> slices = slicer(bins).slice(wav, tmp.resolve("out"), 1800, 60);

        assertEquals(1, slices.size());
        assertEquals(wav, slices.get(0).file(), "单片段返回原文件，不是切片副本");
        assertEquals(0.0, slices.get(0).offsetSec(), 1e-9);
        assertEquals(30.0, slices.get(0).lengthSec(), 1e-9);
        assertFalse(Files.exists(tmp.resolve("out")), "单片段不得创建输出目录");
    }

    /** 无静音（stderr 无 silence 行）→ 按理想点硬切：360s / 片长 120 → 三片 offsets 0/120/240。 */
    @Test
    void noSilenceHardCutsAtIdealPoints() throws Exception {
        Path[] bins = scripts("360.0", "exit /b 0", "exit 0");

        List<AudioSlicer.Slice> slices = slicer(bins).slice(wav(), tmp.resolve("out"), 120, 60);

        assertEquals(3, slices.size());
        assertEquals(0.0, slices.get(0).offsetSec(), 1e-9);
        assertEquals(120.0, slices.get(1).offsetSec(), 1e-9);
        assertEquals(240.0, slices.get(2).offsetSec(), 1e-9);
        assertEquals(120.0, slices.get(2).lengthSec(), 1e-9);
        assertTrue(slices.get(0).file().getFileName().toString().startsWith("slice-"));
    }

    /** 有静音（118–121s，中点 119.5）→ 第 2 片起点吸附到静音中点，不再用理想点 120。 */
    @Test
    void silenceWindowSnapsCutToMidpoint() throws Exception {
        String bat = "echo silence_start: 118.0 1>&2\r\necho silence_end: 121.0 1>&2\r\nexit /b 0";
        String sh = "echo \"silence_start: 118.0\" >&2\necho \"silence_end: 121.0\" >&2\nexit 0";
        Path[] bins = scripts("360.0", bat, sh);

        List<AudioSlicer.Slice> slices = slicer(bins).slice(wav(), tmp.resolve("out"), 120, 60);

        assertEquals(3, slices.size());
        assertEquals(119.5, slices.get(1).offsetSec(), 1e-6, "切点吸附到静音中点 119.5");
        assertEquals(119.5, slices.get(0).lengthSec(), 1e-6, "第 1 片长度 = 实际切点 119.5");
        assertEquals(120.5, slices.get(1).lengthSec(), 1e-6, "第 2 片长度 = 240-119.5（吸附后各片不再等长）");
        assertEquals(240.0, slices.get(2).offsetSec(), 1e-6, "无其它静音的第 3 片仍用理想点");
    }

    /** 两刀过近（吸附点间隔 < max(30, sliceSec/4)）→ 放弃吸附用理想点（纯函数直测，不跑进程）。 */
    @Test
    void tooCloseSnappedCutsFallBackToIdeal() {
        // 理想切点 120/240；两个静音中点 178 与 184 都在 ±60 窗口内，但 184-178=6 < 30 → 第 2 刀放弃吸附
        List<double[]> silences = List.of(new double[] { 176.0, 180.0 }, new double[] { 182.0, 186.0 });

        List<Double> cuts = AudioSlicer.planCuts(360.0, 120, 60, silences);

        assertEquals(2, cuts.size());
        assertEquals(178.0, cuts.get(0), 1e-9, "第 1 刀正常吸附");
        assertEquals(240.0, cuts.get(1), 1e-9, "第 2 刀吸附点过近 → 放弃吸附用理想点 240");
    }

    /** ffmpeg 落盘（-y 分支）非 0 退出 → PROCESSING_ERROR（人话逐字）。
     *  注意 %~1/$1：ProcessBuilder 参数列表从程序名后起算（%1 = 第一个参数）。 */
    @Test
    void ffmpegNonZeroExitBecomesProcessingError() throws Exception {
        Path[] bins = scripts("360.0",
                "if \"%~1\"==\"-y\" exit /b 3\r\nexit /b 0",
                "if [ \"$1\" = \"-y\" ]; then exit 3; fi\nexit 0");

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> slicer(bins).slice(wav(), tmp.resolve("out"), 120, 60));

        assertEquals("PROCESSING_ERROR", e.code);
        assertEquals("音频切分失败，请重试或更换文件", e.getMessage());
    }

    /** ffprobe 失败 → 同样 PROCESSING_ERROR（探测是切片第一步）。 */
    @Test
    void probeFailureBecomesProcessingError() throws Exception {
        Path[] bins = scripts("", "exit /b 0", "exit 0");
        Path fp = bins[1];
        if (WINDOWS) {
            Files.writeString(fp, "@echo off\r\nexit /b 1\r\n");
        } else {
            Files.writeString(fp, "#!/bin/sh\nexit 1\n");
        }

        ProcessingException e = assertThrows(ProcessingException.class,
                () -> slicer(bins).slice(wav(), tmp.resolve("out"), 120, 60));

        assertEquals("PROCESSING_ERROR", e.code);
    }

    /** 误配护栏：sliceSec ≤0 或 >3600 → 回退 1800（30s 素材单片段；若回退失效，≤0 会走扫描路径 → ffmpeg exit 7 炸）。 */
    @Test
    void misconfiguredSliceSecFallsBackTo1800() throws Exception {
        Path[] bins = scripts("30", "exit /b 7", "exit 7");
        Path wav = wav();

        assertEquals(1, slicer(bins).slice(wav, tmp.resolve("o1"), 0, 60).size(), "sliceSec=0 回退 1800 → 单片段");
        assertEquals(1, slicer(bins).slice(wav, tmp.resolve("o2"), -5, 60).size(), "sliceSec=-5 回退 1800 → 单片段");
        assertEquals(1, slicer(bins).slice(wav, tmp.resolve("o3"), 4000, 60).size(), "sliceSec=4000 超上限回退 1800 → 单片段");
    }
}
