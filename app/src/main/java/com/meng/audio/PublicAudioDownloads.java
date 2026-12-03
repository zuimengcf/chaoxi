package com.meng.audio;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Publishes completed audio files into the user's public Downloads folder. */
final class PublicAudioDownloads {
    private static final String RELATIVE_DIRECTORY =
            Environment.DIRECTORY_DOWNLOADS + "/AudioRuntimeBenchmark/";

    /** 产物在公共 Download 下的子目录名，供清单页复用。 */
    static String directoryName() {
        return "AudioRuntimeBenchmark";
    }

    private PublicAudioDownloads() { }

    static Uri publish(Context context, File source, String requestedName) throws IOException {
        if (source == null || !source.isFile() || source.length() <= 0L) {
            throw new IOException("待发布的音频文件不存在或为空");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return publishWithMediaStore(context, source, requestedName);
        }
        return publishLegacy(context, source, requestedName);
    }

    static void delete(Context context, Uri uri) {
        if (uri == null) return;
        try {
            context.getContentResolver().delete(uri, null, null);
        } catch (Exception ignored) { }
    }

    private static Uri publishWithMediaStore(Context context, File source, String requestedName)
            throws IOException {
        String displayName = uniqueMediaStoreName(context, requestedName);
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType(displayName));
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIRECTORY);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        Uri item = context.getContentResolver().insert(collection, values);
        if (item == null) throw new IOException("无法在公共 Download 目录创建音频文件");
        boolean published = false;
        try {
            long copied = copyToContentUri(context, source, item);
            if (copied != source.length()) throw new IOException("公共 Download 文件写入长度校验失败");

            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (context.getContentResolver().update(item, ready, null, null) != 1) {
                throw new IOException("无法完成公共 Download 文件发布");
            }
            verifyMediaStoreSize(context, item, source.length());
            published = true;
            return item;
        } finally {
            if (!published) delete(context, item);
        }
    }

    private static Uri publishLegacy(Context context, File source, String requestedName)
            throws IOException {
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File outputDirectory = new File(downloads, "AudioRuntimeBenchmark");
        if (!outputDirectory.isDirectory() && !outputDirectory.mkdirs() && !outputDirectory.isDirectory()) {
            throw new IOException("无法创建公共 Download/AudioRuntimeBenchmark 目录");
        }
        File destination = uniqueFile(outputDirectory, requestedName);
        try {
            copyToFile(source, destination);
            if (destination.length() != source.length()) throw new IOException("公共 Download 文件写入长度校验失败");
            android.media.MediaScannerConnection.scanFile(context,
                    new String[]{destination.getAbsolutePath()}, new String[]{mimeType(destination.getName())}, null);
            return FileProvider.getUriForFile(context, context.getPackageName() + ".files", destination);
        } catch (Exception failure) {
            if (destination.exists()) destination.delete();
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("无法发布到公共 Download 目录", failure);
        }
    }

    private static long copyToContentUri(Context context, File source, Uri destination) throws IOException {
        long copied = 0L;
        try (InputStream input = new FileInputStream(source);
             OutputStream output = context.getContentResolver().openOutputStream(destination, "w")) {
            if (output == null) throw new IOException("系统未提供公共 Download 写入流");
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
                copied += count;
            }
            output.flush();
        }
        return copied;
    }

    private static void copyToFile(File source, File destination) throws IOException {
        try (InputStream input = new FileInputStream(source);
             FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
            output.getFD().sync();
        }
    }

    private static void verifyMediaStoreSize(Context context, Uri item, long expectedBytes) throws IOException {
        try (Cursor cursor = context.getContentResolver().query(item,
                new String[]{MediaStore.MediaColumns.SIZE}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("公共 Download 输出不可读取");
            int column = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE);
            if (column >= 0 && !cursor.isNull(column) && cursor.getLong(column) != expectedBytes) {
                throw new IOException("公共 Download 输出长度不匹配");
            }
        }
    }

    private static String uniqueMediaStoreName(Context context, String requestedName) throws IOException {
        String safeName = safeName(requestedName);
        int dot = safeName.lastIndexOf('.');
        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
        String extension = dot > 0 ? safeName.substring(dot) : "";
        for (int index = 1; index < 10000; index++) {
            String candidate = index == 1 ? safeName : stem + " (" + index + ")" + extension;
            try (Cursor cursor = context.getContentResolver().query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.MediaColumns._ID},
                    MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{candidate, RELATIVE_DIRECTORY}, null)) {
                if (cursor == null || !cursor.moveToFirst()) return candidate;
            }
        }
        throw new IOException("公共 Download 中同名文件过多");
    }

    private static File uniqueFile(File directory, String requestedName) {
        String safeName = safeName(requestedName);
        File candidate = new File(directory, safeName);
        if (!candidate.exists()) return candidate;
        int dot = safeName.lastIndexOf('.');
        String stem = dot > 0 ? safeName.substring(0, dot) : safeName;
        String extension = dot > 0 ? safeName.substring(dot) : "";
        for (int index = 2; ; index++) {
            candidate = new File(directory, stem + " (" + index + ")" + extension);
            if (!candidate.exists()) return candidate;
        }
    }

    private static String safeName(String name) {
        String safe = name == null ? "audio" : name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        return safe.isEmpty() ? "audio" : safe;
    }

    private static String mimeType(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".flac")) return "audio/flac";
        return "audio/*";
    }
}
