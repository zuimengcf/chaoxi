package com.meng.audio;

import android.content.Context;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Single-pass QNN inference streaming vocals and mixture-minus-vocals into public Downloads. */
final class BenchmarkAudioPipeline {
    /**
     * 进程内共享的 QNN 引擎。
     *
     * 键是「HTP 目标 + context binary 绝对路径」：换了模型或换了 SoC 变体才重建，
     * 同一份模型反复分离时直接复用已加载好的 context。
     */
    private static volatile DirectQnnEngine sharedEngineInstance;
    private static volatile String sharedEngineKey;

    private static synchronized DirectQnnEngine sharedEngine(MdxModelProfile profile, File binary)
            throws Exception {
        String key = profile.targetSummary() + "|" + profile.graphName + "|"
                + binary.getCanonicalPath() + "|" + binary.length();
        DirectQnnEngine current = sharedEngineInstance;
        if (current != null && key.equals(sharedEngineKey) && current.isLoaded()) return current;
        if (current != null) {
            // 模型或目标变了：释放旧 context 再换新的。
            current.close();
        }
        DirectQnnEngine fresh = new DirectQnnEngine();
        fresh.configureTarget(profile);
        sharedEngineInstance = fresh;
        sharedEngineKey = key;
        return fresh;
    }

    /** 服务进程退出时释放 context（由 SeparationService 兜底调用）。 */
    static synchronized void releaseSharedEngine() {
        DirectQnnEngine current = sharedEngineInstance;
        sharedEngineInstance = null;
        sharedEngineKey = null;
        if (current != null) current.close();
    }

    private interface TargetChunkSink {
        /**
         * @param startFrame 本块在源曲时间轴上的起始帧号（已扣除 MDX 的 TRIM 头部）
         */
        void write(float[] interleavedStereo, int frames, long startFrame) throws Exception;
    }

    static final class Result {
        final List<Uri> outputUris;
        final List<String> outputNames;
        final long frames;
        final String executionSummary;

        Result(List<Uri> outputUris, List<String> outputNames, long frames, String executionSummary) {
            if (outputUris == null || outputUris.size() != 2 || outputNames == null || outputNames.size() != 2) {
                throw new IllegalArgumentException("人声与伴奏输出均为必需");
            }
            this.outputUris = Collections.unmodifiableList(new ArrayList<>(outputUris));
            this.outputNames = Collections.unmodifiableList(new ArrayList<>(outputNames));
            this.frames = frames;
            this.executionSummary = executionSummary == null ? "UNVERIFIED | 后端判定为空" : executionSummary;
        }
    }

    static Result separate(Context context, Uri uri, String inputName, MdxModelProfile profile,
                           File model, AudioOutputFormat outputFormat,
                           int mp3BitrateKbps, BenchmarkMetrics metrics,
                           AudioTaskControl progress, PcmStreamSink preview) throws Exception {
        long endToEndStart = System.nanoTime();
        if (profile.demucs) throw new IllegalArgumentException("HTDemucs uses its dedicated time-domain pipeline");
        if (model == null || !model.isFile()) {
            throw new IOException("请先导入所选模型及 " + profile.targetSummary() + " Runtime");
        }
        MdxModelConfig config = new MdxModelConfig(profile);
        File work = new File(context.getCacheDir(), "audio-separation-work");
        File outputWork = new File(context.getCacheDir(), "audio-separation-output-work");
        deleteTree(work);
        deleteTree(outputWork);
        File vocalsFile = null;
        File accompanimentFile = null;
        List<Uri> publishedUris = new ArrayList<>();
        boolean outputCommitted = false;
        try {
            if (!work.mkdirs()) throw new IOException("无法创建临时音频目录");
            if (!outputWork.mkdirs()) throw new IOException("无法创建临时输出目录");
            File importedDir = new File(work, "input");
            if (!importedDir.mkdirs()) throw new IOException("无法创建导入目录");
            long audioPrepareStart = System.nanoTime();
            progress.onProgress("读取音频", 1);
            AudioImporter.ImportedAudio imported = AudioImporter.importUri(context, uri, inputName, importedDir, progress);
            SincResampler.PreparedAudio prepared = SincResampler.prepare(imported.rawStereoFloat, imported.sampleRate,
                    new File(work, "input-44100-stereo.f32"), MdxModelConfig.SAMPLE_RATE, progress);
            File audio44k = prepared.file;
            long frames = prepared.frames;
            if (!audio44k.equals(imported.rawStereoFloat)) imported.rawStereoFloat.delete();
            progress.checkCancelled();
            if (frames < config.CHUNK_SIZE / 8L) throw new IOException("音频过短，至少需要约 0.75 秒");
            metrics.audioPrepareNanos = System.nanoTime() - audioPrepareStart;

            int chunkCount = expectedChunkCount(frames, config);
            checkOutputSpace(outputWork, frames, 4, outputFormat, mp3BitrateKbps, 0L);

            progress.onProgress("分析输入峰值", 18);
            double inputPeak = peak(audio44k, frames, progress);
            float inputScale = inputPeak > MdxModelConfig.OUTPUT_MAX_PEAK
                    ? (float) (MdxModelConfig.OUTPUT_MAX_PEAK / inputPeak) : 1f;
            if (!Double.isFinite(inputPeak)) throw new IOException("输入音频峰值无效");
            progress.onDiagnostic("单遍实时推理：不创建持久 PCM/频谱缓存；QNN 完成一个分块后立即做 overlap-add，同步写入人声并以缩放后的原音减人声生成伴奏残差；输入峰值=" + inputPeak);

            vocalsFile = uniqueFile(outputWork,
                    imported.baseName + "_qnn-htp_Vocals." + outputFormat.extension);
            accompanimentFile = uniqueFile(outputWork,
                    imported.baseName + "_qnn-htp_Accompaniment." + outputFormat.extension);
            String executionSummary;
            long inferenceElapsed = 0L;
            progress.onProgress("校验模型与 Runtime", 19);
            QnnRuntimePackage.validateInstalled(context, profile);
            PrecompiledQnnPackage.Imported checkedModel = PrecompiledQnnPackage.findInstalled(context, profile);
            if (checkedModel == null || !checkedModel.binary.isFile() ||
                    !checkedModel.binarySha256.equals(profile.contextBinarySha256()) ||
                    !checkedModel.binary.getCanonicalFile().equals(model.getCanonicalFile())) {
                throw new IOException("所选 " + profile.targetSummary() + " Context Binary 未通过 profile 校验");
            }
            // 引擎跨任务复用。
            //
            // QNN context binary 的加载（建 HTP device、映射权重、编译图）是秒级的，
            // 而一次分离的推理本身往往只要几十秒。以前每个任务都 new 一个引擎、
            // 结束时 close 掉，等于每次分离都白等一遍框架加载——连续分离几首歌
            // 的体感就是「服务一直在加载」。
            // 这里改为进程内单例：模型与 HTP 目标不变就直接沿用已建好的 context。
            DirectQnnEngine engine = sharedEngine(profile, checkedModel.binary);
            BenchmarkEngine runtime = engine;
            long modelLoadStart = System.nanoTime();
            String runtimeVersion;
            if (engine.isLoaded()) {
                runtimeVersion = engine.label();
                metrics.modelLoadNanos = 0L;
                progress.onProgress("引擎已在内存，跳过框架加载", 20);
            } else {
                synchronized (engine) {
                    if (engine.isLoaded()) {
                        runtimeVersion = engine.label();
                        metrics.modelLoadNanos = 0L;
                    } else {
                        // 建 HTP device + 映射权重 + 编译图是秒级的活，
                        // 单独发一帧让进度条停在「正在加载」而不是一格不动。
                        progress.onProgress("加载 QNN 框架（HTP 上下文）", 20);
                        runtimeVersion = engine.loadModel(context, checkedModel.binary.getAbsolutePath(),
                                Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors())),
                                profile.graphName, profile.dimF, profile.dimT);
                        metrics.modelLoadNanos = System.nanoTime() - modelLoadStart;
                    }
                }
            }
            try {
                metrics.engineInfo = runtime.diagnostic();
                progress.onDiagnostic("引擎加载诊断：" + runtime.diagnostic());
                progress.onProgress(runtime.label() + " " + runtimeVersion + " 已加载", 21);

                long inferenceStart = System.nanoTime();
                long[] limitedSamples = {0L, 0L};
                progress.onDiagnostic("输出编码：" + outputFormat.label
                        + (outputFormat.usesBitrate() ? " · " + mp3BitrateKbps + " kbps" : "")
                        + " · 独立编码线程 + 4 块有界队列，推理线程写完队列即继续，不等磁盘");
                long writerOpenStart = System.nanoTime();
                AudioOutputWriter vocalsWriter = AudioOutputWriter.create(
                        vocalsFile, MdxModelConfig.SAMPLE_RATE, outputFormat, mp3BitrateKbps);
                AudioOutputWriter accompanimentWriter;
                try {
                    accompanimentWriter = AudioOutputWriter.create(
                            accompanimentFile, MdxModelConfig.SAMPLE_RATE, outputFormat, mp3BitrateKbps);
                } catch (Exception openFailure) {
                    vocalsWriter.close();
                    throw openFailure;
                }
                progress.onDiagnostic("编码器就绪：两条编码链初始化耗时 " +
                        (System.nanoTime() - writerOpenStart) / 1_000_000 + " ms");
                AsyncAudioWriter async = new AsyncAudioWriter(vocalsWriter, accompanimentWriter);
                long encodeStart = System.nanoTime();
                boolean inferOk = false;
                try {
                    inferAndWriteTarget(audio44k, frames, inputScale, config, profile,
                            runtime, async, preview, metrics, progress,
                            chunkCount, limitedSamples);
                    inferOk = true;
                } finally {
                    try {
                        async.close();
                    } catch (IOException encodeFailure) {
                        // 推理已经失败时，编码收尾错误不该掩盖原始故障
                        if (inferOk) throw encodeFailure;
                    }
                }
                long encodeElapsed = System.nanoTime() - encodeStart;
                metrics.backpressureNanos = async.backpressureMillis() * 1_000_000L;
                metrics.encodedFrames = async.enqueuedFrames();
                inferenceElapsed = System.nanoTime() - inferenceStart;
                progress.onDiagnostic("实时推理完成：分块 " + chunkCount + " 个，推理+编码墙钟 "
                        + encodeElapsed / 1_000_000 + " ms；推理线程被编码反压等待 "
                        + async.backpressureMillis() + " ms（占 "
                        + String.format(Locale.ROOT, "%.1f%%",
                        encodeElapsed > 0 ? async.backpressureMillis() * 100.0 / (encodeElapsed / 1_000_000.0) : 0.0)
                        + "），已编码 " + async.enqueuedFrames() + " 帧");
                executionSummary = runtime.executionSummary();
                if (!executionSummary.startsWith("QNN_HTP_DIRECT_OK |")) {
                    throw new IOException("QNN HTP 未返回 graphExecute 成功标记，拒绝报告为分离成功");
                }
                if (limitedSamples[0] > 0 || limitedSamples[1] > 0) {
                    progress.onDiagnostic("实时输出峰值保护：人声 " + limitedSamples[0] + " 个、伴奏残差 " +
                            limitedSamples[1] + " 个样本被限制在 ±" + MdxModelConfig.OUTPUT_MAX_PEAK +
                            "；未做整曲缓存或二次推理");
                }
            } finally {
                // 刻意不 close：QNN context 留给下一次分离复用。
            }

            long outputStart = System.nanoTime();
            publishedUris.add(PublicAudioDownloads.publish(context, vocalsFile, vocalsFile.getName()));
            publishedUris.add(PublicAudioDownloads.publish(context, accompanimentFile, accompanimentFile.getName()));
            long vocalsBytes = vocalsFile.length();
            long accompanimentBytes = accompanimentFile.length();
            boolean vocalsTempDeleted = vocalsFile.delete();
            boolean accompanimentTempDeleted = accompanimentFile.delete();
            if (!vocalsTempDeleted || !accompanimentTempDeleted) {
                progress.onDiagnostic("公共 Download 输出已校验；应用缓存中的临时编码文件将在任务结束时清理");
            }
            metrics.outputNanos += System.nanoTime() - outputStart;
            metrics.frames = frames;
            metrics.outputPath = "Download/AudioRuntimeBenchmark/" + vocalsFile.getName() + " + " +
                    accompanimentFile.getName() + " (" + vocalsBytes + "/" + accompanimentBytes + " bytes)";
            metrics.endToEndNanos = System.nanoTime() - endToEndStart;
            progress.onDiagnostic(metrics.summary(runtime.label()) + "; QNN inference wall time=" + inferenceElapsed / 1_000_000 + " ms");
            progress.onProgress("已完成：人声 + 伴奏残差（Download/AudioRuntimeBenchmark）", 100);
            List<String> outputNames = Arrays.asList(vocalsFile.getName(), accompanimentFile.getName());
            outputCommitted = true;
            return new Result(publishedUris, outputNames, frames, executionSummary);
        } catch (Exception failure) {
            if (vocalsFile != null) vocalsFile.delete();
            if (accompanimentFile != null) accompanimentFile.delete();
            if (!outputCommitted) for (Uri outputUri : publishedUris) PublicAudioDownloads.delete(context, outputUri);
            throw failure;
        } catch (Error failure) {
            if (vocalsFile != null) vocalsFile.delete();
            if (accompanimentFile != null) accompanimentFile.delete();
            if (!outputCommitted) for (Uri outputUri : publishedUris) PublicAudioDownloads.delete(context, outputUri);
            throw failure;
        } finally {
            deleteTree(work);
            deleteTree(outputWork);
        }
    }

    private static void inferAndWriteTarget(File audio, long frames, float inputScale,
                                            MdxModelConfig config, MdxModelProfile profile,
                                            BenchmarkEngine runtime, AsyncAudioWriter async,
                                            PcmStreamSink preview, BenchmarkMetrics metrics,
                                            AudioTaskControl progress, int chunkCount,
                                            long[] limitedSamples) throws Exception {
        RandomAccessFile reference = new RandomAccessFile(audio, "r");
        try {
        long pad = config.GEN_SIZE + config.TRIM - (frames % config.GEN_SIZE);
        long mixtureLength = config.TRIM + frames + pad;
        long targetEnd = config.TRIM + frames;
        float[] chunkInput = new float[config.CHUNK_SIZE * MdxModelConfig.CHANNELS];
        byte[] inputBytes = new byte[chunkInput.length * Float.BYTES];
        ByteBuffer specInBytes = ByteBuffer.allocateDirect(config.TENSOR_BYTES).order(ByteOrder.nativeOrder());
        ByteBuffer specOutBytes = ByteBuffer.allocateDirect(config.TENSOR_BYTES).order(ByteOrder.nativeOrder());
        FloatBuffer specIn = specInBytes.asFloatBuffer();
        FloatBuffer specOut = specOutBytes.asFloatBuffer();
        AudioDsp dsp = new AudioDsp(config);
        float[] chunkOutput = new float[config.CHUNK_SIZE * MdxModelConfig.CHANNELS];
        float[] accompanimentOutput = new float[config.STEP * MdxModelConfig.CHANNELS];
        byte[] referenceBytes = new byte[config.STEP * MdxModelConfig.CHANNELS * Float.BYTES];
        final long[] writerNanos = {0L};
        final long[] writtenFrames = {0L};
        // 分块内各项开销的累计计时，用来回答「除了推理，时间都被谁吃掉了」
        final long[] readNanos = {0L};
        final long[] stftNanos = {0L};
        final long[] istftNanos = {0L};
        final long[] overlapNanos = {0L};
        OverlapAdd overlap = new OverlapAdd(config, frames, MdxModelConfig.OUTPUT_MAX_PEAK,
                (samples, count, startFrame) -> {
                    int bytes = Math.multiplyExact(count, MdxModelConfig.CHANNELS * Float.BYTES);
                    reference.seek(Math.multiplyExact(writtenFrames[0], MdxModelConfig.CHANNELS * (long) Float.BYTES));
                    reference.readFully(referenceBytes, 0, bytes);
                    FloatBuffer sourceSamples = ByteBuffer.wrap(referenceBytes, 0, bytes)
                            .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                    for (int i = 0; i < count * MdxModelConfig.CHANNELS; i++) {
                        double residual = sourceSamples.get() * inputScale - samples[i];
                        accompanimentOutput[i] = safeResidualSample(residual, limitedSamples);
                    }
                    long writeStart = System.nanoTime();
                    async.write(samples, accompanimentOutput, count);
                    writerNanos[0] += System.nanoTime() - writeStart;
                    writtenFrames[0] += count;
                    if (preview != null) {
                        // 两路都递进去：由 sink 按宿主当前选中的声部决定外发哪一路。
                        // 同一时刻只播一种声部，因此不需要同时扛两份 Binder 载荷。
                        preview.enqueue(samples, count, startFrame, progress, PcmStem.VOCALS);
                        preview.enqueue(accompanimentOutput, count, startFrame, progress,
                                PcmStem.ACCOMPANIMENT);
                    }
                }, limitedSamples);
        specInBytes.clear();
        specOutBytes.clear();
        // 首次 graphExecute 要固化到 HTP 后端，往往比稳态推理慢一个量级，
        // 先把进度推到 22 再说，免得停在加载那一格像死机。
        progress.onProgress("预热推理引擎（首次执行）", 22);
        long warmupStart = System.nanoTime();
        runtime.infer(specInBytes, specOutBytes);
        metrics.warmupNanos = System.nanoTime() - warmupStart;
        progress.onDiagnostic("首个 warm-up 后引擎诊断：" + runtime.diagnostic());
        progress.onDiagnostic("首个 warm-up 后执行后端判定：" + runtime.executionSummary());

        int chunks = 0;
        try (RandomAccessFile source = new RandomAccessFile(audio, "r")) {
            for (long start = 0; start < targetEnd; start += config.STEP) {
                progress.checkCancelled();
                int actual = (int) Math.min(config.CHUNK_SIZE, mixtureLength - start);
                long readStart = System.nanoTime();
                Arrays.fill(chunkInput, 0f);
                long audioStart = start - config.TRIM;
                long firstSource = Math.max(0L, audioStart);
                long lastSource = Math.min(frames, audioStart + config.CHUNK_SIZE);
                if (lastSource > firstSource) {
                    int count = Math.toIntExact(lastSource - firstSource);
                    int chunkOffset = Math.toIntExact(firstSource - audioStart);
                    int byteCount = Math.multiplyExact(count, MdxModelConfig.CHANNELS * Float.BYTES);
                    source.seek(firstSource * MdxModelConfig.CHANNELS * Float.BYTES);
                    source.readFully(inputBytes, 0, byteCount);
                    FloatBuffer samples = ByteBuffer.wrap(inputBytes, 0, byteCount)
                            .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                    for (int i = 0; i < count; i++) {
                        chunkInput[(chunkOffset + i) * 2] = samples.get() * inputScale;
                        chunkInput[(chunkOffset + i) * 2 + 1] = samples.get() * inputScale;
                    }
                }
                long stftStart = System.nanoTime();
                readNanos[0] += stftStart - readStart;
                dsp.stft(chunkInput, specIn);
                specInBytes.position(0);
                specOutBytes.clear();
                long inferenceStart = System.nanoTime();
                stftNanos[0] += inferenceStart - stftStart;
                runtime.infer(specInBytes, specOutBytes);
                long inferenceElapsed = System.nanoTime() - inferenceStart;
                metrics.inferenceNanos += inferenceElapsed;
                metrics.chunkNanos.add(inferenceElapsed);
                progress.checkCancelled();
                specOut.position(0);
                long istftStart = System.nanoTime();
                dsp.istft(specOut, chunkOutput);
                long istftEnd = System.nanoTime();
                istftNanos[0] += istftEnd - istftStart;
                overlap.add(start, actual, chunkOutput);
                overlapNanos[0] += System.nanoTime() - istftEnd;
                chunks++;
                if (chunks == 1 || chunks % Math.max(1, chunkCount / 20) == 0 || chunks == chunkCount) {
                    int percent = 24 + (int) Math.min(64, 64.0 * chunks / chunkCount);
                    progress.onProgress(profile.displayName + " 实时推理并写入人声与伴奏残差：" + chunks + "/" + chunkCount,
                            percent);
                }
                if (chunks == 1 || chunks % Math.max(1, chunkCount / 4) == 0 || chunks == chunkCount) {
                    double chunkAudioSec = (double) config.STEP / MdxModelConfig.SAMPLE_RATE;
                    double inferMs = inferenceElapsed / 1_000_000.0;
                    double avgMs = metrics.inferenceNanos / 1_000_000.0 / chunks;
                    progress.onDiagnostic(String.format(Locale.ROOT,
                            "分块 %d/%d：本块 %.1f ms（音频 %.3f s，实时比 %.2fx）；累计均值 %.1f ms/块；"
                                    + "已编码 %d 帧；反压等待 %d ms",
                            chunks, chunkCount, inferMs, chunkAudioSec,
                            inferMs > 0 ? chunkAudioSec * 1000.0 / inferMs : 0.0,
                            avgMs, async.enqueuedFrames(), async.backpressureMillis()));
                }
            }
        }
        if (chunks != chunkCount) throw new IOException("实时推理分块数量不匹配：" + chunks + "/" + chunkCount);
        overlap.finish();
        if (writtenFrames[0] != frames) throw new IOException("伴奏残差输出帧数不完整");
        metrics.chunks = chunks;
        metrics.outputNanos += writerNanos[0];
        metrics.readNanos = readNanos[0];
        metrics.stftNanos = stftNanos[0];
        metrics.istftNanos = istftNanos[0];
        metrics.overlapNanos = overlapNanos[0];
        metrics.inferInnerNanos = metrics.inferenceNanos;
        } finally {
            reference.close();
        }
    }

    private static float safeResidualSample(double value, long[] limitedSamples) throws IOException {
        if (!Double.isFinite(value)) throw new IOException("伴奏残差重建产生非有限 PCM");
        if (value > MdxModelConfig.OUTPUT_MAX_PEAK) {
            limitedSamples[1]++;
            return MdxModelConfig.OUTPUT_MAX_PEAK;
        }
        if (value < -MdxModelConfig.OUTPUT_MAX_PEAK) {
            limitedSamples[1]++;
            return -MdxModelConfig.OUTPUT_MAX_PEAK;
        }
        return (float) value;
    }

    private static final class OverlapAdd {
        private final MdxModelConfig config;
        private final long frames;
        private final float peakLimit;
        private final TargetChunkSink sink;
        private final long targetEnd;
        private final float[] ringSum;
        private final float[] ringDivider;
        private final float[] flushSamples;
        private final long[] limitedSamples;
        private long ringBase;
        private long lastFlush;

        OverlapAdd(MdxModelConfig config, long frames, float peakLimit,
                   TargetChunkSink sink, long[] limitedSamples) {
            this.config = config;
            this.frames = frames;
            this.peakLimit = peakLimit;
            this.sink = sink;
            this.limitedSamples = limitedSamples;
            this.targetEnd = config.TRIM + frames;
            int ringCapacity = config.CHUNK_SIZE + config.STEP + 8;
            this.ringSum = new float[ringCapacity * MdxModelConfig.CHANNELS];
            this.ringDivider = new float[ringCapacity];
            this.flushSamples = new float[config.STEP * MdxModelConfig.CHANNELS];
        }

        void add(long start, int actual, float[] chunkOutput) throws Exception {
            for (int i = 0; i < actual; i++) {
                long global = start + i;
                int ring = Math.toIntExact(global - ringBase);
                if (ring < 0 || ring >= ringDivider.length) throw new IOException("Internal overlap buffer range error");
                float weight = actual > 1 ? (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (actual - 1))) : 1f;
                ringSum[ring * 2] += chunkOutput[i * 2] * weight;
                ringSum[ring * 2 + 1] += chunkOutput[i * 2 + 1] * weight;
                ringDivider[ring] += weight;
            }
            long flushEnd = Math.min(start + config.STEP, targetEnd);
            if (flushEnd > ringBase) flushRange(ringBase, flushEnd);
        }

        void finish() throws Exception {
            if (ringBase < targetEnd) flushRange(ringBase, targetEnd);
            if (lastFlush < frames) throw new IOException("目标分轨覆盖不完整");
        }

        private void flushRange(long start, long end) throws Exception {
            long writeStart = Math.max(start, config.TRIM);
            long writeEnd = Math.min(end, config.TRIM + frames);
            if (writeEnd > writeStart) {
                int count = Math.toIntExact(writeEnd - writeStart);
                if (count > flushSamples.length / MdxModelConfig.CHANNELS) {
                    throw new IOException("Overlap flush buffer too small");
                }
                int offset = 0;
                for (long global = writeStart; global < writeEnd; global++) {
                    int ring = Math.toIntExact(global - start);
                    float divider = ringDivider[ring];
                    float left = divider > 1.0e-10f ? ringSum[ring * 2] / divider : 0f;
                    float right = divider > 1.0e-10f ? ringSum[ring * 2 + 1] / divider : 0f;
                    float scaledLeft = safeOutputSample(left);
                    float scaledRight = safeOutputSample(right);
                    flushSamples[offset++] = scaledLeft;
                    flushSamples[offset++] = scaledRight;
                }
                // writeStart 是全局（含 TRIM 头部）帧号；扣掉 TRIM 后就是源曲时间轴上的位置。
                sink.write(flushSamples, count, writeStart - config.TRIM);
                lastFlush = writeEnd - config.TRIM;
            } else {
                lastFlush = Math.max(lastFlush, Math.max(0L, writeEnd - config.TRIM));
            }
            int clearCount = Math.toIntExact(end - start);
            int remaining = ringDivider.length - clearCount;
            if (remaining < 0) throw new IOException("Overlap buffer flush exceeds its capacity");
            System.arraycopy(ringSum, clearCount * 2, ringSum, 0, remaining * 2);
            System.arraycopy(ringDivider, clearCount, ringDivider, 0, remaining);
            Arrays.fill(ringSum, remaining * 2, ringSum.length, 0f);
            Arrays.fill(ringDivider, remaining, ringDivider.length, 0f);
            ringBase = end;
        }

        private float safeOutputSample(double value) throws IOException {
            if (!Double.isFinite(value)) throw new IOException("目标分轨重建产生非有限 PCM");
            if (value > peakLimit) {
                limitedSamples[0]++;
                return peakLimit;
            }
            if (value < -peakLimit) {
                limitedSamples[0]++;
                return -peakLimit;
            }
            return (float) value;
        }
    }

    private static int expectedChunkCount(long frames, MdxModelConfig config) throws IOException {
        try {
            long targetEnd = Math.addExact((long) config.TRIM, frames);
            long count = Math.addExact(targetEnd, config.STEP - 1L) / config.STEP;
            if (count <= 0 || count > Integer.MAX_VALUE) throw new IOException("音频分块数量超出支持范围");
            return (int) count;
        } catch (ArithmeticException e) {
            throw new IOException("音频分块数量溢出", e);
        }
    }

    private static double peak(File file, long frames, AudioTaskControl progress) throws Exception {
        double max = 0.0;
        byte[] bytes = new byte[64 * 1024 * MdxModelConfig.CHANNELS * Float.BYTES];
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            long done = 0;
            while (done < frames) {
                progress.checkCancelled();
                int count = (int) Math.min(64 * 1024, frames - done);
                int n = count * MdxModelConfig.CHANNELS * Float.BYTES;
                input.readFully(bytes, 0, n);
                buffer.position(0).limit(n);
                FloatBuffer values = buffer.asFloatBuffer();
                while (values.hasRemaining()) {
                    float value = values.get();
                    if (!Float.isFinite(value)) throw new IOException("音频包含非有限数值");
                    max = Math.max(max, Math.abs(value));
                }
                done += count;
            }
        }
        return max;
    }

    private static File uniqueFile(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) return file;
        int dot = name.lastIndexOf('.');
        String stem = dot >= 0 ? name.substring(0, dot) : name;
        String ext = dot >= 0 ? name.substring(dot) : "";
        int i = 2;
        while (true) {
            file = new File(dir, stem + " (" + i++ + ")" + ext);
            if (!file.exists()) return file;
        }
    }

    private static void checkOutputSpace(File outDir, long frames, int trackCount,
                                         AudioOutputFormat format, int mp3BitrateKbps,
                                         long additionalBytes) throws IOException {
        long oneTrackBytes = estimatedOutputBytes(frames, format, mp3BitrateKbps);
        long required;
        try {
            required = Math.addExact(Math.addExact(Math.multiplyExact(oneTrackBytes, trackCount), additionalBytes),
                    8L * 1024 * 1024);
        } catch (ArithmeticException e) {
            throw new IOException("输出空间估算溢出", e);
        }
        if (additionalBytes < 0 || outDir.getUsableSpace() < required) {
            throw new IOException("可用存储不足，人声、伴奏临时编码和公共输出预计至少需要 " +
                    (required / (1024 * 1024)) + " MB");
        }
    }

    private static long estimatedOutputBytes(long frames, AudioOutputFormat format,
                                             int mp3BitrateKbps) throws IOException {
        try {
            switch (format) {
                case WAV:
                    long wavBytes = Math.multiplyExact(frames, 4L);
                    if (wavBytes > 0xffff_ffffL - 36L) {
                        throw new IOException("单轨 WAV 输出会超过 4 GB RIFF 上限，请先拆分音频");
                    }
                    return wavBytes;
                case MP3:
                case M4A:
                case OPUS: {
                    if (mp3BitrateKbps != 64 && mp3BitrateKbps != 96 &&
                            mp3BitrateKbps != 128 && mp3BitrateKbps != 192 &&
                            mp3BitrateKbps != 256 && mp3BitrateKbps != 320) {
                        throw new IOException("不支持的编码码率：" + mp3BitrateKbps + " kbps");
                    }
                    long encodedBits = Math.multiplyExact(frames, (long) mp3BitrateKbps * 1000L);
                    long bitsPerSecond = (long) MdxModelConfig.SAMPLE_RATE * 8L;
                    return Math.addExact((encodedBits + bitsPerSecond - 1L) / bitsPerSecond, 7200L);
                }
                case FLAC:
                    long pcmBytes = Math.multiplyExact(frames, 6L);
                    long flacFrameOverhead = Math.multiplyExact((frames + 4095L) / 4096L, 64L);
                    return Math.addExact(Math.addExact(pcmBytes, flacFrameOverhead), 64L * 1024L);
                default:
                    throw new IOException("不支持的音频输出格式：" + format);
            }
        } catch (ArithmeticException e) {
            throw new IOException("输出空间估算溢出", e);
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteTree(child);
        }
        // These paths are exclusively created under this app's cache directory.
        file.delete();
    }
}
