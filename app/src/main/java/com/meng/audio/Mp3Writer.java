package com.meng.audio;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** Disk-streamed stereo MP3 writer backed by the bundled LGPL LAME encoder. */
final class Mp3Writer implements AudioOutputWriter {
    static final int DEFAULT_BITRATE_KBPS = 320;
    private static final int MP3_BUFFER_PADDING = 7200;

    static {
        System.loadLibrary("audio_codecs");
    }

    private final BufferedOutputStream output;
    private long encoderHandle;

    Mp3Writer(File destination, int sampleRate, int bitRateKbps) throws IOException {
        encoderHandle = nativeCreate(sampleRate, bitRateKbps);
        if (encoderHandle == 0) throw new IOException("无法初始化 LAME MP3 编码器");
        try {
            output = new BufferedOutputStream(new FileOutputStream(destination), 64 * 1024);
        } catch (IOException e) {
            nativeClose(encoderHandle);
            encoderHandle = 0;
            throw e;
        }
    }

    @Override
    public void writeInterleaved(float[] samples, int frames) throws IOException {
        if (encoderHandle == 0) throw new IOException("MP3 编码器已关闭");
        if (frames < 0 || frames * 2L > samples.length) throw new IllegalArgumentException("Invalid PCM frame count");
        byte[] encoded = new byte[Math.addExact(Math.multiplyExact(frames, 2), MP3_BUFFER_PADDING)];
        int count = nativeEncode(encoderHandle, samples, frames, encoded);
        if (count < 0 || count > encoded.length) throw new IOException("LAME 返回无效的 MP3 数据长度");
        if (count > 0) output.write(encoded, 0, count);
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        if (encoderHandle != 0) {
            try {
                byte[] tail = new byte[MP3_BUFFER_PADDING];
                int count = nativeFlush(encoderHandle, tail);
                if (count < 0 || count > tail.length) throw new IOException("LAME 刷新 MP3 尾帧失败");
                if (count > 0) output.write(tail, 0, count);
            } catch (RuntimeException e) {
                failure = new IOException("MP3 编码收尾失败", e);
            } catch (IOException e) {
                failure = e;
            } finally {
                nativeClose(encoderHandle);
                encoderHandle = 0;
            }
        }
        try {
            output.close();
        } catch (IOException e) {
            if (failure == null) failure = e;
            else failure.addSuppressed(e);
        }
        if (failure != null) throw failure;
    }

    private static native long nativeCreate(int sampleRate, int bitRateKbps);
    private static native int nativeEncode(long handle, float[] interleaved, int frames, byte[] output);
    private static native int nativeFlush(long handle, byte[] output);
    private static native void nativeClose(long handle);
}
