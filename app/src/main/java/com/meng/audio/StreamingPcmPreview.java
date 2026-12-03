package com.meng.audio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Plays finalized vocal chunks while inference continues; queued audio is bounded to limit memory use. */
final class StreamingPcmPreview implements PcmStreamSink {
    private static final int CHANNELS = 2;
    private static final int QUEUE_CAPACITY = 3;
    private static final int WRITE_BATCH_SAMPLES = 8 * 1024;

    private final int sampleRate;
    private final AudioTrack track;
    private final ArrayBlockingQueue<short[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean finishRequested = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicLong framesEnqueued = new AtomicLong();
    private final AtomicLong framesWritten = new AtomicLong();
    private final AtomicLong framesDropped = new AtomicLong();
    private final Runnable onFinished;
    private final Thread playbackThread;
    private volatile String failure = "";
    private volatile int underruns;
    private volatile boolean started;

    StreamingPcmPreview(int sampleRate, Runnable onFinished) throws IOException {
        this.sampleRate = sampleRate;
        this.onFinished = onFinished;
        int minBufferBytes = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBufferBytes <= 0) throw new IOException("AudioTrack 无法为当前设备创建立体声输出");
        int bufferBytes = Math.max(minBufferBytes * 2, sampleRate * CHANNELS * Short.BYTES / 5);
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            throw new IOException("AudioTrack 初始化失败");
        }
        playbackThread = new Thread(this::play, "chaoxi-stream-preview");
        playbackThread.start();
    }

    @Override
    public void enqueue(float[] interleavedStereo, int frames, long startFrame,
                        AudioTaskControl progress, PcmStem stem)
            throws InterruptedException {
        // 进程内兜底只放人声：两路都写进同一个 AudioTrack 会叠成双重声音。
        if (stem != PcmStem.VOCALS) return;
        enqueue(interleavedStereo, frames, progress);
    }

    void enqueue(float[] interleavedStereo, int frames, AudioTaskControl progress)
            throws InterruptedException {
        if (frames <= 0 || cancelled.get() || !failure.isEmpty()) return;
        int sampleCount = Math.multiplyExact(frames, CHANNELS);
        if (interleavedStereo == null || interleavedStereo.length < sampleCount) {
            throw new IllegalArgumentException("流式试听音频块长度不匹配");
        }
        // 试听永远不能让推理等它：队列满就丢这一块。
        // 播放是按 1 倍速走的，推理比实时快 20 倍以上，想让每块都播出来只能把推理
        // 压回实时速度——那不是试听该有的代价。丢块会让试听听起来跳跃，但推理速度
        // 与完整产物不受影响，这才是「试听」的本分。
        if (queue.size() >= QUEUE_CAPACITY) {
            framesDropped.addAndGet(frames);
            return;
        }
        short[] pcm = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            float value = interleavedStereo[i];
            if (!Float.isFinite(value)) value = 0f;
            value = Math.max(-1f, Math.min(1f, value));
            pcm[i] = (short) Math.round(value * 32767f);
        }
        progress.checkCancelled();
        if (queue.offer(pcm)) {
            framesEnqueued.addAndGet(frames);
        } else {
            framesDropped.addAndGet(frames);
        }
    }

    @Override
    public void finish() {
        finishRequested.set(true);
    }

    @Override
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) return;
        queue.clear();
        try { track.pause(); } catch (IllegalStateException ignored) { }
        try { track.flush(); } catch (IllegalStateException ignored) { }
        try { track.stop(); } catch (IllegalStateException ignored) { }
        playbackThread.interrupt();
    }

    @Override
    public String summary() {
        long dropped = framesDropped.get();
        return "流式人声试听：已播 " + seconds(framesWritten.get()) + " 秒，排队 " + seconds(framesEnqueued.get()) +
                " 秒" + (dropped > 0 ? "，丢弃 " + seconds(dropped) + " 秒（推理快于播放，试听不拖推理）" : "") +
                "，AudioTrack 欠载=" + underruns +
                (failure.isEmpty() ? "" : "，播放错误=" + failure);
    }

    private void play() {
        try {
            while (!cancelled.get()) {
                short[] pcm = queue.poll(200, TimeUnit.MILLISECONDS);
                if (pcm == null) {
                    if (finishRequested.get() && queue.isEmpty()) break;
                    continue;
                }
                if (!started) {
                    track.play();
                    started = true;
                }
                int offset = 0;
                while (offset < pcm.length && !cancelled.get()) {
                    int count = Math.min(WRITE_BATCH_SAMPLES, pcm.length - offset);
                    int written = track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING);
                    if (written < 0) throw new IOException("AudioTrack.write 返回 " + written);
                    if (written == 0) {
                        Thread.sleep(10);
                        continue;
                    }
                    offset += written;
                    framesWritten.addAndGet(written / CHANNELS);
                }
            }
            if (!cancelled.get() && started) drainTrack();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            failure = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            queue.clear();
        } finally {
            try { underruns = track.getUnderrunCount(); } catch (RuntimeException ignored) { }
            try { if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) track.stop(); }
            catch (RuntimeException ignored) { }
            track.release();
            if (onFinished != null) onFinished.run();
        }
    }

    private void drainTrack() throws InterruptedException {
        long totalFrames = framesWritten.get();
        long allowanceMs = Math.max(5_000L, totalFrames * 1_000L / sampleRate + 5_000L);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(allowanceMs);
        while (!cancelled.get() && System.nanoTime() < deadline) {
            long playedFrames = Integer.toUnsignedLong(track.getPlaybackHeadPosition());
            if (playedFrames >= totalFrames) return;
            Thread.sleep(25);
        }
    }

    private String seconds(long frames) {
        return String.format(Locale.ROOT, "%.1f", frames / (double) sampleRate);
    }
}
