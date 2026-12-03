package com.meng.audio;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 立体声 AAC (LC) M4A writer：系统 MediaCodec 编码 + MediaMuxer 封装。
 * 不依赖额外第三方库；码率复用 MP3 码率选择（64–320 kbps 均可）。
 */
final class AacWriter implements AudioOutputWriter {
    private MediaCodec codec;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private boolean muxerStarted;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private long presentationUs;

    AacWriter(File destination, int sampleRate, int bitRateKbps) throws IOException {
        this.sampleRateHz = sampleRate > 0 ? sampleRate : 44100;
        try {
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRateKbps * 1000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(destination.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (Exception e) {
            releaseQuietly();
            throw new IOException("无法初始化 AAC 编码器：" + e.getMessage(), e);
        }
    }

    @Override
    public void writeInterleaved(float[] samples, int frames) throws IOException {
        if (codec == null || muxer == null) throw new IOException("AAC 编码器已关闭");
        if (frames <= 0 || frames * 2L > samples.length) throw new IllegalArgumentException("Invalid PCM frame count");
        // float -> 16-bit PCM (LITTLE_ENDIAN)
        byte[] pcm = new byte[frames * 2 * 2];
        ByteBuffer pcmBuffer = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames * 2; i++) {
            float v = samples[i];
            if (!Float.isFinite(v)) v = 0f;
            int s = Math.round(Math.max(-1f, Math.min(1f, v)) * 32767f);
            pcmBuffer.putShort((short) s);
        }
        long us = (long) (encodedFrames * 1_000_000.0 / sampleRateHz);
        encodedFrames += frames;
        presentationUs = us;
        int inputIndex = codec.dequeueInputBuffer(10_000);
        if (inputIndex < 0) {
            drain(false);
            inputIndex = codec.dequeueInputBuffer(50_000);
        }
        if (inputIndex < 0) throw new IOException("AAC 编码器输入缓冲不可用");
        ByteBuffer input = codec.getInputBuffer(inputIndex);
        if (input == null) throw new IOException("AAC 编码器输入缓冲不可用");
        input.clear();
        input.put(pcm, 0, pcm.length);
        codec.queueInputBuffer(inputIndex, 0, pcm.length, us, 0);
        drain(false);
    }

    private int sampleRateHz = 44100;
    private long encodedFrames;

    private void drain(boolean endOfStream) throws IOException {
        if (endOfStream) {
            int inputIndex = codec.dequeueInputBuffer(50_000);
            if (inputIndex >= 0) {
                codec.queueInputBuffer(inputIndex, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            } else {
                // 拿不到输入缓冲也要标 EOS：用信号队列空隙重试几次
                for (int retry = 0; retry < 10 && inputIndex < 0; retry++) {
                    drainOutput();
                    inputIndex = codec.dequeueInputBuffer(10_000);
                }
                if (inputIndex >= 0) {
                    codec.queueInputBuffer(inputIndex, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }
        }
        while (true) {
            int outputIndex = codec.dequeueOutputBuffer(info, endOfStream ? 50_000 : 0);
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                trackIndex = muxer.addTrack(codec.getOutputFormat());
                muxer.start();
                muxerStarted = true;
            } else if (outputIndex >= 0) {
                ByteBuffer output = codec.getOutputBuffer(outputIndex);
                if (output != null && info.size > 0 && muxerStarted) {
                    output.position(info.offset).limit(info.offset + info.size);
                    muxer.writeSampleData(trackIndex, output, info);
                }
                codec.releaseOutputBuffer(outputIndex, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    private void drainOutput() throws IOException {
        while (true) {
            int outputIndex = codec.dequeueOutputBuffer(info, 0);
            if (outputIndex >= 0) {
                ByteBuffer output = codec.getOutputBuffer(outputIndex);
                if (output != null && info.size > 0 && muxerStarted) {
                    output.position(info.offset).limit(info.offset + info.size);
                    muxer.writeSampleData(trackIndex, output, info);
                }
                codec.releaseOutputBuffer(outputIndex, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            } else {
                return;
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (codec == null || muxer == null) { releaseQuietly(); return; }
        try {
            drain(true);
            if (muxerStarted) muxer.stop();
        } finally {
            releaseQuietly();
        }
    }

    private void releaseQuietly() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
            codec = null;
        }
        if (muxer != null) {
            try { muxer.release(); } catch (Exception ignored) { }
            muxer = null;
        }
    }
}