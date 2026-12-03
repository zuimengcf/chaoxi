package com.meng.audio;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 把两条写盘链放到独立线程，推理线程只入队。
 *
 * <p>单遍 overlap-add 里人声与伴奏是同一次推理的产物，但编码（LAME / libFLAC /
 * MediaCodec）是同步阻塞的：直接在推理线程里写，一次磁盘抖动或编码器内部
 * 缓冲刷新 就会拖慢下一个分块，进度条一顿一顿。这里用一条独立的编码线程
 * 串起两路 writer（不并行是刻意的：HTP 推理本身吃满 CPU，两条编码线程只会
 * 互相抢核），推理线程把 PCM 块塞进队列就继续跑下一块。
 *
 * <p>队列有界（默认 4 块）是刻意的：编码长期追不上时反压到推理线程，
 * 而不是无限堆内存。任何一侧编码失败都会记录下来，并在下一次入队或
 * close 时抛给调用方，不让任务「看起来跑完了但文件是坏的」。
 */
final class AsyncAudioWriter implements AutoCloseable {
    private static final int QUEUE_CAPACITY = 4;

    private final AudioOutputWriter vocalsWriter;
    private final AudioOutputWriter accompanimentWriter;
    private final ArrayBlockingQueue<Chunk> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final AtomicLong enqueuedFrames = new AtomicLong();
    private final AtomicLong writtenFrames = new AtomicLong();
    private final AtomicLong waitNanos = new AtomicLong();
    private final Thread thread;
    private volatile boolean closing;

    private static final class Chunk {
        final float[] vocals;
        final float[] accompaniment;
        final int frames;

        Chunk(float[] vocals, float[] accompaniment, int frames) {
            this.vocals = vocals;
            this.accompaniment = accompaniment;
            this.frames = frames;
        }
    }

    AsyncAudioWriter(AudioOutputWriter vocalsWriter, AudioOutputWriter accompanimentWriter) {
        this.vocalsWriter = vocalsWriter;
        this.accompanimentWriter = accompanimentWriter;
        this.thread = new Thread(this::run, "chaoxi-audio-encode");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /** 推理线程调用：入队后立即返回，只在队列满时等待。 */
    void write(float[] vocals, float[] accompaniment, int frames) throws Exception {
        throwIfFailed();
        if (closing) throw new IOException("编码队列已关闭");
        // 队列里存的是快照：调用方的缓冲区下一块会被复用
        float[] v = new float[frames * 2];
        float[] a = new float[frames * 2];
        System.arraycopy(vocals, 0, v, 0, frames * 2);
        System.arraycopy(accompaniment, 0, a, 0, frames * 2);
        long start = System.nanoTime();
        while (!queue.offer(new Chunk(v, a, frames), 20, TimeUnit.MILLISECONDS)) {
            throwIfFailed();
            if (closing) throw new IOException("编码队列已关闭");
            // 队列满 = 编码追不上推理，这里等的时长会被记账，用于如实报告写入开销
        }
        waitNanos.addAndGet(System.nanoTime() - start);
        enqueuedFrames.addAndGet(frames);
    }

    private void run() {
        try {
            while (true) {
                Chunk chunk = queue.poll(50, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (closing) break;
                    continue;
                }
                encode(chunk);
            }
            // 收尾：把队列里剩下的写完
            Chunk remaining;
            while ((remaining = queue.poll()) != null) encode(remaining);
        } catch (Throwable t) {
            failure.compareAndSet(null, t);
        }
    }

    private void encode(Chunk chunk) throws IOException {
        vocalsWriter.writeInterleaved(chunk.vocals, chunk.frames);
        accompanimentWriter.writeInterleaved(chunk.accompaniment, chunk.frames);
        writtenFrames.addAndGet(chunk.frames);
    }

    private void throwIfFailed() throws IOException {
        Throwable t = failure.get();
        if (t == null) return;
        if (t instanceof IOException) throw (IOException) t;
        throw new IOException("编码线程失败：" + t.getMessage(), t);
    }

    /** 推理线程被编码反压等待的总时长（毫秒），用于如实统计写入开销。 */
    long backpressureMillis() {
        return waitNanos.get() / 1_000_000L;
    }

    long enqueuedFrames() {
        return enqueuedFrames.get();
    }

    @Override
    public void close() throws IOException {
        closing = true;
        boolean finished = true;
        try {
            thread.join(120_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished = false;
        }
        if (thread.isAlive()) {
            thread.interrupt();
            finished = false;
        }
        // 先收尾两个 writer，尽量让已写出的音频落成完整文件，再把错误抛给调用方。
        IOException first = null;
        try {
            vocalsWriter.close();
        } catch (IOException e) {
            first = e;
        }
        try {
            accompanimentWriter.close();
        } catch (IOException e) {
            if (first == null) first = e;
        }
        if (!finished && first == null) {
            first = new IOException("编码线程未在预期时间内结束，输出可能不完整");
        }
        try {
            throwIfFailed();
        } catch (IOException e) {
            if (first == null) first = e;
        }
        if (first != null) throw first;
    }
}