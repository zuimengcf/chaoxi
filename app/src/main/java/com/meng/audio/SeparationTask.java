package com.meng.audio;

import android.net.Uri;
import android.os.IBinder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 一个分离任务的运行时状态。 */
final class SeparationTask {
    final int id;
    final Uri inputUri;
    final String displayName;
    final String sourceTrackId;
    final AudioOutputFormat outputFormat;
    final int mp3BitrateKbps;
    /** 是否边推理边实时试听（宿主「实时」模式默认开启）。 */
    final boolean enablePreview;
    final AtomicBoolean cancelled = new AtomicBoolean(false);
    final long createdAtMillis = System.currentTimeMillis();

    private final List<IBinder> callbacks = Collections.synchronizedList(new ArrayList<>());

    SeparationTask(int id, Uri inputUri, String displayName, String sourceTrackId,
                   AudioOutputFormat outputFormat, int mp3BitrateKbps, boolean enablePreview) {
        this.id = id;
        this.inputUri = inputUri;
        this.displayName = displayName == null ? "" : displayName;
        this.sourceTrackId = sourceTrackId == null ? "" : sourceTrackId;
        this.outputFormat = outputFormat;
        this.mp3BitrateKbps = mp3BitrateKbps;
        this.enablePreview = enablePreview;
    }

    void addCallback(IBinder callback) {
        if (callback == null) return;
        synchronized (callbacks) {
            for (IBinder existing : callbacks) {
                if (existing == callback) return;
            }
            callbacks.add(callback);
        }
    }

    void removeCallback(IBinder callback) {
        if (callback == null) return;
        synchronized (callbacks) {
            callbacks.remove(callback);
        }
    }

    List<IBinder> callbacks() {
        synchronized (callbacks) {
            return new ArrayList<>(callbacks);
        }
    }
}
