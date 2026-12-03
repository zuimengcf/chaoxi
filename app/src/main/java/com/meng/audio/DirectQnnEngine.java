package com.meng.audio;

import android.content.Context;
import android.os.Build;
import java.nio.ByteBuffer;

/**
 * Direct QNN C API loader for the externally imported runtime and context files
 * bound to the selected profile's SoC variant (HTP v69/v73/v75/v79/v81).
 */
final class DirectQnnEngine implements BenchmarkEngine {
    private static volatile boolean nativeLibraryLoaded;
    private static final Object NATIVE_LOAD_LOCK = new Object();

    private long nativeHandle;
    private int successfulQnnCalls;
    private int htpArch;
    private int expectedSoc;
    private String targetLabel = "";
    private String diagnostic = "QNN_DIRECT_UNVERIFIED | 尚未初始化；CPU_SESSION=disabled; fallback=none";
    private String summary = "UNVERIFIED | 尚未执行 QNN HTP graphExecute；CPU_SESSION=disabled; fallback=none";

    @Override public String id() { return "qnn-direct"; }
    @Override public String label() { return "QNN HTP v" + htpArch + " direct C API"; }

    @Override
    public String loadModel(Context context, String modelPath, int intraOpThreads, String graphName,
                            int dimF, int dimT) throws Exception {
        close();
        successfulQnnCalls = 0;
        // These are populated by the caller via the catalog; default to SM8550/HTP v73 fallback
        // only when unset, but the pipeline passes explicit values.
        diagnostic = "QNN_DIRECT_UNVERIFIED | 尚未初始化；CPU_SESSION=disabled; fallback=none";
        summary = "UNVERIFIED | 尚未执行 QNN HTP graphExecute；CPU_SESSION=disabled; fallback=none";
        try {
            ensureNativeLibraryLoaded();
            nativeHandle = nativeCreate(modelPath, QnnRuntimePackage.runtimeDirectory(context, htpArch).getAbsolutePath(),
                    graphName, dimF, dimT, htpArch, expectedSoc);
            if (nativeHandle == 0) throw new IllegalStateException("nativeCreate 返回空 QNN handle");
            String nativeInfo = nativeDescribe(nativeHandle);
            diagnostic = "QNN_DIRECT_CONTEXT_READY | device=" + Build.MANUFACTURER + "/" + Build.MODEL +
                    "; binary_target_soc=" + expectedSoc + "; htp_arch=v" + htpArch +
                    "; device_config=default(nullptr); CPU_SESSION=disabled; fallback=none; " + nativeInfo;
            summary = "UNVERIFIED | QNN HTP context 已创建；等待首个 warm-up graphExecute；CPU_SESSION=disabled; fallback=none";
            return "QNN HTP v" + htpArch + " direct C API";
        } catch (Exception e) {
            throw initializationFailure(e);
        } catch (LinkageError e) {
            throw initializationFailure(e);
        }
    }

    /** 当前是否已持有一个可用的 QNN context；共享引擎据此决定是否跳过加载。 */
    synchronized boolean isLoaded() {
        return nativeHandle != 0;
    }

    /** Bind the target (SoC + HTP arch) before loadModel; called by the pipeline. */
    void configureTarget(MdxModelProfile profile) {
        this.htpArch = profile.htpArch();
        this.expectedSoc = profile.socModel();
        this.targetLabel = profile.targetSummary();
    }

    private static void ensureNativeLibraryLoaded() {
        if (nativeLibraryLoaded) return;
        synchronized (NATIVE_LOAD_LOCK) {
            if (!nativeLibraryLoaded) {
                System.loadLibrary("qnn_direct");
                nativeLibraryLoaded = true;
            }
        }
    }

    @Override
    public void infer(ByteBuffer input, ByteBuffer output) throws Exception {
        if (nativeHandle == 0) {
            IllegalStateException e = new IllegalStateException("QNN HTP context 尚未加载");
            summary = "QNN_RUNTIME_FAILURE_NO_CPU | " + concise(e) + "; CPU_SESSION=disabled; fallback=none";
            diagnostic = summary;
            throw e;
        }
        input.position(0);
        output.position(0);
        try {
            nativeRun(nativeHandle, input, output);
            successfulQnnCalls++;
            if (successfulQnnCalls == 1) {
                summary = "QNN_HTP_DIRECT_OK | 预编译 context 的 HTP backend graphExecute 首次返回 QNN_SUCCESS；" +
                        "CPU_SESSION=disabled; fallback=none；这表示 QNN API 调用成功，不单独等同于硬件利用率测量";
            } else {
                summary = "QNN_HTP_DIRECT_OK | HTP graphExecute 成功次数=" + successfulQnnCalls +
                        "; CPU_SESSION=disabled; fallback=none；非硬件利用率测量";
            }
        } catch (Exception e) {
            throw executionFailure(e);
        } catch (LinkageError e) {
            throw executionFailure(e);
        }
    }

    private IllegalStateException initializationFailure(Throwable error) {
        releaseNativeHandle();
        String reason = concise(error);
        diagnostic = "QNN_INIT_FAILED_NO_CPU | backend=HTP(6); binary_target_soc=" + expectedSoc + "; htp_arch=v" + htpArch +
                "; device_config=default(nullptr); " +
                "CPU_SESSION=disabled; fallback=none; cause=" + reason;
        summary = diagnostic;
        return new IllegalStateException("QNN HTP 初始化失败；CPU session 未启动；没有 CPU 降级。" + reason, error);
    }

    private IllegalStateException executionFailure(Throwable error) {
        String reason = concise(error);
        diagnostic = "QNN_GRAPH_EXECUTION_FAILED_NO_CPU | backend=HTP(6); binary_target_soc=" + expectedSoc +
                "; htp_arch=v" + htpArch + "; " +
                "successful_calls=" + successfulQnnCalls + "; CPU_SESSION=disabled; fallback=none; cause=" + reason;
        summary = diagnostic;
        return new IllegalStateException("QNN HTP graphExecute 失败；本次任务中止，CPU session 未启动。" + reason, error);
    }

    private void releaseNativeHandle() {
        if (nativeHandle != 0) {
            try { nativeDestroy(nativeHandle); } catch (LinkageError ignored) { }
            nativeHandle = 0;
        }
    }

    @Override public String diagnostic() { return diagnostic; }
    @Override public String executionSummary() { return summary; }

    @Override
    public void close() {
        releaseNativeHandle();
    }

    private static String concise(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() +
                (message == null || message.trim().isEmpty() ? "" : ": " + message);
    }

    private static native long nativeCreate(String binaryPath, String runtimeDirectory, String graphName,
                                            int dimF, int dimT, int htpArch, int expectedSocModel);
    private static native String nativeDescribe(long nativeHandle);
    private static native void nativeRun(long nativeHandle, ByteBuffer input, ByteBuffer output);
    private static native void nativeDestroy(long nativeHandle);
}