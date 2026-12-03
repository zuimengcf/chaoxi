package com.meng.audio;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 配置页运行日志。
 *
 * 页面重建（旋转、返回重入）与进程重启后仍保留：
 * 内存保留最近若干行，同时异步落盘到 files/logs/ui.log。
 */
final class ChaoxiLog {
    /** 日志变化监听，Activity 用它绑定 TextView。 */
    interface Listener {
        void onLogChanged(List<String> lines);
    }

    private static final int MAX_LINES = 400;
    private static final String FILE_NAME = "ui.log";

    private static final List<String> lines = new ArrayList<>();
    private static final List<Listener> listeners = new ArrayList<>();
    private static File storeFile;
    private static boolean loaded;

    private ChaoxiLog() { }

    static synchronized void init(Context context) {
        if (loaded) return;
        loaded = true;
        File dir = new File(context.getFilesDir(), "logs");
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        storeFile = new File(dir, FILE_NAME);
        lines.addAll(readLines(storeFile));
    }

    static synchronized void addListener(Listener listener) {
        if (listener == null) return;
        if (!listeners.contains(listener)) listeners.add(listener);
    }

    static synchronized void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    static synchronized List<String> snapshot() {
        return new ArrayList<>(lines);
    }

    static void append(Context context, String message) {
        if (message == null) return;
        List<Listener> targets;
        List<String> copy;
        File file;
        synchronized (ChaoxiLog.class) {
            init(context);
            // 丢弃连续重复行（进度回调会重复同一文案）
            if (!lines.isEmpty() && lines.get(lines.size() - 1).equals(message)) return;
            lines.add(message);
            while (lines.size() > MAX_LINES) lines.remove(0);
            targets = new ArrayList<>(listeners);
            copy = new ArrayList<>(lines);
            file = storeFile;
        }
        persist(file, message);
        for (Listener listener : targets) {
            listener.onLogChanged(copy);
        }
    }

    static synchronized void clear() {
        lines.clear();
        if (storeFile != null && storeFile.exists()) storeFile.delete();
        List<Listener> targets = new ArrayList<>(listeners);
        List<String> copy = new ArrayList<>(lines);
        for (Listener listener : targets) listener.onLogChanged(copy);
    }

    /** 日志落盘在后台线程，不阻塞 UI。 */
    private static void persist(File file, String message) {
        if (file == null) return;
        final File target = file;
        final String text = message;
        Thread writer = new Thread(() -> {
            try (OutputStreamWriter out = new OutputStreamWriter(
                    new FileOutputStream(target, true), StandardCharsets.UTF_8)) {
                out.write(text);
                out.write('\n');
            } catch (Exception ignored) { }
        }, "chaoxi-log-write");
        writer.setDaemon(true);
        writer.start();
    }

    private static List<String> readLines(File file) {
        List<String> result = new ArrayList<>();
        if (file == null || !file.isFile()) return result;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) result.add(line);
            }
        } catch (Exception ignored) { }
        while (result.size() > MAX_LINES) result.remove(0);
        return result;
    }
}
