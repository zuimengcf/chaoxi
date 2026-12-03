package com.meng.audio;

/**
 * 潮汐分离服务对外契约。宿主应用（SaltAudio）与潮汐共享同一套常量。
 *
 * 未使用 AIDL：本机 Android SDK 的 aidl 工具为 x86-64 二进制，无法在 arm64 环境执行，
 * 故以手写 Binder（onTransact）等价实现，协议完全受控且无构建依赖。
 */
public final class ChaoxiContract {
    private ChaoxiContract() {}

    /** 服务包名。 */
    public static final String PACKAGE = "com.meng.audio";
    /** 绑定服务用的 action。 */
    public static final String ACTION_SERVICE = "com.meng.audio.action.SEPARATION_SERVICE";
    /** 服务组件全名（显式绑定用，避免 action 解析歧义）。 */
    public static final String SERVICE_CLASS = "com.meng.audio.SeparationService";

    /** 就绪状态。 */
    public static final int STATE_UNKNOWN = 0;
    public static final int STATE_NOT_READY = 1;
    public static final int STATE_READY = 2;
    public static final int STATE_UNSUPPORTED = 3;

    /** 输出格式序号，与服务端 AudioOutputFormat 枚举顺序严格一致（勿改动顺序）。 */
    public static final int FORMAT_WAV = 0;
    public static final int FORMAT_MP3 = 1;
    public static final int FORMAT_FLAC = 2;
    public static final int FORMAT_M4A = 3;
    public static final int FORMAT_OPUS = 4;

    // ---- Binder transaction codes（服务端 onTransact 与客户端 transact 共用）----
    public static final int TX_GET_READY_STATE = 1;
    public static final int TX_GET_READY_DETAIL = 2;
    public static final int TX_GET_TARGET_SUMMARY = 3;
    public static final int TX_SUBMIT = 4;
    public static final int TX_CANCEL = 5;
    public static final int TX_IS_RUNNING = 6;
    /** 注册回调 Binder。参数为 writeStrongBinder(callback)，返回 1 表示已注册。 */
    public static final int TX_REGISTER_CALLBACK = 7;
    public static final int TX_UNREGISTER_CALLBACK = 8;
    /**
     * 列出已发布的分离产物。
     *
     * 返回两份等长列表：outputUris 与 outputNames。宿主用它把「已经分离过的歌」
     * 直接当成品播放，而不是再跑一次 NPU 推理。
     */
    public static final int TX_LIST_OUTPUTS = 9;

    /**
     * 切换流式外发的声部。
     *
     * 推理一轮同时得出人声与伴奏，两路都会推给宿主（各约 892KB/块）：
     * 只推一路会让宿主切声部后拿不到之前的帧，切过去就是一段空白。
     * 宿主切换声部时调用本事务通知服务端，下一块起生效。
     *
     * 载荷：taskId、声部序号（0=人声 1=伴奏）。返回 1 表示已切换。
     */
    public static final int TX_SELECT_STEM = 10;

    /**
     * 删除一份已发布的产物。
     *
     * 宿主「重新分离」或用户清理时用。只能删本应用自己发布的公共文件，
     * 删不掉就返回 0（不抛异常，宿主据此提示）。
     *
     * 载荷：writeString(content uri)。返回 1 表示已删除。
     */
    public static final int TX_DELETE_OUTPUT = 11;

    /**
     * 查询当前任务正在外发的声部。
     *
     * 宿主重开面板或换绑服务后，靠它确认两侧认知是否一致。
     * 载荷：taskId。返回声部序号（0=人声 1=伴奏）；任务不在跑返回 -1。
     */
    public static final int TX_GET_ACTIVE_STEM = 12;

    /** 客户端回调（反向调用，由服务端 transact 到客户端 Binder）。 */
    public static final int CB_ON_PROGRESS = 101;
    public static final int CB_ON_FINISHED = 102;
    public static final int CB_ON_FAILED = 103;
    /** 一块推理出的人声 PCM（宿主侧播放）。载荷见 SeparationBinder.dispatchPcmChunk。 */
    public static final int CB_ON_PCM_CHUNK = 104;
    /** 推理流结束（正常收尾或取消）。 */
    public static final int CB_ON_PCM_END = 105;

    /** submit() 的失败返回值。 */
    public static final int SUBMIT_FAILED = -1;

    /**
     * 试听模式（submit 的 enablePreview 参数）。
     *
     * 平台本身不发声：有宿主回调时，潮汐把人声与伴奏 PCM 块经 {@link #CB_ON_PCM_CHUNK}
     * 推给宿主，由宿主播放并锚定进度条；没有回调时才退回本进程内 AudioTrack 试听。
     * 因此宿主点「实时分离」传 true 表示"我要收 PCM"，成品仍走文件通道回传。
     */
    public static final boolean PREVIEW_DEFAULT_ON_REALTIME = true;
}
