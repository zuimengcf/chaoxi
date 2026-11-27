package com.meng.audio;

import java.io.File;
import java.io.IOException;

/** Lossless 24-bit stereo FLAC writer backed by the bundled Xiph libFLAC encoder. */
final class FlacWriter implements AudioOutputWriter {
    static {
        System.loadLibrary("audio_codecs");
    }

    private long encoderHandle;

    FlacWriter(File destination, int sampleRate) throws IOException {
        encoderHandle = nativeCreate(destination.getAbsolutePath(), sampleRate, 24, 5);
        if (encoderHandle == 0) throw new IOException("无法初始化 FLAC 编码器");
    }

    @Override
    public void writeInterleaved(float[] samples, int frames) throws IOException {
        if (encoderHandle == 0) throw new IOException("FLAC 编码器已关闭");
        if (frames < 0 || frames * 2L > samples.length) throw new IllegalArgumentException("Invalid PCM frame count");
        if (!nativeEncode(encoderHandle, samples, frames)) throw new IOException("libFLAC 写入音频帧失败");
    }

    @Override
    public void close() throws IOException {
        if (encoderHandle == 0) return;
        long handle = encoderHandle;
        encoderHandle = 0;
        if (!nativeFinish(handle)) throw new IOException("libFLAC 完成文件写入失败");
    }

    private static native long nativeCreate(String destination, int sampleRate, int bitsPerSample,
                                            int compressionLevel);
    private static native boolean nativeEncode(long handle, float[] interleaved, int frames);
    private static native boolean nativeFinish(long handle);
}
