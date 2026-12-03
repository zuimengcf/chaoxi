package com.meng.audio;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;

final class AudioImporter {
    /** 音频工具用的解码结果：立体声 f32 原始 PCM + 采样率 + 帧数。 */
    static final class DecodedPcm {
        final File rawStereoFloat;
        final int sampleRate;
        final long frames;
        DecodedPcm(File rawStereoFloat, int sampleRate, long frames) {
            this.rawStereoFloat = rawStereoFloat;
            this.sampleRate = sampleRate;
            this.frames = frames;
        }
    }
    /**
     * 把任意可解码音频（FLAC/MP3/WAV/M4A…）解成 stereo float32 原始 PCM。
     * 供音频工具（格式转换）复用主流程的解码管线。
     */
    /** 音频元数据探测结果（只读容器头，不解码）。 */
    static final class ProbeInfo {
        final long durationMillis;
        final int sampleRate;
        final int channels;
        final long sourceBytes;
        ProbeInfo(long durationMillis, int sampleRate, int channels, long sourceBytes) {
            this.durationMillis = durationMillis;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.sourceBytes = sourceBytes;
        }
    }
    /**
     * 快速探测音频时长/采样率（MediaExtractor 只读元数据，不解码）。
     * 供音频工具在转换前预估输出大小。
     */
    static ProbeInfo probeUri(Context context, Uri uri) {
        long durationUs = -1L;
        int sampleRate = 0, channels = 0;
        try {
            android.media.MediaExtractor extractor = new android.media.MediaExtractor();
            try {
                extractor.setDataSource(context, uri, null);
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat format = extractor.getTrackFormat(i);
                    String mime = format.getString(MediaFormat.KEY_MIME);
                    if (mime == null || !mime.startsWith("audio/")) continue;
                    if (format.containsKey(MediaFormat.KEY_DURATION)) durationUs = format.getLong(MediaFormat.KEY_DURATION);
                    if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    break;
                }
            } finally {
                extractor.release();
            }
        } catch (Exception e) {
            return null;
        }
        long sourceBytes = 0L;
        try (android.database.Cursor cursor = context.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE);
                if (column >= 0 && !cursor.isNull(column)) sourceBytes = cursor.getLong(column);
            }
        } catch (Exception ignored) { }
        return new ProbeInfo(durationUs / 1000L, sampleRate, channels, sourceBytes);
    }
    static DecodedPcm decodeUri(Context context, Uri uri, File workDir, AudioTaskControl control) throws Exception {
        if (!workDir.exists() && !workDir.mkdirs()) throw new IOException("无法创建工作目录");
        File inputCopy = new File(workDir, "convert-source.bin");
        try (InputStream opened = context.getContentResolver().openInputStream(uri);
             BufferedInputStream in = opened == null ? null : new BufferedInputStream(opened);
             FileOutputStream out = new FileOutputStream(inputCopy)) {
            if (in == null) throw new IOException("无法读取所选音频");
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) {
                control.checkCancelled();
                out.write(buffer, 0, n);
            }
            out.getFD().sync();
        }
        File raw = new File(workDir, "convert-decoded.f32");
        AudioInfo info = isWave(inputCopy) ? decodeWave(inputCopy, raw, control) : decodeMediaCodec(inputCopy, raw, control);
        return new DecodedPcm(raw, info.sampleRate, info.frames);
    }
    static final class ImportedAudio {
        final File rawStereoFloat;
        final File sourceCopy;
        final int sampleRate;
        final long frames;
        final String baseName;
        final String sourceSha256;
        ImportedAudio(File rawStereoFloat, File sourceCopy, int sampleRate, long frames, String baseName,
                      String sourceSha256) {
            this.rawStereoFloat = rawStereoFloat;
            this.sourceCopy = sourceCopy;
            this.sampleRate = sampleRate;
            this.frames = frames;
            this.baseName = baseName;
            this.sourceSha256 = sourceSha256;
        }
    }

    static ImportedAudio importUri(Context context, Uri uri, String displayName, File workDir,
                                   AudioTaskControl control) throws Exception {
        if (!workDir.exists() && !workDir.mkdirs()) throw new IOException("无法创建工作目录");
        control.onDiagnostic("音频导入：开始复制并解码所选音轨；日志不包含音频样本");
        File inputCopy = new File(workDir, "input-source.bin");
        long expectedBytes = -1L;
        try (android.database.Cursor cursor = context.getContentResolver().query(uri,
                new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (column >= 0 && !cursor.isNull(column)) expectedBytes = cursor.getLong(column);
            }
        } catch (Exception ignored) { }
        if (expectedBytes > 0 && expectedBytes > workDir.getUsableSpace() - 8L * 1024 * 1024) {
            throw new IOException("可用存储不足，无法缓存所选音频文件");
        }
        InputStream opened = context.getContentResolver().openInputStream(uri);
        if (opened == null) throw new IOException("无法读取所选音频");
        MessageDigest sourceDigest = sha256Digest();
        try (InputStream in = new BufferedInputStream(opened);
             FileOutputStream out = new FileOutputStream(inputCopy)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            long copied = 0;
            long nextUpdate = 2L * 1024 * 1024;
            while ((n = in.read(buffer)) != -1) {
                control.checkCancelled();
                if (n > workDir.getUsableSpace() - 8L * 1024 * 1024) throw new IOException("复制音频时可用存储不足");
                out.write(buffer, 0, n);
                sourceDigest.update(buffer, 0, n);
                copied += n;
                if (expectedBytes > 0 && copied >= nextUpdate) {
                    control.onProgress("复制音频文件", 1 + (int) (3.0 * copied / expectedBytes));
                    nextUpdate = copied + 2L * 1024 * 1024;
                }
            }
            out.getFD().sync();
        }
        File raw = new File(workDir, "decoded-stereo.f32");
        AudioInfo info = isWave(inputCopy) ? decodeWave(inputCopy, raw, control) : decodeMediaCodec(inputCopy, raw, control);
        control.onDiagnostic(String.format(java.util.Locale.ROOT,
                "音频导入校验通过：文件 %.1f MB；PCM 双声道，%d Hz，%d 帧；音频内容未写入日志",
                inputCopy.length() / (1024.0 * 1024.0), info.sampleRate, info.frames));
        String sourceSha256 = toHex(sourceDigest.digest());
        String base = safeBaseName(displayName);
        return new ImportedAudio(raw, inputCopy, info.sampleRate, info.frames, base, sourceSha256);
    }

    private static final class AudioInfo {
        final int sampleRate; final long frames;
        AudioInfo(int sampleRate, long frames) { this.sampleRate = sampleRate; this.frames = frames; }
    }

    private static boolean isWave(File file) throws IOException {
        byte[] head = new byte[12];
        try (FileInputStream in = new FileInputStream(file)) {
            if (in.read(head) != head.length) return false;
        }
        return ascii(head, 0, "RIFF") && ascii(head, 8, "WAVE");
    }

    private static AudioInfo decodeWave(File source, File destination, AudioTaskControl control) throws Exception {
        try (java.io.RandomAccessFile in = new java.io.RandomAccessFile(source, "r");
             BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(destination))) {
            in.seek(12);
            int format = -1, channels = 0, sampleRate = 0, bits = 0, blockAlign = 0;
            long dataOffset = -1, dataSize = -1;
            while (in.getFilePointer() + 8 <= in.length()) {
                byte[] id = new byte[4]; in.readFully(id);
                long size = readU32(in);
                long chunkStart = in.getFilePointer();
                String chunk = new String(id, java.nio.charset.StandardCharsets.US_ASCII);
                if ("fmt ".equals(chunk)) {
                    if (size < 16) throw new IOException("WAV fmt chunk is too short");
                    format = readU16(in);
                    channels = readU16(in);
                    sampleRate = (int) readU32(in);
                    readU32(in); // byte rate
                    blockAlign = readU16(in);
                    bits = readU16(in);
                } else if ("data".equals(chunk)) {
                    dataOffset = chunkStart;
                    dataSize = Math.min(size, in.length() - chunkStart);
                }
                long next = chunkStart + size + (size & 1L);
                if (next < chunkStart || next > in.length()) break;
                in.seek(next);
                if (dataOffset >= 0 && format >= 0) break;
            }
            if (format != 1 && !(format == 3 && bits == 32)) throw new IOException("WAV 仅支持 PCM 整数或 IEEE float32");
            if (channels < 1 || channels > 2) throw new IOException("WAV 必须是单声道或双声道");
            if (sampleRate < 8_000 || sampleRate > 192_000 || dataOffset < 0 || blockAlign <= 0) throw new IOException("WAV 参数无效");
            if (!(bits == 8 || bits == 16 || bits == 24 || bits == 32)) throw new IOException("WAV 位深不支持：" + bits);
            long frames = dataSize / blockAlign;
            long requiredSpace = Math.addExact(Math.multiplyExact(frames, 2L * Float.BYTES), 8L * 1024 * 1024);
            if (destination.getUsableSpace() < requiredSpace) throw new IOException("可用存储不足，PCM 解码临时文件预计需要 " + (requiredSpace / (1024 * 1024)) + " MB");
            in.seek(dataOffset);
            int lastPct = -1;
            ByteBuffer floats = ByteBuffer.allocate(8 * 8192).order(ByteOrder.LITTLE_ENDIAN);
            // 一次读一大块再在内存里逐帧解释。
            //
            // 原来是每帧一次 readFully(rawFrame)（8 字节），而 RandomAccessFile
            // 本身不带缓冲 —— 一首四分钟的歌等于上千万次系统调用，全部时间都花在
            // 内核态进出上。进度条的表现就是「2%、3% 卡很久」，看起来像卡死，
            // 其实是在一个字节一个字节地读。改成按 8192 帧整块读，系统调用少四个数量级。
            int batchFrames = 8192;
            byte[] rawBlock = new byte[batchFrames * blockAlign];
            for (long start = 0; start < frames; ) {
                control.checkCancelled();
                floats.clear();
                int batch = (int) Math.min(batchFrames, frames - start);
                int blockBytes = batch * blockAlign;
                if (rawBlock.length < blockBytes) rawBlock = new byte[blockBytes];
                in.readFully(rawBlock, 0, blockBytes);
                ByteBuffer block = ByteBuffer.wrap(rawBlock, 0, blockBytes)
                        .order(ByteOrder.LITTLE_ENDIAN);
                for (int f = 0; f < batch; f++) {
                    float left = readSample(block, format, bits);
                    float right = channels == 1 ? left : readSample(block, format, bits);
                    floats.putFloat(finite(left)).putFloat(finite(right));
                }
                out.write(floats.array(), 0, batch * 8);
                start += batch;
                // 解码单独占 4→12 一段：原来挤在 2→4 里，一首歌几秒内就该走完的
                // 活却让进度条几十秒不动一格，观感上就是「卡住了」。
                if (frames > 0) {
                    int pct = 4 + (int) (8.0 * start / frames);
                    if (pct != lastPct) { lastPct = pct; control.onProgress("解码 PCM WAV", pct); }
                }
            }
            return new AudioInfo(sampleRate, frames);
        }
    }

    private static AudioInfo decodeMediaCodec(File source, File destination, AudioTaskControl control) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        long frames = 0;
        int sampleRate = 0;
        try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(destination))) {
            extractor.setDataSource(source.getAbsolutePath());
            int track = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; inputFormat = candidate; break; }
            }
            if (track < 0 || inputFormat == null) throw new IOException("文件中没有可解码音轨");
            long durationUs = inputFormat.containsKey(MediaFormat.KEY_DURATION) ? inputFormat.getLong(MediaFormat.KEY_DURATION) : -1L;
            int estimatedRate = inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 0;
            if (durationUs > 0 && estimatedRate > 0) {
                long estimatedFrames = Math.multiplyExact(durationUs, estimatedRate) / 1_000_000L;
                long requiredSpace = Math.addExact(Math.multiplyExact(estimatedFrames, 2L * Float.BYTES), 8L * 1024 * 1024);
                if (destination.getUsableSpace() < requiredSpace) throw new IOException("可用存储不足，PCM 解码临时文件预计需要 " + (requiredSpace / (1024 * 1024)) + " MB");
            }
            extractor.selectTrack(track);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(inputFormat, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputEnded = false, outputEnded = false;
            int channels = inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int lastPct = -1;
            while (!outputEnded) {
                control.checkCancelled();
                if (!inputEnded) {
                    // 取输入缓冲用**非阻塞**（0ms），不要 10ms 超时。
                    //
                    // 解码器刚喂满输入队列时，这里必然拿不到缓冲，于是老实等满
                    // 10ms 才返回；而循环每轮都会走到这一行。一首四分钟的歌要
                    // 输出两千多个缓冲，等于白等二三十秒——用户看到的就是进度
                    // 停在 2%、3% 不动，既不报错也没有声音。
                    // 真正该阻塞等待的是「输出缓冲」，它在下面那行等着。
                    int inputIndex = codec.dequeueInputBuffer(0);
                    if (inputIndex >= 0) {
                        ByteBuffer input = codec.getInputBuffer(inputIndex);
                        if (input == null) throw new IOException("解码器输入缓冲区不可用");
                        input.clear();
                        int size = extractor.readSampleData(input, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, extractor.getSampleTime(), extractor.getSampleFlags());
                            extractor.advance();
                        }
                    }
                }
                int outputIndex = codec.dequeueOutputBuffer(info, 10_000);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outputFormat = codec.getOutputFormat();
                    sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    if (channels < 1 || channels > 2) throw new IOException("仅支持单声道或双声道音频；此音轨声道数为 " + channels);
                } else if (outputIndex >= 0) {
                    ByteBuffer output = codec.getOutputBuffer(outputIndex);
                    if (output != null && info.size > 0) {
                        if (sampleRate == 0) sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        output.position(info.offset).limit(info.offset + info.size);
                        frames += writePcm(output.slice().order(ByteOrder.LITTLE_ENDIAN), info.size, channels, encoding, out);
                        if (durationUs > 0 && sampleRate > 0) {
                            long expectedFrames = Math.max(1L, durationUs * sampleRate / 1_000_000L);
                            int pct = 4 + (int) (8.0 * Math.min(1.0, frames / (double) expectedFrames));
                            if (pct != lastPct) { lastPct = pct; control.onProgress("MediaCodec 解码音频", pct); }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputEnded = true;
                }
            }
            if (sampleRate == 0 || frames == 0) throw new IOException("音频解码未产生 PCM 数据");
            return new AudioInfo(sampleRate, frames);
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                codec.release();
            }
            extractor.release();
        }
    }

    private static long writePcm(ByteBuffer pcm, int bytes, int channels, int encoding, BufferedOutputStream out) throws IOException {
        if (channels < 1 || channels > 2) throw new IOException("仅支持单声道或双声道音频");
        int bytesPerSample;
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT || encoding == AudioFormat.ENCODING_PCM_32BIT) bytesPerSample = 4;
        else if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) bytesPerSample = 3;
        else if (encoding == AudioFormat.ENCODING_PCM_8BIT) bytesPerSample = 1;
        else bytesPerSample = 2;
        int frameSize = bytesPerSample * channels;
        int frames = bytes / frameSize;
        byte[] outputBytes = new byte[Math.min(frames, 16 * 1024) * 8];
        ByteBuffer output = ByteBuffer.wrap(outputBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int start = 0; start < frames; ) {
            int count = Math.min(16 * 1024, frames - start);
            output.clear();
            for (int f = 0; f < count; f++) {
                float left = readPcmSample(pcm, encoding, bytesPerSample);
                float right = channels == 1 ? left : readPcmSample(pcm, encoding, bytesPerSample);
                output.putFloat(finite(left)).putFloat(finite(right));
            }
            out.write(outputBytes, 0, count * 8);
            start += count;
        }
        return frames;
    }

    private static float readPcmSample(ByteBuffer data, int encoding, int bytesPerSample) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) return data.getFloat();
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) return ((data.get() & 0xff) - 128) / 128f;
        if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
            int value = (data.get() & 0xff) | ((data.get() & 0xff) << 8) | ((data.get() & 0xff) << 16);
            if ((value & 0x800000) != 0) value |= 0xff000000;
            return value / 8388608f;
        }
        if (encoding == AudioFormat.ENCODING_PCM_32BIT) return data.getInt() / 2147483648f;
        return data.getShort() / 32768f;
    }

    private static float readSample(ByteBuffer frame, int format, int bits) throws IOException {
        if (format == 3) return frame.getFloat();
        switch (bits) {
            case 8: return ((frame.get() & 0xff) - 128) / 128f;
            case 16: return frame.getShort() / 32768f;
            case 24:
                int value = (frame.get() & 0xff) | ((frame.get() & 0xff) << 8) | ((frame.get() & 0xff) << 16);
                if ((value & 0x800000) != 0) value |= 0xff000000;
                return value / 8388608f;
            case 32: return frame.getInt() / 2147483648f;
            default: throw new IOException("Unsupported PCM bit depth");
        }
    }

    private static long readU32(java.io.RandomAccessFile in) throws IOException {
        long a = in.readUnsignedByte(), b = in.readUnsignedByte(), c = in.readUnsignedByte(), d = in.readUnsignedByte();
        return a | (b << 8) | (c << 16) | (d << 24);
    }
    private static int readU16(java.io.RandomAccessFile in) throws IOException { return in.readUnsignedByte() | (in.readUnsignedByte() << 8); }
    private static boolean ascii(byte[] bytes, int offset, String value) {
        for (int i = 0; i < value.length(); i++) if (bytes[offset + i] != (byte) value.charAt(i)) return false;
        return true;
    }
    private static float finite(float x) { return Float.isFinite(x) ? x : 0f; }
    private static MessageDigest sha256Digest() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 不可用", e); }
    }
    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }
    static String safeBaseName(String name) {
        if (name == null || name.trim().isEmpty()) return "audio";
        String n = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private AudioImporter() {}
}
