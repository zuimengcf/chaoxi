package com.meng.audio;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * 分离服务的 Binder 存根（手写实现，等价于 AIDL 生成的 Stub）。
 *
 * 协议与 {@link ChaoxiContract} 中的 TX_* 常量一一对应。
 */
abstract class SeparationBinder extends Binder {

    /** 服务端实现需要覆写这些方法。 */
    abstract int getReadyState();
    abstract String getReadyDetail();
    abstract String getTargetSummary();
    abstract int submit(String inputUri, String displayName, String sourceTrackId,
                        int outputFormat, int mp3BitrateKbps, boolean enablePreview);
    abstract void cancel(int taskId);
    abstract boolean isRunning(int taskId);
    /** 注册/注销回调 Binder；返回是否成功。 */
    abstract boolean registerCallback(IBinder callback);
    abstract void unregisterCallback(IBinder callback);
    /**
     * 列出已发布的分离产物（公共 Download/AudioRuntimeBenchmark）。
     *
     * 宿主据此把已经分离过的歌直接当成品播放，不必再提交一次推理任务。
     */
    abstract java.util.List<OutputLibrary.Item> listOutputs();
    /** 切换流式外发声部；返回是否已切换（任务不在跑或声部相同则为 false）。 */
    abstract boolean selectStem(int taskId, PcmStem stem);
    /** 查询当前外发声部；任务不在跑返回 null。 */
    abstract PcmStem activeStem(int taskId);
    /** 删除一份已发布产物；返回是否删掉。 */
    abstract boolean deleteOutput(String uri);

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        switch (code) {
            case ChaoxiContract.TX_GET_READY_STATE: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                int result = getReadyState();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(result);
                }
                return true;
            }
            case ChaoxiContract.TX_GET_READY_DETAIL: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                String result = getReadyDetail();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeString(result);
                }
                return true;
            }
            case ChaoxiContract.TX_GET_TARGET_SUMMARY: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                String result = getTargetSummary();
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeString(result);
                }
                return true;
            }
            case ChaoxiContract.TX_SUBMIT: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                String inputUri = data.readString();
                String displayName = data.readString();
                String sourceTrackId = data.readString();
                int outputFormat = data.readInt();
                int mp3Bitrate = data.readInt();
                boolean enablePreview = data.readInt() != 0;
                int result = submit(inputUri, displayName, sourceTrackId, outputFormat, mp3Bitrate, enablePreview);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(result);
                }
                return true;
            }
            case ChaoxiContract.TX_CANCEL: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                int taskId = data.readInt();
                cancel(taskId);
                if (reply != null) reply.writeNoException();
                return true;
            }
            case ChaoxiContract.TX_IS_RUNNING: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                int taskId = data.readInt();
                boolean result = isRunning(taskId);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(result ? 1 : 0);
                }
                return true;
            }
            case ChaoxiContract.TX_REGISTER_CALLBACK: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                IBinder callback = data.readStrongBinder();
                boolean ok = registerCallback(callback);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(ok ? 1 : 0);
                }
                return true;
            }
            case ChaoxiContract.TX_UNREGISTER_CALLBACK: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                IBinder callback = data.readStrongBinder();
                unregisterCallback(callback);
                if (reply != null) reply.writeNoException();
                return true;
            }
            case ChaoxiContract.TX_LIST_OUTPUTS: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                java.util.List<OutputLibrary.Item> items = listOutputs();
                if (reply != null) {
                    reply.writeNoException();
                    int size = items == null ? 0 : items.size();
                    reply.writeInt(size);
                    for (int i = 0; i < size; i++) {
                        OutputLibrary.Item item = items.get(i);
                        reply.writeString(item.displayName);
                        reply.writeString(item.uri == null ? "" : item.uri.toString());
                        reply.writeLong(item.sizeBytes);
                        reply.writeLong(item.modifiedMillis);
                        // 附加字段：声部与源曲前缀由服务端判定，宿主不必再猜命名规则。
                        reply.writeInt(item.stemCode());
                        reply.writeString(item.sourceBaseName());
                    }
                }
                return true;
            }
            case ChaoxiContract.TX_DELETE_OUTPUT: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                String uri = data.readString();
                boolean ok = deleteOutput(uri);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(ok ? 1 : 0);
                }
                return true;
            }
            case ChaoxiContract.TX_GET_ACTIVE_STEM: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                int taskId = data.readInt();
                PcmStem stem = activeStem(taskId);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(stem == null ? -1 : stem.code);
                }
                return true;
            }
            case ChaoxiContract.TX_SELECT_STEM: {
                data.enforceInterface(ChaoxiContract.PACKAGE);
                int taskId = data.readInt();
                PcmStem stem = PcmStem.fromCode(data.readInt());
                boolean ok = selectStem(taskId, stem);
                if (reply != null) {
                    reply.writeNoException();
                    reply.writeInt(ok ? 1 : 0);
                }
                return true;
            }
            default:
                return super.onTransact(code, data, reply, flags);
        }
    }

    // ---------------- 服务端 → 客户端 的反向调用 ----------------

    static void dispatchProgress(IBinder callback, int taskId, String stage, int percent) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(ChaoxiContract.PACKAGE);
            data.writeInt(taskId);
            data.writeString(stage);
            data.writeInt(percent);
            callback.transact(ChaoxiContract.CB_ON_PROGRESS, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
        } finally {
            data.recycle();
        }
    }

    static void dispatchFinished(IBinder callback, int taskId,
                                 java.util.List<String> uris, java.util.List<String> names) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(ChaoxiContract.PACKAGE);
            data.writeInt(taskId);
            data.writeStringList(uris);
            data.writeStringList(names);
            callback.transact(ChaoxiContract.CB_ON_FINISHED, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
        } finally {
            data.recycle();
        }
    }

    /**
     * 下发一块推理出的 PCM。
     *
     * 载荷：taskId、源曲起始帧号、帧数、采样率、交错立体声 16bit PCM、声部序号。
     * 帧号让宿主能把播放位置映射回源曲时间轴，进度条与歌词才对得齐。
     * 声部字段在 PCM 之后追加：宿主按剩余字节判断有无该字段，
     * 因此旧宿主、旧服务端交叉组合都能正常解码。
     */
    static void dispatchPcmChunk(IBinder callback, int taskId, long startFrame, int frames,
                                  int sampleRate, short[] pcm, PcmStem stem) {
        // Binder 单次事务载荷上限约 1MB，PCM 用字节数组传；样本数由 pcm.length / 2 还原。
        byte[] pcmBytes = new byte[pcm.length * 2];
        for (int i = 0; i < pcm.length; i++) {
            pcmBytes[i * 2] = (byte) (pcm[i] & 0xFF);
            pcmBytes[i * 2 + 1] = (byte) ((pcm[i] >> 8) & 0xFF);
        }
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(ChaoxiContract.PACKAGE);
            data.writeInt(taskId);
            data.writeLong(startFrame);
            data.writeInt(frames);
            data.writeInt(sampleRate);
            data.writeByteArray(pcmBytes);
            data.writeInt(stem == null ? PcmStem.VOCALS.code : stem.code);
            callback.transact(ChaoxiContract.CB_ON_PCM_CHUNK, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
        } finally {
            data.recycle();
        }
    }

    /** 推理流结束（正常收尾或取消）：宿主把已缓冲的音频放完即可。 */
    static void dispatchPcmEnd(IBinder callback, int taskId) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(ChaoxiContract.PACKAGE);
            data.writeInt(taskId);
            callback.transact(ChaoxiContract.CB_ON_PCM_END, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
        } finally {
            data.recycle();
        }
    }

    static void dispatchFailed(IBinder callback, int taskId, String error, boolean cancelled) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(ChaoxiContract.PACKAGE);
            data.writeInt(taskId);
            data.writeString(error);
            data.writeInt(cancelled ? 1 : 0);
            callback.transact(ChaoxiContract.CB_ON_FAILED, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) {
        } finally {
            data.recycle();
        }
    }
}
