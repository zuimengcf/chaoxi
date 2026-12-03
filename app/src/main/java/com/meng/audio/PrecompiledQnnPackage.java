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
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Imports user-provided QNN Context Binary files; no model is read from APK assets.
 *
 * Context Binary file name and SHA-256 are bound to the selected profile's SoC variant
 * (from assets/qnn_targets.xml), so this supports SM8450/SM8475/SM8550/SM8650/SM8750/SM8850.
 * The UVR model ZIP (with license/context-info/README) is unpacked and its raw .bin selected.
 */
final class PrecompiledQnnPackage {
    private static final long MAX_BYTES = 200L * 1024 * 1024;
    private static final long MAX_WRAPPER_BYTES = 16L * 1024 * 1024;
    private static final long RESERVE_BYTES = 256L * 1024 * 1024;

    static final class Imported {
        final File model;
        final File binary;
        final String packageSha256;
        final String modelSha256;
        final String binarySha256;

        Imported(File model, File binary, String packageSha256, String modelSha256, String binarySha256) {
            this.model = model;
            this.binary = binary;
            this.packageSha256 = packageSha256;
            this.modelSha256 = modelSha256;
            this.binarySha256 = binarySha256;
        }
    }

    private PrecompiledQnnPackage() { }

    static Imported importExternal(Context context, MdxModelProfile profile, Uri uri, String sourceName) throws Exception {
        if (profile == null || uri == null) throw new IllegalArgumentException("未选择模型文件或模型 profile");
        String name = sourceName == null ? "" : sourceName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".zip")) {
            return importModelPackageZip(context, profile, uri);
        }
        return importRawContextBinary(context, profile, uri);
    }

    static Imported findInstalled(Context context, MdxModelProfile profile) throws Exception {
        File directory = modelDirectory(context, profile);
        File binary = new File(directory, profile.contextBinaryFileName());
        if (!binary.isFile()) throw new IllegalStateException("尚未导入 " + profile.displayName + " Context Binary");
        // 同一个 context binary 在重复分离时不再重算 SHA-256。
        // 模型文件几十 MB，每次任务都完整哈希一遍纯属白烧 CPU；
        // 用「路径 + 大小 + 修改时间」做键，文件一旦变化就自动失效，校验强度不降。
        String binarySha = cachedSha256(binary);
        if (!profile.contextBinarySha256().equalsIgnoreCase(binarySha)) {
            throw new IllegalStateException(profile.displayName + " Context Binary SHA-256 不匹配");
        }
        return new Imported(null, binary, null, null, binarySha);
    }

    private static final java.util.Map<String, String> SHA_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 带缓存的 SHA-256：键包含大小与修改时间，文件被替换后会重新计算。 */
    private static String cachedSha256(File file) throws Exception {
        String key = file.getCanonicalPath() + "|" + file.length() + "|" + file.lastModified();
        String cached = SHA_CACHE.get(key);
        if (cached != null) return cached;
        String digest = sha256(file);
        SHA_CACHE.clear();
        SHA_CACHE.put(key, digest);
        return digest;
    }

    private static Imported importRawContextBinary(Context context, MdxModelProfile profile, Uri uri) throws Exception {
        File directory = modelDirectory(context, profile);
        if (!directory.exists() && !directory.mkdirs()) throw new IllegalStateException("无法创建应用私有模型目录");
        File destination = new File(directory, profile.contextBinaryFileName());
        File stage = new File(directory, profile.contextBinaryFileName() + ".partial");
        File backup = new File(directory, profile.contextBinaryFileName() + ".previous");
        if (stage.exists() && !stage.delete()) throw new IllegalStateException("无法清理上次 Context Binary 暂存文件");
        if (backup.exists() && !backup.delete()) throw new IllegalStateException("无法清理上次 Context Binary 备份文件");

        String actualSha;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            actualSha = copyAndHash(input, stage, MAX_BYTES);
        } catch (Exception e) {
            stage.delete();
            throw e;
        }
        if (!profile.contextBinarySha256().equalsIgnoreCase(actualSha)) {
            stage.delete();
            throw new IllegalArgumentException(profile.displayName + " Context Binary SHA-256 不匹配；需要 " +
                    profile.targetSummary() + " 对应的 .bin");
        }
        if (!stage.setReadOnly()) {
            stage.delete();
            throw new IllegalStateException("无法将导入的 Context Binary 设为只读");
        }
        if (destination.exists() && !destination.renameTo(backup)) {
            stage.delete();
            throw new IllegalStateException("无法暂存先前导入的 Context Binary");
        }
        if (!stage.renameTo(destination)) {
            if (backup.exists()) backup.renameTo(destination);
            stage.delete();
            throw new IllegalStateException("无法提交已校验的 Context Binary");
        }
        if (backup.exists() && !backup.delete()) throw new IllegalStateException("模型已导入，但无法清理上一版 Context Binary");
        return new Imported(null, destination, null, null, actualSha);
    }

    /**
     * Unpacks a model ZIP that directly contains the Context Binary (.bin), optional license,
     * context-info.json and README.txt, then imports the .bin. Used for both the UVR package
     * (per-SoC) and any future model that ships as a ZIP with a raw context binary.
     */
    private static Imported importModelPackageZip(Context context, MdxModelProfile profile, Uri uri) throws Exception {
        File models = new File(context.getFilesDir(), "models");
        if (!models.exists() && !models.mkdirs()) throw new IllegalStateException("无法创建应用私有模型目录");
        File archive = new File(models, profile.id + "-import.zip.partial");
        if (archive.exists() && !archive.delete()) throw new IllegalStateException("无法清理上次导入的模型 ZIP");
        String archiveSha;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            archiveSha = copyAndHash(input, archive, MAX_BYTES);
        } catch (Exception e) {
            archive.delete();
            throw e;
        }

        File stage = new File(models, profile.id + ".stage");
        File installed = modelDirectory(context, profile);
        File backup = new File(models, profile.id + ".previous");
        if (!deleteRecursively(stage) || !deleteRecursively(backup)) {
            archive.delete();
            throw new IllegalStateException("无法清理上次模型 ZIP 导入暂存目录");
        }
        if (!stage.mkdirs()) {
            archive.delete();
            throw new IllegalStateException("无法创建模型 ZIP 暂存目录");
        }

        File binary = null;
        long expanded = 0;
        int entries = 0;
        try (ZipInputStream input = new ZipInputStream(new BufferedInputStream(new FileInputStream(archive)))) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                if (++entries > 16) throw new IllegalArgumentException("模型 ZIP 条目过多");
                String name = entry.getName();
                if (entry.isDirectory() || name == null || name.contains("/") || name.contains("\\") ||
                        name.equals(".") || name.equals("..")) {
                    throw new IllegalArgumentException("模型 ZIP 必须在根目录直接包含 Context Binary 与配套文件");
                }
                if (name.equals(profile.contextBinaryFileName())) {
                    if (binary != null) throw new IllegalArgumentException("模型 ZIP 含重复 Context Binary");
                    binary = new File(stage, name);
                    long remaining = MAX_BYTES - expanded;
                    copyZipEntry(input, binary, remaining);
                    expanded += binary.length();
                } else {
                    // License / context-info / README etc. are carried through but not required by the app.
                    File aux = new File(stage, name);
                    long remaining = MAX_BYTES - expanded;
                    copyZipEntry(input, aux, remaining);
                    expanded += aux.length();
                }
                input.closeEntry();
            }
        } catch (Exception e) {
            deleteRecursively(stage);
            archive.delete();
            throw e;
        }

        try {
            if (binary == null) throw new IllegalArgumentException("模型 ZIP 缺少 Context Binary：" + profile.contextBinaryFileName());
            if (binary.length() == 0 || binary.length() > MAX_BYTES) throw new IllegalArgumentException("Context Binary 大小不合理");
            String binarySha = sha256(binary);
            if (!profile.contextBinarySha256().equalsIgnoreCase(binarySha)) {
                throw new IllegalArgumentException(profile.displayName + " Context Binary SHA-256 不匹配；需要 " +
                        profile.targetSummary() + " 对应的 .bin");
            }
            if (!binary.setReadOnly()) throw new IllegalStateException("无法将导入的 Context Binary 设为只读");

            if (installed.exists() && !installed.renameTo(backup)) throw new IllegalStateException("无法暂存先前导入的模型");
            if (!stage.renameTo(installed)) {
                if (backup.exists()) backup.renameTo(installed);
                throw new IllegalStateException("无法提交已校验的模型");
            }
            if (!deleteRecursively(backup)) throw new IllegalStateException("模型已导入，但无法清理上一版模型");
            return new Imported(null, new File(installed, profile.contextBinaryFileName()),
                    archiveSha, null, binarySha);
        } catch (Exception e) {
            deleteRecursively(stage);
            if (backup.exists() && !installed.exists()) backup.renameTo(installed);
            throw e;
        } finally {
            archive.delete();
        }
    }

    private static File modelDirectory(Context context, MdxModelProfile profile) {
        return new File(new File(context.getFilesDir(), "models"), profile.id);
    }

    private static String copyAndHash(InputStream source, File destination, long maximumBytes) throws Exception {
        if (source == null) throw new IllegalStateException("无法打开所选模型文件");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long copied = 0;
        File parent = destination.getParentFile();
        try (InputStream input = source; FileOutputStream raw = new FileOutputStream(destination);
             BufferedOutputStream output = new BufferedOutputStream(raw)) {
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                copied += count;
                if (copied > maximumBytes) throw new IllegalArgumentException("模型文件超过 200 MiB 安全上限");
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

    private static void copyZipEntry(InputStream input, File destination, long maximumBytes) throws Exception {
        if (maximumBytes <= 0) throw new IllegalArgumentException("模型 ZIP 解压后超过 200 MiB 安全上限");
        long copied = 0;
        File parent = destination.getParentFile();
        try (FileOutputStream raw = new FileOutputStream(destination); BufferedOutputStream output = new BufferedOutputStream(raw)) {
            byte[] buffer = new byte[128 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                copied += count;
                if (copied > maximumBytes) throw new IllegalArgumentException("模型 ZIP 解压后超过 200 MiB 安全上限");
                if (parent.getUsableSpace() < RESERVE_BYTES + count) {
                    throw new IllegalStateException("可用存储不足；导入时保留至少 256 MiB 空间");
                }
                output.write(buffer, 0, count);
            }
            output.flush();
            raw.getFD().sync();
        }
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