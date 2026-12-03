package com.meng.audio;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Disk-backed stereo windowed-sinc resampler, 64 taps, with bounded reusable buffers. */
final class SincResampler {
    private static final int HALF = 32;
    private static final int TAPS = HALF * 2;
    private static final int OUTPUT_BLOCK = 4_096;

    static final class PreparedAudio {
        final File file;
        final long frames;

        PreparedAudio(File file, long frames) {
            this.file = file;
            this.frames = frames;
        }
    }

    /** Reuses an already-correct-rate PCM file; otherwise writes a resampled target file. */
    static PreparedAudio prepare(File source, int sourceRate, File target, int targetRate,
                                 AudioTaskControl control) throws Exception {
        if (sourceRate <= 0 || targetRate <= 0) throw new IOException("Invalid sample rate");
        long startedAt = System.nanoTime();
        if (sourceRate == targetRate) {
            long frames = source.length() / (2L * Float.BYTES);
            if (frames == 0) throw new IOException("Audio contains no samples");
            control.onDiagnostic(String.format(java.util.Locale.ROOT,
                    "重采样：%d Hz → %d Hz；采样率已匹配，跳过（64-tap sinc）；耗时 %.1f ms",
                    sourceRate, targetRate, elapsedMillis(startedAt)));
            return new PreparedAudio(source, frames);
        }
        try {
            PreparedAudio prepared = new PreparedAudio(target, resample(source, sourceRate, target, targetRate, control));
            control.onDiagnostic(String.format(java.util.Locale.ROOT,
                    "重采样：%d Hz → %d Hz；64-tap sinc 完成，共 %d 帧；耗时 %.1f ms",
                    sourceRate, targetRate, prepared.frames, elapsedMillis(startedAt)));
            return prepared;
        } catch (Exception error) {
            control.onDiagnostic(String.format(java.util.Locale.ROOT,
                    "重采样：%d Hz → %d Hz；失败，耗时 %.1f ms",
                    sourceRate, targetRate, elapsedMillis(startedAt)));
            throw error;
        }
    }

    private static double elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000.0;
    }

    static long resample(File source, int sourceRate, File target, int targetRate,
                         AudioTaskControl control) throws Exception {
        if (sourceRate <= 0 || targetRate <= 0) throw new IOException("Invalid sample rate");
        long sourceFrames = source.length() / (2L * Float.BYTES);
        if (sourceFrames == 0) throw new IOException("Audio contains no samples");
        long targetFrames = Math.max(1L, (long) Math.ceil(sourceFrames * (double) targetRate / sourceRate));
        double ratio = sourceRate / (double) targetRate;
        float cutoff = (float) (0.94 * Math.min(1.0, targetRate / (double) sourceRate));
        int phaseCount = targetRate / gcd(sourceRate, targetRate);
        float[] coefficients = precomputeCoefficients(cutoff, phaseCount);
        int maxReadFrames = (int) Math.min(sourceFrames,
                (long) Math.ceil(OUTPUT_BLOCK * ratio) + 2L * HALF + 2L);
        byte[] sourceBytes = new byte[Math.multiplyExact(maxReadFrames, 2 * Float.BYTES)];
        float[] samples = new float[Math.multiplyExact(maxReadFrames, 2)];
        byte[] outputBytes = new byte[OUTPUT_BLOCK * 2 * Float.BYTES];
        ByteBuffer outputBuffer = ByteBuffer.wrap(outputBytes).order(ByteOrder.LITTLE_ENDIAN);
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("无法创建重采样目录");
        if (parent != null) {
            long requiredSpace = Math.addExact(Math.multiplyExact(targetFrames, 2L * Float.BYTES), 8L * 1024 * 1024);
            if (parent.getUsableSpace() < requiredSpace) throw new IOException("可用存储不足，重采样临时文件预计需要 " + (requiredSpace / (1024 * 1024)) + " MB");
        }
        try (RandomAccessFile in = new RandomAccessFile(source, "r");
             RandomAccessFile out = new RandomAccessFile(target, "rw")) {
            out.setLength(0);
            int lastPct = -1;
            for (long outStart = 0; outStart < targetFrames; outStart += OUTPUT_BLOCK) {
                control.checkCancelled();
                int count = (int) Math.min(OUTPUT_BLOCK, targetFrames - outStart);
                double firstPosition = outStart * ratio;
                double lastPosition = (outStart + count - 1) * ratio;
                long readStart = Math.max(0L, (long) Math.floor(firstPosition) - HALF + 1);
                long readEnd = Math.min(sourceFrames, (long) Math.floor(lastPosition) + HALF + 1);
                int readFrames = Math.toIntExact(readEnd - readStart);
                int readBytes = Math.multiplyExact(readFrames, 2 * Float.BYTES);
                in.seek(readStart * 2L * Float.BYTES);
                in.readFully(sourceBytes, 0, readBytes);
                FloatBuffer input = ByteBuffer.wrap(sourceBytes, 0, readBytes)
                        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                input.get(samples, 0, readFrames * 2);

                outputBuffer.clear();
                FloatBuffer output = outputBuffer.asFloatBuffer();
                for (int j = 0; j < count; j++) {
                    double position = (outStart + j) * ratio;
                    long center = (long) Math.floor(position);
                    int phase = (int) Math.round((position - center) * phaseCount);
                    if (phase == phaseCount) phase = 0;
                    int coefficientOffset = phase * TAPS;
                    double sumW = 0.0;
                    double left = 0.0;
                    double right = 0.0;
                    for (long sourceIndex = center - HALF + 1; sourceIndex <= center + HALF; sourceIndex++) {
                        if (sourceIndex < 0 || sourceIndex >= sourceFrames) continue;
                        int tap = (int) (sourceIndex - center + HALF - 1);
                        double weight = coefficients[coefficientOffset + tap];
                        if (weight == 0.0) continue;
                        int local = Math.toIntExact(sourceIndex - readStart) * 2;
                        left += samples[local] * weight;
                        right += samples[local + 1] * weight;
                        sumW += weight;
                    }
                    if (Math.abs(sumW) > 1e-12) {
                        left /= sumW;
                        right /= sumW;
                    }
                    output.put((float) left).put((float) right);
                }
                out.write(outputBytes, 0, count * 2 * Float.BYTES);
                int pct = 12 + (int) (6.0 * Math.min(targetFrames, outStart + count) / targetFrames);
                if (pct != lastPct) { lastPct = pct; control.onProgress("重采样至 44.1 kHz", pct); }
            }
        }
        return targetFrames;
    }

    private static float[] precomputeCoefficients(float cutoff, int phaseCount) {
        float[] coefficients = new float[Math.multiplyExact(phaseCount, TAPS)];
        for (int phase = 0; phase < phaseCount; phase++) {
            double fraction = phase / (double) phaseCount;
            int offset = phase * TAPS;
            for (int tap = 0; tap < TAPS; tap++) {
                double x = tap - HALF + 1 - fraction;
                double normalized = x / HALF;
                if (Math.abs(normalized) >= 1.0) continue;
                double window = 0.42 + 0.5 * Math.cos(Math.PI * normalized)
                        + 0.08 * Math.cos(2.0 * Math.PI * normalized);
                coefficients[offset + tap] = (float) (cutoff * sinc(cutoff * x) * window);
            }
        }
        return coefficients;
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int remainder = a % b;
            a = b;
            b = remainder;
        }
        return a;
    }

    private static double sinc(double x) {
        if (Math.abs(x) < 1e-12) return 1.0;
        double px = Math.PI * x;
        return Math.sin(px) / px;
    }

    private SincResampler() {}
}
