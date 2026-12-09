package com.meetingnotes.usage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.OptionalDouble;

/**
 * 从 worker 抽出的 16k 单声道 PCM wav 里读**真实音频秒数**（P1-C2 的 ASR units_in）。
 *
 * <p>MonoWavExtractor 固定输出 {@code -ac 1 -ar 16000 -f wav}（16 bit PCM），
 * 所以 {@code data} chunk 字节数 / 32000 = 秒。比 task.duration_sec（INT 秒，上传时探测）
 * 更贴近"音频秒数（实数）"的口径；读不到（非标准 wav/损坏）时返回 empty，
 * worker 回退用 task.duration_sec。
 */
public final class WavDuration {

    /** 16000 Hz × 1 声道 × 2 字节 = 32000 字节/秒。 */
    private static final double BYTES_PER_SECOND = 16000.0 * 1 * 2;
    private static final int PCM_FORMAT = 1;
    private static final int SAMPLE_RATE = 16000;
    private static final int BITS_PER_SAMPLE = 16;

    private WavDuration() {
    }

    /** 解析 WAV 的 data chunk；格式不是 16k/单声道/16bit PCM 时返回 empty。 */
    public static OptionalDouble seconds(Path wav) {
        if (wav == null) {
            return OptionalDouble.empty();
        }
        try (RandomAccessFile file = new RandomAccessFile(wav.toFile(), "r")) {
            long length = file.length();
            if (length < 44) {
                return OptionalDouble.empty();
            }
            byte[] header = new byte[12];
            file.readFully(header);
            if (!"RIFF".equals(ascii(header, 0)) || !"WAVE".equals(ascii(header, 8))) {
                return OptionalDouble.empty();
            }
            boolean formatOk = false;
            long dataBytes = -1;
            while (file.getFilePointer() + 8 <= length) {
                byte[] chunk = new byte[8];
                file.readFully(chunk);
                String id = ascii(chunk, 0);
                long size = readUInt32(chunk, 4);
                long payload = file.getFilePointer();
                long next = payload + size + (size % 2); // RIFF chunk 按偶数对齐
                if ("fmt ".equals(id)) {
                    formatOk = readFormat(file, size);
                } else if ("data".equals(id)) {
                    dataBytes = size;
                }
                file.seek(Math.min(next, length));
            }
            if (!formatOk || dataBytes < 0) {
                return OptionalDouble.empty();
            }
            return OptionalDouble.of(dataBytes / BYTES_PER_SECOND);
        } catch (IOException | RuntimeException e) {
            return OptionalDouble.empty();
        }
    }

    private static boolean readFormat(RandomAccessFile file, long size) throws IOException {
        if (size < 16) {
            return false;
        }
        byte[] fmt = new byte[16];
        file.readFully(fmt);
        int audioFormat = readUInt16(fmt, 0);
        int channels = readUInt16(fmt, 2);
        long sampleRate = readUInt32(fmt, 4);
        int bits = readUInt16(fmt, 14);
        return audioFormat == PCM_FORMAT && channels == 1
                && sampleRate == SAMPLE_RATE && bits == BITS_PER_SAMPLE;
    }

    private static String ascii(byte[] bytes, int offset) {
        return new String(bytes, offset, 4, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static int readUInt16(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8);
    }

    private static long readUInt32(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFFL)
                | ((bytes[offset + 1] & 0xFFL) << 8)
                | ((bytes[offset + 2] & 0xFFL) << 16)
                | ((bytes[offset + 3] & 0xFFL) << 24);
    }
}