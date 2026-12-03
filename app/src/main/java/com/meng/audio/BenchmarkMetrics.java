package com.meng.audio;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

final class BenchmarkMetrics {
    long endToEndNanos;
    long audioPrepareNanos;
    long modelLoadNanos;
    long warmupNanos;
    long inferenceNanos;
    long outputNanos;
    long frames;
    int chunks;
    String engineInfo = "";
    String outputPath = "";
    final List<Long> chunkNanos = new ArrayList<>();

    long backpressureNanos;
    long encodedFrames;
    // 分块内分项耗时：解码读入 / STFT / ISTFT / overlap-add 残差重建与入队
    long readNanos;
    long stftNanos;
    long istftNanos;
    long overlapNanos;
    long inferInnerNanos;

    String summary(String label) {
        ArrayList<Long> sorted = new ArrayList<>(chunkNanos);
        Collections.sort(sorted);
        double audioSec = frames / 44_100.0;
        long min = percentile(sorted, 0.0);
        long p50 = percentile(sorted, 0.50);
        long p95 = percentile(sorted, 0.95);
        long max = sorted.isEmpty() ? 0L : sorted.get(sorted.size() - 1);
        // 实时倍速 = 音频时长 / 推理总时长；>1 表示比实时快
        double speed = nanosToMs(inferenceNanos) > 0 ? audioSec * 1000.0 / nanosToMs(inferenceNanos) : 0.0;
        // 反压折算到每秒钟音频：每秒音频让推理线程多等了多少毫秒
        double backpressurePerSec = audioSec > 0 ? backpressureNanos / 1_000_000.0 / audioSec : 0.0;
        return String.format(Locale.ROOT,
                "%s metrics: chunks=%d audio=%.3fs end_to_end=%.3fs audio_prepare=%.3fs model_load=%.3fs "
                        + "warmup=%.3fs inference_total=%.3fs realtime_speed=%.2fx "
                        + "infer_per_chunk_ms[min/p50/p95/max]=%.1f/%.1f/%.1f/%.1f "
                        + "output_enqueue_plus_publish=%.3fs "
                        + "encoded_frames=%d backpressure_ms_per_audio_sec=%.1f engine=%s output=%s",
                label, chunks, audioSec, msToSec(endToEndNanos), msToSec(audioPrepareNanos),
                msToSec(modelLoadNanos), msToSec(warmupNanos), msToSec(inferenceNanos), speed,
                nanosToMs(min), nanosToMs(p50), nanosToMs(p95), nanosToMs(max),
                msToSec(outputNanos), encodedFrames, backpressurePerSec, engineInfo, outputPath)
                + String.format(Locale.ROOT,
                " | 分块内分解: read=%.3fs stft=%.3fs infer=%.3fs istft=%.3fs overlap+残差入队=%.3fs",
                msToSec(readNanos), msToSec(stftNanos), msToSec(inferenceNanos),
                msToSec(istftNanos), msToSec(overlapNanos));
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return 0L;
        int index = (int) Math.ceil(p * (sorted.size() - 1));
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private static double msToSec(long nanos) { return nanos / 1_000_000_000.0; }
    private static double nanosToMs(long nanos) { return nanos / 1_000_000.0; }
}
