package com.meng.audio;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 分离产物清单。
 *
 * 汇总两处来源：
 * 1) 已发布的公共文件（Download/AudioRuntimeBenchmark）——宿主与用户都能看到；
 * 2) 服务进程内的临时输出目录（缓存，仅调试用）。
 */
final class OutputLibrary {

    /** 单条产物。 */
    static final class Item {
        final String displayName;
        final Uri uri;
        final long sizeBytes;
        final long modifiedMillis;
        final boolean published;

        Item(String displayName, Uri uri, long sizeBytes, long modifiedMillis, boolean published) {
            this.displayName = displayName;
            this.uri = uri;
            this.sizeBytes = sizeBytes;
            this.modifiedMillis = modifiedMillis;
            this.published = published;
        }

        /** 从文件名推断是伴奏还是人声。 */
        String kindLabel() {
            String lower = displayName.toLowerCase(Locale.ROOT);
            if (lower.contains("_vocals")) return "人声";
            if (lower.contains("_accompaniment")) return "伴奏";
            return "音频";
        }

        /** 声部序号，与宿主 SeparationStem 一致：1=伴奏，0=人声（未知按人声处理）。 */
        int stemCode() {
            return displayName.toLowerCase(Locale.ROOT).contains("_accompaniment") ? 1 : 0;
        }

        /**
         * 去掉 `_qnn-htp_<Stem>` 后缀后的源曲前缀。
         *
         * 宿主靠它把产物与曲库里的歌对应起来；由服务端给出可以避免
         * 两端各自猜命名规则而永远对不上（含重名 ` (2)` 后缀、含点号曲名等）。
         */
        String sourceBaseName() {
            String stem = displayName;
            int dot = stem.lastIndexOf('.');
            if (dot > 0) stem = stem.substring(0, dot);
            // MediaStore 重名后缀：`名字 (2)`
            stem = stem.replaceAll("\\s*\\(\\d+\\)$", "");
            String lower = stem.toLowerCase(Locale.ROOT);
            if (lower.endsWith("_qnn-htp_vocals")) return stem.substring(0, stem.length() - "_qnn-htp_Vocals".length());
            if (lower.endsWith("_qnn-htp_accompaniment")) {
                return stem.substring(0, stem.length() - "_qnn-htp_Accompaniment".length());
            }
            return stem;
        }
    }

    private static final String MIME_PREFIX = "audio/";

    private OutputLibrary() { }

    /** 读取已发布到公共 Download 的产物，按时间倒序。 */
    static List<Item> listPublished(Context context) {
        List<Item> items = new ArrayList<>();
        if (context == null) return items;
        ContentResolver resolver = context.getContentResolver();
        String relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + PublicAudioDownloads.directoryName() + "/";
        String[] projection = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED
        };
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.MIME_TYPE + " LIKE ?";
        String[] args = {relativePath, MIME_PREFIX + "%"};
        try (Cursor cursor = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection, selection, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (cursor != null) {
                int idColumn = cursor.getColumnIndex(MediaStore.MediaColumns._ID);
                int nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                int sizeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE);
                int timeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                while (cursor.moveToNext()) {
                    long id = idColumn >= 0 ? cursor.getLong(idColumn) : -1L;
                    if (id < 0) continue;
                    String name = nameColumn >= 0 ? cursor.getString(nameColumn) : "";
                    long size = sizeColumn >= 0 ? cursor.getLong(sizeColumn) : 0L;
                    long time = timeColumn >= 0 ? cursor.getLong(timeColumn) * 1000L : 0L;
                    Uri uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
                    items.add(new Item(name == null ? "" : name, uri, size, time, true));
                }
            }
        } catch (Exception ignored) { }
        sortByTime(items);
        return items;
    }

    /** 服务仍在使用的临时输出目录（可能有未发布或上次中断的产物）。 */
    static List<Item> listStaged(Context context) {
        List<Item> items = new ArrayList<>();
        if (context == null) return items;
        File dir = new File(context.getCacheDir(), "audio-separation-output-work");
        File[] files = dir.listFiles();
        if (files == null) return items;
        for (File file : files) {
            if (!file.isFile() || file.length() <= 0L) continue;
            items.add(new Item(file.getName(), Uri.fromFile(file), file.length(),
                    file.lastModified(), false));
        }
        sortByTime(items);
        return items;
    }

    /**
     * 删除一条产物。已发布的走 MediaStore 删除；临时的直接删文件。
     * @return 是否删除成功
     */
    static boolean delete(Context context, Item item) {
        if (context == null || item == null || item.uri == null) return false;
        try {
            if (item.published) {
                return context.getContentResolver().delete(item.uri, null, null) > 0;
            }
            return new File(item.uri.getPath()).delete();
        } catch (Exception e) {
            return false;
        }
    }
    private static void sortByTime(List<Item> items) {
        Collections.sort(items, new Comparator<Item>() {
            @Override public int compare(Item left, Item right) {
                return Long.compare(right.modifiedMillis, left.modifiedMillis);
            }
        });
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.1f MB", mb);
        return String.format(Locale.ROOT, "%.2f GB", mb / 1024.0);
    }

    static String humanTime(long millis) {
        if (millis <= 0L) return "未知时间";
        java.text.SimpleDateFormat format =
                new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.ROOT);
        return format.format(new java.util.Date(millis));
    }
}
