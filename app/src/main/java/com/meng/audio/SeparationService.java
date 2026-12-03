package com.meng.audio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 人声分离常驻服务。为宿主 App（SaltAudio）提供可控制、有回调、文件通道回传的分离能力。
 *
 * 设计要点：
 * - 串行执行：同一时刻只跑一个任务，其余排队，避免 QNN 上下文冲突
 * - 前台服务：运行期间升级前台，通知栏展示进度与取消入口
 * - 回调隔离：每个回调都 try-catch，调用方崩溃不会拖垮服务
 * - 就绪探测：未导入模型/Runtime 时如实返回状态，让宿主引导用户配置
 */
public final class SeparationService extends Service {
    private static final String TAG = "ChaoxiService";
    private static final String CHANNEL_ID = "chaoxi_separation";
    private static final int NOTIFICATION_ID = 0x43484158;

    /** 允许绑定的宿主应用包名。 */
    private static final String[] ALLOWED_CALLERS = {
            "im.cue.saltaudio",
            "com.meng.audio"
    };

    private final AtomicInteger nextTaskId = new AtomicInteger(1);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<IBinder> globalCallbacks = new CopyOnWriteArrayList<>();

    private QnnTargetCatalog catalog;
    private MdxModelProfile deviceProfile;
    private volatile int readyState = ChaoxiContract.STATE_UNKNOWN;
    private volatile String readyDetail = "尚未检查";

    private volatile SeparationTask activeTask;
    private volatile int lastPercent = 0;
    private volatile String lastStage = "";
    /** 上次刷新通知栏的时间；通知刷新是跨进程操作，需要节流。 */
    private volatile long lastNotifyAt = 0L;
    /**
     * 已在队列里/正在跑的任务签名。
     *
     * worker 是单线程队列，同一个任务被提交两次就会把整首歌跑两遍，
     * 而且产物会在公共目录多留一份 ` (2)`。宿主已经拦了连点，这里再拦一次：
     * 服务端是最后一道闸，任何调用方重复提交都不该触发重复推理。
     */
    private String queuedSignature = null;
    private int queuedSignatureTaskId = 0;
    /** 当前任务的外发流；宿主要切声部时改的就是它。 */
    private volatile RemotePcmStream activeStream;

    private final SeparationBinder binder = new SeparationBinder() {
        @Override int getReadyState() { return readyState; }
        @Override String getReadyDetail() { return readyDetail; }
        @Override String getTargetSummary() {
            MdxModelProfile profile = deviceProfile;
            return profile == null ? "" : profile.targetSummary();
        }

        @Override int submit(String inputUri, String displayName, String sourceTrackId,
                             int outputFormat, int mp3BitrateKbps, boolean enablePreview) {
            return enqueue(inputUri, displayName, sourceTrackId, outputFormat, mp3BitrateKbps, enablePreview);
        }

        @Override void cancel(int taskId) {
            SeparationTask task = activeTask;
            if (task != null && task.id == taskId) {
                task.cancelled.set(true);
                publishProgress("正在取消…", lastPercent);
            }
        }

        @Override boolean isRunning(int taskId) {
            SeparationTask task = activeTask;
            return task != null && task.id == taskId && !task.cancelled.get();
        }

        @Override boolean selectStem(int taskId, PcmStem stem) {
            SeparationTask task = activeTask;
            if (task == null || task.id != taskId) return false;
            RemotePcmStream stream = activeStream;
            if (stream == null) return false;
            stream.selectStem(stem);
            return true;
        }

        @Override PcmStem activeStem(int taskId) {
            SeparationTask task = activeTask;
            if (task == null || task.id != taskId) return null;
            RemotePcmStream stream = activeStream;
            return stream == null ? null : stream.activeStem();
        }

        @Override boolean deleteOutput(String uri) {
            return SeparationService.this.deletePublishedOutput(uri);
        }

        @Override boolean registerCallback(IBinder callback) {
            if (callback == null) return false;
            for (IBinder existing : globalCallbacks) {
                if (existing == callback) return true;
            }
            globalCallbacks.add(callback);
            // 把新回调也挂到正在跑的任务上，避免中途挂载收不到本轮结果。
            SeparationTask task = activeTask;
            if (task != null) task.addCallback(callback);
            Log.d(TAG, "callback registered, total=" + globalCallbacks.size());
            // 立刻回一帧当前进度，让宿主的 SUBMITTED 态能马上转 RUNNING。
            if (task != null) {
                SeparationBinder.dispatchProgress(callback, task.id, lastStage, lastPercent);
            }
            return true;
        }

        @Override void unregisterCallback(IBinder callback) {
            if (callback == null) return;
            globalCallbacks.remove(callback);
            SeparationTask task = activeTask;
            if (task != null) task.removeCallback(callback);
            Log.d(TAG, "callback unregistered, remaining=" + globalCallbacks.size());
        }

        @Override java.util.List<OutputLibrary.Item> listOutputs() {
            // 只返回已发布的公共产物；临时目录里的半成品不给宿主，避免拿到写了一半的文件。
            return OutputLibrary.listPublished(SeparationService.this);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        ServiceLog.init(this);
        ServiceLog.i("service created");
        createChannel();
        worker.execute(this::refreshReadiness);
    }

    private boolean isAllowedCaller() {
        int uid = android.os.Binder.getCallingUid();
        if (uid == android.os.Process.myUid()) return true;
        try {
            String[] packages = getPackageManager().getPackagesForUid(uid);
            if (packages == null) return false;
            for (String pkg : packages) {
                for (String allowed : ALLOWED_CALLERS) {
                    if (allowed.equals(pkg)) return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "caller check failed: " + concise(e));
        }
        return false;
    }

    @Override public IBinder onBind(Intent intent) {
        if (!isAllowedCaller()) {
            ServiceLog.w("reject bind from unauthorized caller uid=" + android.os.Binder.getCallingUid());
            return null;
        }
        worker.execute(this::refreshReadiness);
        return binder;
    }

    @Override public boolean onUnbind(Intent intent) {
        globalCallbacks.clear();
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        SeparationTask task = activeTask;
        if (task != null) task.cancelled.set(true);
        worker.shutdownNow();
        super.onDestroy();
    }

    // ---------------- 就绪探测 ----------------

    private void refreshReadiness() {
        try {
            if (catalog == null) catalog = QnnTargetCatalog.load(this);
            if (catalog == null || catalog.hasParseError()) {
                readyState = ChaoxiContract.STATE_NOT_READY;
                readyDetail = "目标配置解析失败" + (catalog == null ? "" : "：" + catalog.parseError());
                return;
            }
            if (deviceProfile == null) deviceProfile = resolveDeviceProfile(catalog);
            if (deviceProfile == null) {
                readyState = ChaoxiContract.STATE_UNSUPPORTED;
                readyDetail = "当前设备 SoC 无匹配的骁龙 NPU 目标（需 Snapdragon 8 Gen 1 及以上）";
                return;
            }
            String modelMissing = checkModel();
            if (modelMissing != null) {
                readyState = ChaoxiContract.STATE_NOT_READY;
                readyDetail = modelMissing;
                return;
            }
            String runtimeMissing = checkRuntime(deviceProfile);
            if (runtimeMissing != null) {
                readyState = ChaoxiContract.STATE_NOT_READY;
                readyDetail = runtimeMissing;
                return;
            }
            readyState = ChaoxiContract.STATE_READY;
            readyDetail = deviceProfile.targetSummary() + " · " + deviceProfile.displayName;
        } catch (Exception e) {
            readyState = ChaoxiContract.STATE_NOT_READY;
            readyDetail = "就绪检查失败：" + concise(e);
        }
    }

    private MdxModelProfile resolveDeviceProfile(QnnTargetCatalog targetCatalog) {
        List<QnnTargetCatalog.ProfileDef> visible = targetCatalog.visibleProfiles();
        if (visible.isEmpty()) return null;
        QnnTargetCatalog.VariantDef deviceVariant = targetCatalog.resolveDeviceVariant();
        for (QnnTargetCatalog.ProfileDef def : visible) {
            QnnTargetCatalog.VariantDef variant = null;
            if (deviceVariant != null) {
                for (QnnTargetCatalog.VariantDef v : def.variants) {
                    if (v.socModel == deviceVariant.socModel && v.htpArch == deviceVariant.htpArch) {
                        variant = v;
                        break;
                    }
                }
            }
            if (variant == null && !def.variants.isEmpty()) variant = def.variants.get(0);
            if (variant == null) continue;
            QnnTargetCatalog.RuntimeDef runtime = targetCatalog.runtimeForVariant(variant);
            if (runtime == null) continue;
            return new MdxModelProfile(def, variant, runtime);
        }
        return null;
    }

    private String checkModel() {
        try {
            PrecompiledQnnPackage.Imported imported = PrecompiledQnnPackage.findInstalled(this, deviceProfile);
            return imported == null ? "尚未导入所选模型（请先在潮汐配置页导入 Context Binary）" : null;
        } catch (Exception e) {
            return "模型校验失败：" + concise(e);
        }
    }

    private String checkRuntime(MdxModelProfile profile) {
        try {
            QnnRuntimePackage.validateInstalled(this, profile);
            return null;
        } catch (Exception e) {
            return "尚未导入 " + profile.targetSummary() + " Runtime（请先在潮汐配置页导入）";
        }
    }

    /**
     * 删除一份已发布产物。
     *
     * 只允许删本应用产物目录下的行：宿主传来的 URI 是不可信输入，
     * 若照单全收就可能被用来删掉用户其它下载内容。
     */
    private boolean deletePublishedOutput(String uri) {
        if (uri == null || uri.isEmpty()) return false;
        android.net.Uri parsed;
        try {
            parsed = android.net.Uri.parse(uri);
        } catch (Exception e) {
            return false;
        }
        if (parsed == null) return false;
        // 必须是 MediaStore 行，且确实落在本应用的产物目录下。
        boolean ours = false;
        for (OutputLibrary.Item item : OutputLibrary.listPublished(this)) {
            if (item.uri != null && item.uri.equals(parsed)) { ours = true; break; }
        }
        if (!ours) {
            ServiceLog.w("deleteOutput: 拒绝删除非本应用产物 uri=" + uri);
            return false;
        }
        try {
            int deleted = getContentResolver().delete(parsed, null, null);
            ServiceLog.i("deleteOutput: " + (deleted > 0 ? "已删除 " : "未找到 ") + uri);
            return deleted > 0;
        } catch (Exception e) {
            ServiceLog.e("deleteOutput failed: " + uri, e);
            return false;
        }
    }

    // ---------------- 任务调度 ----------------

    private int enqueue(String inputUri, String displayName, String sourceTrackId,
                        int outputFormatIndex, int mp3BitrateKbps, boolean enablePreview) {
        Uri uri;
        try {
            uri = Uri.parse(inputUri);
        } catch (Exception e) {
            return ChaoxiContract.SUBMIT_FAILED;
        }
        if (uri == null) return ChaoxiContract.SUBMIT_FAILED;
        AudioOutputFormat[] formats = AudioOutputFormat.values();
        AudioOutputFormat format = formats[Math.max(0, Math.min(formats.length - 1, outputFormatIndex))];
        String signature = inputUri + "|" + displayName + "|" + outputFormatIndex + "|" + mp3BitrateKbps;
        int taskId;
        synchronized (this) {
            // 同一份输入、同一个输出参数，且上一个还没跑完 → 直接把它的任务号还回去。
            if (queuedSignature != null && queuedSignature.equals(signature) && queuedSignatureTaskId > 0) {
                ServiceLog.i("submit deduped: task " + queuedSignatureTaskId + " already queued for " + displayName);
                return queuedSignatureTaskId;
            }
            taskId = nextTaskId.getAndIncrement();
            queuedSignature = signature;
            queuedSignatureTaskId = taskId;
            ServiceLog.i("task " + taskId + " submitted: " + displayName
                    + " format=" + format + " bitrate=" + mp3BitrateKbps
                    + " preview=" + enablePreview);
        }
        SeparationTask task = new SeparationTask(taskId, uri, displayName, sourceTrackId, format,
                mp3BitrateKbps, enablePreview);
        for (IBinder callback : globalCallbacks) task.addCallback(callback);
        final int submittedTaskId = taskId;
        worker.execute(() -> runTask(task));
        return submittedTaskId;
    }

    private void runTask(SeparationTask task) {
        activeTask = task;
        // 初值取 -1/空串：让下面这次 publishProgress 一定能穿过去重检查。
        lastPercent = -1;
        lastStage = "";
        long startedAt = System.currentTimeMillis();
        ServiceLog.i("task " + task.id + " started: " + task.displayName);
        startForegroundNotice();
        publishProgress("准备中", 0);
        boolean cancelled = false;
        try {
            refreshReadiness();
            if (readyState != ChaoxiContract.STATE_READY) {
                fail(task, readyDetail, false);
                return;
            }
            MdxModelProfile profile = deviceProfile;
            PrecompiledQnnPackage.Imported imported = PrecompiledQnnPackage.findInstalled(this, profile);
            if (imported == null) {
                fail(task, "模型未就绪", false);
                return;
            }
            BenchmarkMetrics metrics = new BenchmarkMetrics();
            AudioTaskControl control = new AudioTaskControl() {
                @Override public void onProgress(String stage, int percent) {
                    publishProgress(stage, percent);
                }
                @Override public boolean isCancelled() { return task.cancelled.get(); }
                @Override public void onDiagnostic(String detail) {
                    // 落盘一份：服务的排障现场靠 service.log，logcat 重启即失，
                    // 推理分块耗时、反压、输出格式这些诊断只打 logcat 等于没留下证据。
                    Log.d(TAG, detail);
                    ServiceLog.i(detail);
                }
            };
            // 流式试听：优先把 PCM 块推给宿主，由宿主播放（宿主才能锚定进度条）；
            // 没有宿主回调时退回潮汐进程内自己出声。
            PcmStreamSink preview = null;
            RemotePcmStream remote = null;
            if (task.enablePreview) {
                List<IBinder> taskCallbacks = snapshotCallbacks(task);
                if (!taskCallbacks.isEmpty()) {
                    remote = new RemotePcmStream(task.id, taskCallbacks, MdxModelConfig.SAMPLE_RATE);
                    preview = remote;
                    Log.d(TAG, "streaming preview via host callbacks");
                } else {
                    try {
                        preview = new StreamingPcmPreview(MdxModelConfig.SAMPLE_RATE, null);
                        Log.d(TAG, "streaming preview enabled (local fallback)");
                    } catch (Exception e) {
                        Log.w(TAG, "preview unavailable: " + concise(e));
                    }
                }
            }
            // 宿主切声部改的就是这条流；任务收尾时一并清掉，避免指向已结束的流。
            activeStream = remote;
            final PcmStreamSink activePreview = preview;
            try {
                BenchmarkAudioPipeline.Result result = BenchmarkAudioPipeline.separate(
                        this, task.inputUri, task.displayName, profile, imported.binary,
                        task.outputFormat, task.mp3BitrateKbps, metrics, control, activePreview);
                if (task.cancelled.get()) {
                    cancelled = true;
                    fail(task, "任务已取消", true);
                    return;
                }
                List<String> uris = new ArrayList<>();
                List<String> names = new ArrayList<>();
                for (Uri outputUri : result.outputUris) uris.add(outputUri.toString());
                names.addAll(result.outputNames);
                ServiceLog.i("task " + task.id + " FINISHED in " + elapsed(startedAt)
                        + " ms, outputs=" + names);
                // metrics 汇总也落盘：service.log 里没有这行，事后无法判断慢在哪一段。
                ServiceLog.i(metrics.summary(profile.targetSummary()));
                publishProgress("完成", 100);
                finish(task, uris, names);
            } finally {
                if (activePreview != null) {
                    if (task.cancelled.get()) {
                        activePreview.cancel();
                    } else {
                        activePreview.finish();
                    }
                    // 外发统计落到 service.log：宿主消费能力只能从这里看出来。
                    if (remote != null) ServiceLog.i("task " + task.id + " " + remote.summary());
                    else ServiceLog.i("task " + task.id + " " + activePreview.summary());
                }
                activeStream = null;
            }
        } catch (InterruptedException e) {
            cancelled = true;
            ServiceLog.w("task " + task.id + " cancelled (interrupted) after " + elapsed(startedAt) + " ms");
            fail(task, "任务已取消", true);
        } catch (Exception e) {
            if (task.cancelled.get()) {
                cancelled = true;
                ServiceLog.w("task " + task.id + " cancelled after " + elapsed(startedAt) + " ms");
                fail(task, "任务已取消", true);
            } else {
                ServiceLog.e("task " + task.id + " FAILED after " + elapsed(startedAt) + " ms", e);
                fail(task, "分离失败：" + concise(e), false);
            }
        } catch (OutOfMemoryError e) {
            ServiceLog.e("task " + task.id + " OOM after " + elapsed(startedAt) + " ms", e);
            fail(task, "内存不足，请关闭其他应用后重试", false);
        } finally {
            activeTask = null;
            // 任务结束就放开签名，让用户能对同一首歌重新分离（换格式/重跑）。
            synchronized (this) {
                if (queuedSignatureTaskId == task.id) {
                    queuedSignature = null;
                    queuedSignatureTaskId = 0;
                }
            }
            if (!cancelled) stopForegroundNotice();
        }
    }

    // ---------------- 回调分发 ----------------

    private void publishProgress(String stage, int percent) {
        String nextStage = stage == null ? "" : stage;
        int nextPercent = Math.max(0, Math.min(100, percent));
        // 同一帧不重复外发。
        //
        // 解码与重采样是按缓冲块回调的：一首四分钟的歌会回调上千次，而百分比
        // 往往几十次才动一格。每次回调原本都要构建一次 Notification（含两个
        // PendingIntent，走 system_server）、再向所有宿主回调发一次 Binder 事务，
        // 上千次重复就是纯浪费——用户看到的正是「2%、3% 卡很久」。
        // 去重后每秒最多几十次、且只在进度真的变化时才发。
        if (nextStage.equals(lastStage) && nextPercent == lastPercent) return;
        lastStage = nextStage;
        lastPercent = nextPercent;
        updateNotification(lastStage, lastPercent);
        int taskId = currentTaskId();
        for (IBinder callback : snapshotCallbacks(null)) {
            SeparationBinder.dispatchProgress(callback, taskId, lastStage, lastPercent);
        }
    }

    private void finish(SeparationTask task, List<String> uris, List<String> names) {
        for (IBinder callback : snapshotCallbacks(task)) {
            SeparationBinder.dispatchFinished(callback, task.id, uris, names);
        }
        stopForegroundNotice();
    }

    private void fail(SeparationTask task, String error, boolean cancelled) {
        ServiceLog.w("task " + task.id + " failed: " + error);
        for (IBinder callback : snapshotCallbacks(task)) {
            SeparationBinder.dispatchFailed(callback, task.id,
                    error == null ? "未知错误" : error, cancelled);
        }
        stopForegroundNotice();
    }

    private static long elapsed(long startedAtMillis) {
        return System.currentTimeMillis() - startedAtMillis;
    }

    private int currentTaskId() {
        SeparationTask task = activeTask;
        return task == null ? 0 : task.id;
    }

    private List<IBinder> snapshotCallbacks(SeparationTask task) {
        List<IBinder> merged = new ArrayList<>(globalCallbacks);
        if (task != null) {
            for (IBinder cb : task.callbacks()) {
                if (!merged.contains(cb)) merged.add(cb);
            }
        }
        return merged;
    }

    // ---------------- 前台通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "人声分离", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("潮汐人声分离任务进度");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private void startForegroundNotice() {
        Notification notification = buildNotification("准备中", 0, true);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed: " + concise(e));
        }
    }

    private void stopForegroundNotice() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) { }
    }

    private void updateNotification(String stage, int percent) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        // 通知栏刷新本身是跨进程操作，限制到每 200ms 一次；进度条读的是回调值，
        // 不受这里节流影响，不会看着变慢。
        long now = System.currentTimeMillis();
        if (now - lastNotifyAt < 200L) return;
        lastNotifyAt = now;
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(stage, percent, false));
        } catch (Exception ignored) { }
    }

    private Notification buildNotification(String stage, int percent, boolean indeterminate) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle("潮汐 · 人声分离")
                .setContentText(stage == null || stage.isEmpty() ? "处理中" : stage)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (indeterminate) {
            builder.setProgress(0, 0, true);
        } else {
            builder.setProgress(100, Math.max(0, Math.min(100, percent)), false);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, pendingFlags());
        builder.setContentIntent(content);
        Intent cancelIntent = new Intent(this, SeparationService.class)
                .setAction(ACTION_CANCEL_ACTIVE);
        PendingIntent cancel = PendingIntent.getService(this, 1, cancelIntent, pendingFlags());
        builder.addAction(new Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "取消", cancel).build());
        return builder.build();
    }

    private static int pendingFlags() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
    }

    static final String ACTION_CANCEL_ACTIVE = "com.meng.audio.action.CANCEL_ACTIVE";

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL_ACTIVE.equals(intent.getAction())) {
            SeparationTask task = activeTask;
            if (task != null) task.cancelled.set(true);
        }
        return START_NOT_STICKY;
    }

    private static String concise(Throwable throwable) {
        if (throwable == null) return "未知错误";
        String message = throwable.getMessage();
        return message == null || message.isEmpty()
                ? throwable.getClass().getSimpleName()
                : message;
    }
}
