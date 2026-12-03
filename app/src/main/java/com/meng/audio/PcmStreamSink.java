package com.meng.audio;

/**
 * 推理结果流式出口。
 *
 * 实现有两种：
 * - {@link StreamingPcmPreview}：潮汐进程自己出声（旧行为，宿主无回调时兜底）。
 * - {@link RemotePcmStream}：把 PCM 块连同源时间轴帧号推给宿主回调，由宿主播放。
 *
 * 无论哪种实现，块的顺序与时间轴都必须严格对齐源曲：startFrame 是该块
 * 在**源曲 44.1kHz 立体声时间轴**上的起始帧号（已扣除 MDX 的 TRIM 头部），
 * 宿主据此把播放进度锚定回原曲位置。
 *
 * 一轮推理同时算出人声与伴奏两份，管线把两路都递进来（每路各调一次
 * {@link #enqueue}，stem 标明归属）。**两路都外发**：只发宿主正在听的那一路
 * 虽省一半流量，但宿主切声部后拿不到之前的帧，切过去就是一段空白；
 * 两路同发换来切换零等待。单路单块约 892KB（16-bit），仍在 Binder 事务池内。
 */
interface PcmStreamSink {
    /**
     * 提交一块已重建的 PCM。
     *
     * @param interleavedStereo 交错立体声 float 样本，取值 [-1, 1]
     * @param frames             本块帧数
     * @param startFrame         本块在源曲时间轴上的起始帧号
     * @param stem               本块属于哪个声部
     */
    void enqueue(float[] interleavedStereo, int frames, long startFrame,
                 AudioTaskControl progress, PcmStem stem) throws Exception;

    /** 推理结束：不再有新块，播放侧把已缓冲的内容放完。 */
    void finish();

    /** 立即停止（取消 / 任务失败）。 */
    void cancel();

    /** 供诊断日志使用的摘要。 */
    String summary();
}

/** 分离声部。伴奏是原曲减人声的残差，两路各自完整、相加即原曲。 */
enum PcmStem {
    /** 人声。 */
    VOCALS(0),
    /** 伴奏。 */
    ACCOMPANIMENT(1);

    /** 协议里传输的序号；宿主按此还原声部，未知值一律按人声处理。 */
    final int code;

    PcmStem(int code) {
        this.code = code;
    }

    static PcmStem fromCode(int code) {
        return code == ACCOMPANIMENT.code ? ACCOMPANIMENT : VOCALS;
    }
}
