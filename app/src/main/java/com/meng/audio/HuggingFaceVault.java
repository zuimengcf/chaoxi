package com.meng.audio;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 「实验性」一键下载：从 Hugging Face 拉取当前设备所需的模型与 QNN Runtime。
 *
 * 直连 huggingface.co 在部分网络环境下不可达，因此支持切换到 hf-mirror.com 镜像。
 * 下载到应用缓存后，直接交给已有的导入流程（会做 SHA-256 校验），不绕过任何安全校验。
 */
final class HuggingFaceVault {
    private static final String TAG = "ChaoxiHF";

    /** 仓库标识（模型与 Runtime 同仓，按目录区分）。 */
    private static final String REPO = "zuimengqm/chaoxi-uvr-qnn";
    /** Runtime 在仓库中的固定名称。 */
    private static final String RUNTIME_ZIP = "QNN_2.52.0_runtime.zip";

    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    /** 下载源。 */
    enum Source {
        OFFICIAL("huggingface.co", "官方"),
        MIRROR("hf-mirror.com", "镜像");

        final String host;
        final String label;

        Source(String host, String label) {
            this.host = host;
            this.label = label;
        }

        String baseUrl() {
            return "https://" + host;
        }
    }

    /** 下载进度回调。 */
    interface Progress {
        void onProgress(String stage, long downloaded, long total);
    }

    private HuggingFaceVault() { }

    /** 当前 profile 对应的模型 ZIP 在仓库中的相对路径。 */
    static String modelPath(MdxModelProfile profile) {
        String soc = profile.socLabel();
        String arch = String.valueOf(profile.htpArch());
        return "models/" + soc + "_HTP_v" + arch + "/"
                + profile.graphName + "_" + soc + "_HTP_v" + arch + "_model.zip";
    }

    /** 当前 profile 对应的 Runtime ZIP 在仓库中的相对路径。 */
    static String runtimePath(MdxModelProfile profile) {
        return "runtimes/HTP_v" + profile.htpArch() + "/" + RUNTIME_ZIP;
    }

    static String fileUrl(Source source, String repoPath) {
        return source.baseUrl() + "/" + REPO + "/resolve/main/" + repoPath;
    }

    /**
     * 下载指定路径到缓存文件。
     *
     * @return 下载得到的本地文件（调用方负责导入与清理）
     */
    static File download(Context context, Source source, String repoPath,
                         String stageLabel, Progress progress) throws IOException {
        File dir = new File(context.getCacheDir(), "hf-download");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建下载缓存目录");
        }
        String fileName = repoPath.substring(repoPath.lastIndexOf('/') + 1);
        File target = new File(dir, fileName);
        File partial = new File(dir, fileName + ".part");
        if (partial.exists() && !partial.delete()) {
            throw new IOException("无法清理上次未完成的下载");
        }

        String url = fileUrl(source, repoPath);
        Log.d(TAG, "download " + url);
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", "chaoxi-android/" + userAgentTag());
            connection.setRequestProperty("Accept", "*/*");
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code + "（" + stageLabel + "下载失败，换个下载源试试）");
            }
            long total = contentLength(connection);
            long written = 0;
            try (InputStream input = new BufferedInputStream(connection.getInputStream(), 64 * 1024);
                 FileOutputStream output = new FileOutputStream(partial)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                long lastReport = 0L;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    written += read;
                    if (progress != null && written - lastReport >= 512 * 1024) {
                        lastReport = written;
                        progress.onProgress(stageLabel, written, total);
                    }
                }
                output.flush();
            }
            if (total > 0 && written != total) {
                throw new IOException("下载不完整（" + written + "/" + total + " 字节）");
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("无法覆盖已存在的缓存文件");
            }
            if (!partial.renameTo(target)) {
                throw new IOException("无法提交下载文件");
            }
            if (progress != null) progress.onProgress(stageLabel, target.length(), target.length());
            return target;
        } finally {
            partial.delete();
            if (connection != null) connection.disconnect();
        }
    }

    /** 下载并导入模型（导入时会校验 SHA-256 与目标绑定）。 */
    static void downloadAndImportModel(Context context, MdxModelProfile profile,
                                       Source source, Progress progress) throws Exception {
        String path = modelPath(profile);
        File file = download(context, source, path, "模型", progress);
        try {
            PrecompiledQnnPackage.importExternal(context, profile, Uri.fromFile(file), file.getName());
        } finally {
            if (file.exists()) file.delete();
        }
    }

    /** 下载并导入 Runtime（导入时会逐个 .so 校验 SHA-256）。 */
    static void downloadAndImportRuntime(Context context, MdxModelProfile profile,
                                         Source source, Progress progress) throws Exception {
        String path = runtimePath(profile);
        File file = download(context, source, path, "Runtime", progress);
        try {
            QnnRuntimePackage.importExternal(context, profile, Uri.fromFile(file));
            QnnRuntimePackage.validateInstalled(context, profile);
        } finally {
            if (file.exists()) file.delete();
        }
    }

    private static long contentLength(HttpURLConnection connection) {
        long length = -1L;
        try {
            length = connection.getContentLengthLong();
        } catch (Exception ignored) { }
        if (length > 0) return length;
        String header = connection.getHeaderField("Content-Length");
        if (header != null) {
            try { return Long.parseLong(header.trim()); } catch (NumberFormatException ignored) { }
        }
        return -1L;
    }

    private static String userAgentTag() {
        String release = android.os.Build.VERSION.RELEASE;
        return release == null || release.isEmpty() ? "unknown" : release;
    }
}
