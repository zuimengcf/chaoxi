package com.meng.audio;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.zip.CRC32;

/**
 * Opus-in-Ogg 立体声编码器（纯 Java，零 native 依赖）。
 * 编码走系统软件编码器 c2.android.opus.encoder（Android 10+ 自带，与 M4A 同路数），
 * Ogg 页封装（RFC 3533：页头 + 反射 CRC32）在本类内实现。
 * Opus 输出恒为 48 kHz：输入若非 48k，先线性插值重采样；OpusHead 内回填源采样率供播放器显示。
 */
final class OpusWriter implements AudioOutputWriter {
    private static final int SAMPLE_RATE = 48000;
    private static final int FRAME_SAMPLES = 960;   // 20 ms @ 48 kHz
    private static final int PRE_SKIP = 312;

    private final FileOutputStream out;
    private final MediaCodec codec;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final int srcSampleRate;
    private final OggStream ogg = new OggStream();
    private double resamplePos = 0.0;
    private float prevL = 0f, prevR = 0f;
    private boolean havePrev = false;
    private final float[] frame = new float[FRAME_SAMPLES * 2];
    private int frameCount = 0;
    private long totalFrames = 0;   // 已送编码器的 48 kHz 帧数
    private boolean headersWritten = false;
    private boolean closed = false;

    OpusWriter(File destination, int sampleRate, int bitrateKbps) throws IOException {
        this.srcSampleRate = Math.max(1, sampleRate);
        this.out = new FileOutputStream(destination);
        MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 2);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * 2 * 2);
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
        } catch (IOException | IllegalStateException e) {
            try { out.close(); } catch (IOException ignored) { }
            throw new IOException("无法初始化系统 Opus 编码器: " + e.getMessage(), e);
        }
    }

    @Override
    public void writeInterleaved(float[] samples, int frames) throws IOException {
        if (closed) throw new IOException("Opus 编码器已关闭");
        if (frames < 0 || frames * 2L > samples.length) throw new IllegalArgumentException("Invalid PCM frame count");
        // 线性插值重采样：源采样率 -> 48 kHz
        for (int f = 0; f < frames; f++) {
            float l = samples[f * 2], r = samples[f * 2 + 1];
            if (!havePrev) {
                prevL = l; prevR = r; havePrev = true;
                resamplePos = 0.0;
            }
            resamplePos += (double) SAMPLE_RATE / srcSampleRate;
            while (resamplePos >= 1.0) {
                resamplePos -= 1.0;
                float t = (float) (1.0 - resamplePos);
                float ol = prevL + (l - prevL) * t;
                float or = prevR + (r - prevR) * t;
                pushSample(ol, or);
            }
            prevL = l; prevR = r;
        }
    }

    private void pushSample(float l, float r) throws IOException {
        frame[frameCount * 2] = l;
        frame[frameCount * 2 + 1] = r;
        frameCount++;
        if (frameCount >= FRAME_SAMPLES) {
            encodeFrame(frame);
            frameCount = 0;
        }
    }

    private void writeHeadersIfNeeded() throws IOException {
        if (headersWritten) return;
        headersWritten = true;
        ByteBuffer id = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        id.put("OpusHead".getBytes("UTF-8"));
        id.put((byte) 1);                       // version
        id.put((byte) 2);                       // channels
        id.putShort((short) PRE_SKIP);
        id.putInt(srcSampleRate);               // input sample rate（信息性）
        id.putShort((short) 0);                 // output gain
        id.put((byte) 0);                       // mapping family
        id.flip();
        ogg.writePacket(out, id, true, false);

        ByteBuffer tags = ByteBuffer.allocate(8 + 4 + 7 + 4).order(ByteOrder.LITTLE_ENDIAN);
        tags.put("OpusTags".getBytes("UTF-8"));
        byte[] vendor = "chaoxi".getBytes("UTF-8");
        tags.putInt(vendor.length);
        tags.put(vendor);
        tags.putInt(0);                         // 无额外注释
        tags.flip();
        ogg.writePacket(out, tags, true, false);
    }

    private void encodeFrame(float[] pcm) throws IOException {
        writeHeadersIfNeeded();
        short[] pcm16 = new short[FRAME_SAMPLES * 2];
        for (int i = 0; i < pcm16.length; i++) {
            float v = pcm[i];
            if (!(v > -2f && v < 2f)) v = 0f;   // NaN/Inf -> 静音
            v = Math.max(-1f, Math.min(1f, v));
            pcm16[i] = (short) Math.round(v * 32767f);
        }
        ByteBuffer input = ByteBuffer.allocateDirect(pcm16.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : pcm16) input.putShort(s);
        input.flip();
        int payload = input.remaining();   // put 前记录长度，put 后 remaining 归零
        boolean fed = false;
        while (!fed) {
            int inIdx = codec.dequeueInputBuffer(10_000);
            if (inIdx >= 0) {
                ByteBuffer buf = codec.getInputBuffer(inIdx);
                buf.clear();
                buf.put(input);
                codec.queueInputBuffer(inIdx, 0, payload,
                        totalFrames * 1_000_000L / SAMPLE_RATE, 0);
                fed = true;
            } else {
                drain(false);
            }
        }
        totalFrames++;
        drain(false);
    }

    private void drain(boolean endOfStream) throws IOException {
        if (endOfStream) {
            // 音频编码器没有 input surface：EOS 必须用 0 字节 input buffer + END_OF_STREAM 标志
            long pts = totalFrames * 1_000_000L / SAMPLE_RATE;
            int inputIndex = codec.dequeueInputBuffer(50_000);
            if (inputIndex < 0) {
                for (int retry = 0; retry < 10 && inputIndex < 0; retry++) {
                    drainOutputOnly();
                    inputIndex = codec.dequeueInputBuffer(10_000);
                }
            }
            if (inputIndex >= 0) {
                codec.queueInputBuffer(inputIndex, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
        }
        while (true) {
            int outIdx = codec.dequeueOutputBuffer(info, endOfStream ? 50_000 : 0);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break;
                continue;
            }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (outIdx >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(outIdx);
                if (buf != null && info.size > 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    ogg.writePacket(out, buf, false,
                            (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0);
                }
                codec.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    /** 只排空输出，不阻塞；用于 EOS 前为 input buffer 腾空间。 */
    private void drainOutputOnly() throws IOException {
        while (true) {
            int outIdx = codec.dequeueOutputBuffer(info, 0);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (outIdx >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(outIdx);
                if (buf != null && info.size > 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    ogg.writePacket(out, buf, false,
                            (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0);
                }
                codec.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            }
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            // 尾部静音补齐最后一帧再送 EOS
            while (frameCount > 0 && frameCount < FRAME_SAMPLES) pushSample(0f, 0f);
            drain(true);
        } finally {
            try { codec.stop(); } catch (IllegalStateException ignored) { }
            codec.release();
            out.close();
        }
    }

    // ---------------- Ogg 封装（RFC 3533） ----------------

    /** 简化 Ogg 流：每个包独立成页；granule 按 48 kHz 帧记账，首两页 BOS。 */
    private final class OggStream {
        private final int serial = new Random(42).nextInt();
        private long pageSeq = 0;

        void writePacket(FileOutputStream fos, ByteBuffer packet, boolean headerPacket, boolean eos) throws IOException {
            byte[] pkt = new byte[packet.remaining()];
            packet.get(pkt);
            // 每包一页，可能需要多段（255 字节一段）
            int segments = (pkt.length + 254) / 255;
            if (segments > 255) throw new IOException("Ogg packet too large: " + pkt.length);
            ByteBuffer header = ByteBuffer.allocate(27 + segments).order(ByteOrder.LITTLE_ENDIAN);
            header.put("OggS".getBytes("US-ASCII"));
            header.put((byte) 0);                                   // stream version
            header.put((byte) ((pageSeq == 0 ? 2 : 0) | (eos ? 4 : 0)));
            long granule = headerPacket ? 0 : Math.max(0, totalFrames * FRAME_SAMPLES - PRE_SKIP);
            header.putLong(granule);
            header.putInt(serial);
            header.putInt((int) pageSeq);
            header.putInt(0);                                       // CRC 占位
            header.put((byte) segments);
            int remaining = pkt.length;
            for (int i = 0; i < segments; i++) {
                int seg = Math.min(255, remaining);
                header.put((byte) seg);
                remaining -= seg;
            }
            header.flip();
            byte[] headerBytes = new byte[header.remaining()];
            header.get(headerBytes);
            CRC32 crc32 = new CRC32();
            crc32.update(headerBytes);
            crc32.update(pkt);
            int value = (int) crc32.getValue();                     // java CRC32 即反射 0x04c11db7
            headerBytes[22] = (byte) value;
            headerBytes[23] = (byte) (value >> 8);
            headerBytes[24] = (byte) (value >> 16);
            headerBytes[25] = (byte) (value >> 24);
            fos.write(headerBytes);
            fos.write(pkt);
            pageSeq++;
        }
    }
}