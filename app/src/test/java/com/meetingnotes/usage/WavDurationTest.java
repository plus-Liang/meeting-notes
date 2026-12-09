package com.meetingnotes.usage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-C2：从 16k 单声道 16bit PCM wav 的 data chunk 读音频秒数（ASR units_in）。 */
class WavDurationTest {

    @TempDir
    Path tempDir;

    @Test
    void readsDataChunkAsSeconds() throws IOException {
        Path wav = tempDir.resolve("one-second.wav");
        Files.write(wav, wavBytes(32000));

        OptionalDouble seconds = WavDuration.seconds(wav);

        assertTrue(seconds.isPresent());
        assertEquals(1.0, seconds.getAsDouble(), 1e-9, "32000 字节 = 1 秒");
    }

    @Test
    void nonWavReturnsEmpty() throws IOException {
        Path notWav = tempDir.resolve("not.wav");
        Files.write(notWav, "not a wav file".getBytes(StandardCharsets.US_ASCII));
        assertFalse(WavDuration.seconds(notWav).isPresent());
        assertFalse(WavDuration.seconds(tempDir.resolve("missing.wav")).isPresent());
        assertFalse(WavDuration.seconds(null).isPresent());
    }

    @Test
    void wrongFormatReturnsEmpty() throws IOException {
        byte[] bytes = wavBytes(32000);
        bytes[20] = 2; // fmt chunk offset 20 = audioFormat 低字节 → 非 PCM
        Path wav = tempDir.resolve("float.wav");
        Files.write(wav, bytes);
        assertFalse(WavDuration.seconds(wav).isPresent(), "非 16k 单声道 16bit PCM 不猜测");
    }

    private static byte[] wavBytes(int dataBytes) {
        byte[] bytes = new byte[44 + dataBytes];
        putAscii(bytes, 0, "RIFF");
        putInt(bytes, 4, bytes.length - 8);
        putAscii(bytes, 8, "WAVE");
        putAscii(bytes, 12, "fmt ");
        putInt(bytes, 16, 16);
        putShort(bytes, 20, 1);
        putShort(bytes, 22, 1);
        putInt(bytes, 24, 16000);
        putInt(bytes, 28, 32000);
        putShort(bytes, 32, 2);
        putShort(bytes, 34, 16);
        putAscii(bytes, 36, "data");
        putInt(bytes, 40, dataBytes);
        return bytes;
    }

    private static void putAscii(byte[] bytes, int offset, String value) {
        byte[] raw = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, bytes, offset, raw.length);
    }

    private static void putShort(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value & 0xFF);
        bytes[offset + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static void putInt(byte[] bytes, int offset, int value) {
        bytes[offset] = (byte) (value & 0xFF);
        bytes[offset + 1] = (byte) ((value >> 8) & 0xFF);
        bytes[offset + 2] = (byte) ((value >> 16) & 0xFF);
        bytes[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }
}