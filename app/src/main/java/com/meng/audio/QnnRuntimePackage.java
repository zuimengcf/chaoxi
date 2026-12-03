package com.meng.audio;

import android.content.Context;
import android.net.Uri;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Imports the HTP runtime for the selected profile's SoC variant from a user-selected ZIP.
 *
 * The required .so files and their pinned SHA-256 hashes come from the XML catalog
 * (QnnTargetCatalog), so this class supports v69/v73/v75/v79/v81 instead of only v73.
 */
final class QnnRuntimePackage {
    private static final long MAX_EXPANDED_BYTES = 128L * 1024 * 1024;
    private static final long RESERVE_BYTES = 256L * 1024 * 1024;

    static final class Imported {
        final File directory;
        Imported(File directory) { this.directory = directory; }
    }

    private QnnRuntimePackage() { }

    /** Runtime directory is per HTP arch so different SoC targets don't clash. */
    static File runtimeDirectory(Context context, int htpArch) {
        return new File(new File(context.getFilesDir(), "qnn-runtime"), "htp-v" + htpArch);
    }

    static boolean isPresent(Context context, MdxModelProfile profile) {
        File directory = runtimeDirectory(context, profile.htpArch());
        for (String name : profile.runtimeFiles()) {
            File file = new File(directory, name);
            if (!file.isFile() || file.length() == 0) return false;
        }
        return true;
    }

    static Imported importExternal(Context context, MdxModelProfile profile, Uri uri) throws Exception {
        if (profile == null) throw new IllegalArgumentException("未选择模型 profile");
        if (uri == null) throw new IllegalArgumentException("未选择 Runtime ZIP");
        File root = runtimeDirectory(context, profile.htpArch()).getParentFile();
        if (root == null) throw new IllegalStateException("无法定位应用私有 Runtime 目录");
        if (!root.exists() && !root.mkdirs()) throw new IllegalStateException("无法创建应用私有 Runtime 目录");

        File stage = new File(root, "runtime-stage-v" + profile.htpArch());
        File installed = runtimeDirectory(context, profile.htpArch());
        File backup = new File(root, "runtime-previous-v" + profile.htpArch());
        if (!deleteRecursively(stage) || !deleteRecursively(backup)) {
            throw new IllegalStateException("无法清理上次 Runtime 导入暂存目录");
        }
        if (!stage.mkdirs()) throw new IllegalStateException("无法创建 Runtime 暂存目录");

        Set<String> seen = new HashSet<>();
        long expanded = 0;
        int entries = 0;
        boolean committed = false;
        String[] required = profile.runtimeFiles();
        try (InputStream source = context.getContentResolver().openInputStream(uri)) {
            if (source == null) throw new IllegalStateException("无法打开所选 Runtime ZIP");
            try (ZipInputStream input = new ZipInputStream(new BufferedInputStream(source))) {
                ZipEntry entry;
                while ((entry = input.getNextEntry()) != null) {
                    if (++entries > 16) throw new IllegalArgumentException("Runtime ZIP 条目过多");
                    String name = entry.getName();
                    if (entry.isDirectory() || name == null || name.isEmpty() || name.contains("/") ||
                            name.contains("\\") || name.equals(".") || name.equals("..")) {
                        throw new IllegalArgumentException("Runtime ZIP 必须在根目录直接放置四个 .so 文件，不接受子目录");
                    }
                    String expectedHash = profile.runtimeSha256(name);
                    if (expectedHash == null) {
                        throw new IllegalArgumentException("Runtime ZIP 含非目标文件：" + name +
                                "。该 ZIP 应匹配所选 SoC 的 HTP v" + profile.htpArch() + " Runtime。");
                    }
                    if (!seen.add(name)) throw new IllegalArgumentException("Runtime ZIP 含重复文件：" + name);
                    File outputFile = new File(stage, name);
                    String actualHash = copyEntryAndHash(input, outputFile, MAX_EXPANDED_BYTES - expanded);
                    expanded += outputFile.length();
                    if (expanded > MAX_EXPANDED_BYTES) throw new IllegalArgumentException("Runtime ZIP 解压后超过 128 MiB 安全上限");
                    if (!expectedHash.equalsIgnoreCase(actualHash)) {
                        throw new IllegalArgumentException(name + " SHA-256 不匹配；请使用此版本提供的 HTP v" + profile.htpArch() + " Runtime 包");
                    }
                    if (!outputFile.setReadOnly()) throw new IllegalStateException("无法将导入的 native library 设为只读：" + name);
                    input.closeEntry();
                }
            }

            for (String requiredName : required) {
                if (!seen.contains(requiredName)) throw new IllegalArgumentException("Runtime ZIP 缺少必需文件：" + requiredName);
            }
            if (seen.size() != required.length) throw new IllegalArgumentException("Runtime ZIP 文件集合不符合所选 SoC 的 HTP 要求");

            if (installed.exists() && !installed.renameTo(backup)) {
                throw new IllegalStateException("无法暂存先前导入的 Runtime 目录");
            }
            if (!stage.renameTo(installed)) {
                if (backup.exists()) backup.renameTo(installed);
                throw new IllegalStateException("无法提交已校验的 Runtime 文件");
            }
            committed = true;
            if (!deleteRecursively(backup)) throw new IllegalStateException("Runtime 已安装，但无法清理旧暂存目录");
            validateInstalled(context, profile);
            return new Imported(installed);
        } finally {
            if (!committed) deleteRecursively(stage);
            if (backup.exists() && !installed.exists()) backup.renameTo(installed);
        }
    }

    static void validateInstalled(Context context, MdxModelProfile profile) throws Exception {
        File directory = runtimeDirectory(context, profile.htpArch());
        if (!directory.isDirectory()) throw new IllegalStateException("尚未导入 QNN Runtime ZIP（HTP v" + profile.htpArch() + "）");
        for (String name : profile.runtimeFiles()) {
            File file = new File(directory, name);
            if (!file.isFile() || file.length() == 0) throw new IllegalStateException("缺少外部 Runtime 文件：" + name);
            String actual = cachedSha256(file);
            String expected = profile.runtimeSha256(name);
            if (expected == null || !expected.equalsIgnoreCase(actual)) {
                throw new IllegalStateException(name + " SHA-256 与所选 SoC 的 HTP v" + profile.htpArch() + " Runtime 不匹配");
            }
            if (file.canWrite()) throw new IllegalStateException(name + " 不是只读文件；拒绝从可写 native library 加载");
        }
    }

    private static String copyEntryAndHash(InputStream input, File destination, long remainingLimit) throws Exception {
        if (remainingLimit <= 0) throw new IllegalArgumentException("Runtime ZIP 解压数据超过安全上限");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long copied = 0;
        File parent = destination.getParentFile();
        byte[] buffer = new byte[128 * 1024];
        try (FileOutputStream raw = new FileOutputStream(destination);
             BufferedOutputStream output = new BufferedOutputStream(raw)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                copied += count;
                if (copied > remainingLimit || copied > MAX_EXPANDED_BYTES) {
                    throw new IllegalArgumentException("Runtime ZIP 解压数据超过 128 MiB 安全上限");
                }
                if (parent.getUsableSpace() < RESERVE_BYTES + count) {
                    throw new IllegalStateException("可用存储不足；导入时保留至少 256 MiB 空间");
                }
                digest.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            output.flush();
            raw.getFD().sync();
        }
        return hex(digest.digest());
    }

    /**
     * 带缓存的 SHA-256。
     *
     * Runtime 是几个几十 MB 的 .so，一次完整哈希要读十几 MB 到上百 MB 磁盘。
     * validateInstalled 每次任务会被调用两次（就绪探测一次、推理前校验一次），
     * 等于每分离一首歌就白读几十 MB —— 这就是「框架加载慢」里最不该有的那部分。
     * 键带路径+大小+修改时间，文件一换就自动失效，校验强度不变。
     */
    private static final java.util.Map<String, String> SHA_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String cachedSha256(File file) throws Exception {
        String key = file.getCanonicalPath() + "|" + file.length() + "|" + file.lastModified();
        String cached = SHA_CACHE.get(key);
        if (cached != null) return cached;
        String digest = sha256(file);
        SHA_CACHE.clear();
        SHA_CACHE.put(key, digest);
        return digest;
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }

    private static boolean deleteRecursively(File file) {
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children == null) return false;
            for (File child : children) if (!deleteRecursively(child)) return false;
        }
        return file.delete();
    }
}