package com.meng.audio;

import android.os.IBinder;
import android.util.Log;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 把推理出的 PCM 块推送给宿主回调，由宿主（SaltAudio）负责播放。
 *
 * 与 {@link StreamingPcmPreview} 的区别：
 * - 试听：潮汐自己出声，宿主只是「听到」；
 * - 本类：宿主出声，因此宿主能精确控制进度条锚点、缓冲态与歌词同步。
 *
 * 每块都带 [startFrame]：该块在源曲 44.1kHz 时间轴上的起始帧号（已扣除 MDX 的
 * TRIM 头部）。宿主据此把「已播到哪」映射回原曲位置，进度条才不会错位。
 *
 * **两路都外发。** 推理一轮同时产出人声与伴奏，这里把两路都推给宿主：只推一路
 * 会让宿主切声部后拿不到之前的帧，切过去就是一段空白。单块一路约 892KB，仍在
 * Binder 事务池内。宿主切换声部时通过 [selectStem] 通知这里（仅用于统计与查询）。
 */
final class RemotePcmStream implements PcmStreamSink {
    private static final String TAG = "ChaoxiService";

    private final int taskId;
    private final List<IBinder> callbacks;
    private final int sampleRate;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final AtomicLong framesSent = new AtomicLong();
    private final AtomicLong blocksSent = new AtomicLong();
    /** 向宿主下发 PCM 阻塞在 Binder 上的累计时长，用来暴露「宿主消费不过来」。 */
    private final AtomicLong dispatchNanos = new AtomicLong();
    private final AtomicLong maxDispatchNanos = new AtomicLong();
    /** 当前外发的声部；宿主可随时通过 [selectStem] 改。 */
    private volatile PcmStem activeStem = PcmStem.VOCALS;

    RemotePcmStream(int taskId, List<IBinder> callbacks, int sampleRate) {
        this.taskId = taskId;
        this.callbacks = callbacks;
        this.sampleRate = sampleRate;
    }

    /** 切换外发声部。下一块起生效，已发出的块不受影响。 */
    void selectStem(PcmStem stem) {
        if (stem == null || stem == activeStem) return;
        activeStem = stem;
        Log.d(TAG, "stream stem switched to " + stem + " (task " + taskId + ")");
    }

    PcmStem activeStem() {
        return activeStem;
    }

    @Override
    public void enqueue(float[] interleavedStereo, int frames, long startFrame,
                        AudioTaskControl progress, PcmStem stem) throws Exception {
        if (frames <= 0 || cancelled.get() || finished.get()) return;
        progress.checkCancelled();
        if (callbacks.isEmpty()) return;
        // 两路都要推。
        //
        // 曾经这里按 activeStem 过滤，只外发宿主当前要听的那一路，省一半 Binder 流量。
        // 代价是宿主根本无法切声部：伴奏流只在「切过去之后」才开始有数据，
        // 之前的帧从未外发过，切过去就是一串空白——听感上就是「切了没声音、
        // 还要等一长段时间才有动静」。人声 ⇄ 伴奏来回切更是每次都重新等。
        //
        // 推理本来就是一轮同时产出两路，这里多推一路只多 176KB/s 的 oneway 传输，
        // 换来的是切换零等待：宿主两条流始终同步填满，切过去立刻就有音频。
        // 转成 16bit PCM 再走 Binder：体积是 float 的一半，且宿主 AudioTrack 直接可用。
        int sampleCount = frames * 2;
        short[] pcm = new short[sampleCount];
        for (int i = 0; i < sampleCount; i++) {
            float value = interleavedStereo[i];
            if (!Float.isFinite(value)) value = 0f;
            value = Math.max(-1f, Math.min(1f, value));
            pcm[i] = (short) Math.round(value * 32767f);
        }
        for (IBinder callback : callbacks) {
            dispatchChunk(callback, startFrame, frames, pcm, stem);
        }
        framesSent.addAndGet(frames);
        blocksSent.incrementAndGet();
    }

    private void dispatchChunk(IBinder callback, long startFrame, int frames, short[] pcm, PcmStem stem) {
        long start = System.nanoTime();
        try {
            SeparationBinder.dispatchPcmChunk(callback, taskId, startFrame, frames, sampleRate, pcm, stem);
        } catch (Throwable error) {
            Log.w(TAG, "pcm chunk dispatch failed: " + error);
        }
        long cost = System.nanoTime() - start;
        dispatchNanos.addAndGet(cost);
        maxDispatchNanos.accumulateAndGet(cost, Math::max);
    }

    /** 下发统计：宿主消费不过来时，这里的耗时会明显抬起来。 */
    String dispatchSummary() {
        double seconds = framesSent.get() / (double) sampleRate;
        long blocks = blocksSent.get();
        return String.format(java.util.Locale.ROOT,
                "PCM 外发：%d 块 / %.1f 秒；Binder 累计 %.0f ms（平均 %.1f ms/块，峰值 %.1f ms/块），折算 %.0f ms/秒音频",
                blocks, seconds, dispatchNanos.get() / 1_000_000.0,
                blocks > 0 ? dispatchNanos.get() / 1_000_000.0 / blocks : 0.0,
                maxDispatchNanos.get() / 1_000_000.0,
                seconds > 0 ? dispatchNanos.get() / 1_000_000.0 / seconds : 0.0);
    }

    @Override
    public void finish() {
        if (!finished.compareAndSet(false, true)) return;
        for (IBinder callback : callbacks) {
            try {
                SeparationBinder.dispatchPcmEnd(callback, taskId);
            } catch (Throwable error) {
                Log.w(TAG, "pcm end dispatch failed: " + error);
            }
        }
    }

    @Override
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) return;
        for (IBinder callback : callbacks) {
            try {
                SeparationBinder.dispatchPcmEnd(callback, taskId);
            } catch (Throwable error) {
                Log.w(TAG, "pcm cancel dispatch failed: " + error);
            }
        }
    }

    @Override
    public String summary() {
        return "流式外发（当前声部 " + activeStem + "）：已发送 " + blocksSent.get() + " 块 / " +
                (framesSent.get() / (double) sampleRate) + " 秒 | " + dispatchSummary();
    }
}