package com.meng.audio;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 分离服务工作日志。
 *
 * 与 [ChaoxiLog]（配置页 UI 日志）分工：这里是服务端自身的运行记录——任务提交、
 * 去重、引擎加载、完成/失败、产物删除、宿主绑定被拒等关键事件，带时间戳落盘，
 * 供事后排查「任务跑了几十分钟为什么失败」这类问题；logcat 重启即失，
 * 排查现场必须靠文件。
 *
 * 写入模型：内存队列 + 单写线程顺序落盘。
 * - 每行一条日志、每行一个线程是 `ChaoxiLog` 的写法，日志密集时会开出上百个线程；
 *   这里改为单线程 Executor，调用方 `i/w/e` 永不阻塞（提交任务后立刻返回）。
 * - 滚动：超过 [MAX_BYTES] 把 `service.log` 改名为 `service.log.1` 重新开写，
 *   只保留一代旧档，占用上限约 2×[MAX_BYTES]，不会吃满应用私有空间。
 * - init 之前收到日志（例如 Application 早期）不丢：记内存，init 后统一补写？
 *   不补——服务日志的消费场景是「看最近发生了什么」，进程刚启动的空窗期没有排查价值，
 *   只 Logcat 一份即可，避免初始化顺序复杂化。
 */
final class ServiceLog {
    private static final String TAG = "ChaoxiServiceLog";
    private static final String DIR_NAME = "logs";
    private static final String FILE_NAME = "service.log";
    private static final String ROTATED_NAME = "service.log.1";
    /** 单档上限；两档合计约 1MB，对私有目录可忽略。 */
    private static final long MAX_BYTES = 512 * 1024L;

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                private final AtomicInteger index = new AtomicInteger(1);
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "chaoxi-service-log-" + index.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });

    private static volatile File logFile;
    private static final SimpleDateFormat FORMAT =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private ServiceLog() { }

    /** 在 Service/Activity 的 onCreate 里调用一次；重复调用无害。 */
    static void init(Context context) {
        if (context == null || logFile != null) return;
        File dir = new File(context.getFilesDir(), DIR_NAME);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "cannot create log dir: " + dir);
            return;
        }
        logFile = new File(dir, FILE_NAME);
    }

    /** 信息级：任务正常流转节点。 */
    static void i(String message) { write("I", message, null); }

    /** 警告级：被拒绝、降级、外部异常但服务可继续。 */
    static void w(String message) { write("W", message, null); }

    /** 错误级：任务失败，附异常栈（落盘的是 `toString` + 前几层堆栈）。 */
    static void e(String message, Throwable error) { write("E", message, error); }

    /** 读取当前档内容（不读旧档），供界面展示或导出；文件不存在返回空数组。 */
    static java.util.List<String> readLines() {
        File file = logFile;
        java.util.List<String> result = new java.util.ArrayList<>();
        if (file == null || !file.isFile()) return result;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) result.add(line);
        } catch (IOException ignored) { }
        return result;
    }

    /** 当前档路径；未初始化返回 null。 */
    static File file() { return logFile; }

    private static void write(String level, String message, Throwable error) {
        String line = FORMAT.format(new Date()) + " " + level + "/" + (message == null ? "" : message);
        if (error != null) {
            StringBuilder sb = new StringBuilder(line).append(" :: ").append(error);
            StackTraceElement[] stack = error.getStackTrace();
            int frames = Math.min(stack == null ? 0 : stack.length, 8);
            for (int i = 0; i < frames; i++) sb.append("\n    at ").append(stack[i]);
            line = sb.toString();
        }
        final String text = line;
        // 未 init 时退回 logcat，文件通路没有就只留系统日志。
        if (logFile == null) {
            Log.d(TAG, text);
            return;
        }
        WRITER.execute(() -> appendToFile(logFile, text));
    }

    private static void appendToFile(File target, String text) {
        try {
            rotateIfNeeded(target);
            try (OutputStreamWriter out = new OutputStreamWriter(
                    new FileOutputStream(target, true), StandardCharsets.UTF_8)) {
                out.write(text);
                out.write('\n');
            }
        } catch (IOException e) {
            Log.w(TAG, "log write failed: " + e);
        }
    }

    /** 超限滚动：当前档改名为 .1 旧档（覆盖上一代），新档从空开始。 */
    private static void rotateIfNeeded(File target) {
        if (target.length() < MAX_BYTES) return;
        File rotated = new File(target.getParentFile(), ROTATED_NAME);
        if (rotated.exists() && !rotated.delete()) {
            Log.w(TAG, "cannot remove old rotated log");
            return;
        }
        if (!target.renameTo(rotated)) {
            Log.w(TAG, "cannot rotate log");
        }
    }
}
