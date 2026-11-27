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

    String summary(String label) {
        ArrayList<Long> sorted = new ArrayList<>(chunkNanos);
        Collections.sort(sorted);
        long min = percentile(sorted, 0.0);
        long p50 = percentile(sorted, 0.50);
        long p95 = percentile(sorted, 0.95);
        long max = sorted.isEmpty() ? 0L : sorted.get(sorted.size() - 1);
        return String.format(Locale.ROOT,
                "%s metrics: chunks=%d audio=%.3fs end_to_end=%.3fs audio_prepare=%.3fs model_load=%.3fs warmup=%.3fs inference_total=%.3fs infer_per_chunk_ms[min/p50/p95/max]=%.1f/%.1f/%.1f/%.1f output_write=%.3fs engine=%s output=%s",
                label, chunks, frames / 44_100.0, msToSec(endToEndNanos), msToSec(audioPrepareNanos), msToSec(modelLoadNanos),
                msToSec(warmupNanos), msToSec(inferenceNanos), nanosToMs(min), nanosToMs(p50),
                nanosToMs(p95), nanosToMs(max), msToSec(outputNanos), engineInfo, outputPath);
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) return 0L;
        int index = (int) Math.ceil(p * (sorted.size() - 1));
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private static double msToSec(long nanos) { return nanos / 1_000_000_000.0; }
    private static double nanosToMs(long nanos) { return nanos / 1_000_000.0; }
}
