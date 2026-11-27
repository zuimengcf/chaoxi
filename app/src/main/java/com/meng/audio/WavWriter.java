package com.meng.audio;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Disk-streamed stereo PCM16 WAV writer with bounded, batched memory. */
final class WavWriter implements AudioOutputWriter {
    private static final long MAX_RIFF_DATA_BYTES = 0xffff_ffffL - 36L;
    private final File destination;
    private final int sampleRate;
    private final BufferedOutputStream output;
    private final byte[] buffer = new byte[64 * 1024];
    private int bufferedBytes;
    private long dataBytes;

    WavWriter(File destination, int sampleRate) throws IOException {
        this.destination = destination;
        this.sampleRate = sampleRate;
        this.output = new BufferedOutputStream(new FileOutputStream(destination), 64 * 1024);
        output.write(new byte[44]);
    }

    void write(float left, float right) throws IOException {
        ensureCapacity(4);
        putSample(left);
        putSample(right);
        dataBytes += 4;
    }

    @Override
    public void writeInterleaved(float[] samples, int frames) throws IOException {
        if (frames < 0 || frames * 2L > samples.length) throw new IllegalArgumentException("Invalid PCM frame count");
        long addedBytes = frames * 4L;
        if (dataBytes + addedBytes > MAX_RIFF_DATA_BYTES) throw new IOException("WAV output exceeds the 4 GB RIFF limit; split the input audio");
        int sampleCount = frames * 2;
        for (int i = 0; i < sampleCount; i++) {
            ensureCapacity(2);
            putSample(samples[i]);
        }
        dataBytes += addedBytes;
    }

    private void ensureCapacity(int bytes) throws IOException {
        if (dataBytes + bytes > MAX_RIFF_DATA_BYTES) {
            throw new IOException("WAV output exceeds the 4 GB RIFF limit; split the input audio");
        }
        if (bufferedBytes + bytes > buffer.length) flushBuffer();
    }

    private void putSample(float value) {
        if (!Float.isFinite(value)) value = 0f;
        float clamped = Math.max(-1f, Math.min(1f, value));
        int sample = Math.round(clamped * 32767f);
        buffer[bufferedBytes++] = (byte) (sample & 0xff);
        buffer[bufferedBytes++] = (byte) ((sample >>> 8) & 0xff);
    }

    private void flushBuffer() throws IOException {
        if (bufferedBytes == 0) return;
        output.write(buffer, 0, bufferedBytes);
        bufferedBytes = 0;
    }

    private byte[] header() {
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        h.put(new byte[] {'R','I','F','F'}).putInt((int) (36 + dataBytes));
        h.put(new byte[] {'W','A','V','E','f','m','t',' '}).putInt(16);
        h.putShort((short) 1).putShort((short) 2);
        h.putInt(sampleRate).putInt(sampleRate * 4).putShort((short) 4).putShort((short) 16);
        h.put(new byte[] {'d','a','t','a'}).putInt((int) dataBytes);
        return h.array();
    }

    @Override
    public void close() throws IOException {
        flushBuffer();
        output.flush();
        output.close();
        try (RandomAccessFile file = new RandomAccessFile(destination, "rw")) {
            file.seek(0);
            file.write(header());
            file.getFD().sync();
        }
    }
}
