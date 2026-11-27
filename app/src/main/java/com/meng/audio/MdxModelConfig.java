package com.meng.audio;

/** Per-model MDX geometry. Model-specific values are pinned in MdxModelProfile. */
final class MdxModelConfig {
    static final String INPUT_NAME = "input";
    static final String OUTPUT_NAME = "output";
    static final int SAMPLE_RATE = 44_100;
    static final int CHANNELS = 2;
    static final float OUTPUT_MAX_PEAK = 0.9f;
    static final double OVERLAP = 0.125;

    final int N_FFT;
    final int HOP_LENGTH;
    final int SEGMENT_FRAMES;
    final int DIM_F;
    final int DIM_T;
    final int TRIM;
    final int CHUNK_SIZE;
    final int GEN_SIZE;
    final int STEP;
    final int TENSOR_FLOATS;
    final int TENSOR_BYTES;

    MdxModelConfig(MdxModelProfile profile) {
        if (profile.demucs) throw new IllegalArgumentException("HTDemucs uses the time-domain pipeline");
        N_FFT = profile.nFft;
        HOP_LENGTH = profile.hopLength;
        SEGMENT_FRAMES = profile.dimT;
        DIM_F = profile.dimF;
        DIM_T = profile.dimT;
        TRIM = N_FFT / 2;
        CHUNK_SIZE = HOP_LENGTH * (SEGMENT_FRAMES - 1);
        GEN_SIZE = CHUNK_SIZE - 2 * TRIM;
        STEP = (int) ((1.0 - OVERLAP) * CHUNK_SIZE);
        TENSOR_FLOATS = 4 * DIM_F * DIM_T;
        TENSOR_BYTES = TENSOR_FLOATS * Float.BYTES;
        if (N_FFT <= 0 || (N_FFT & 1) != 0 || HOP_LENGTH <= 0 || DIM_F <= 0 || DIM_T < 2 || GEN_SIZE <= 0) {
            throw new IllegalArgumentException("Unsupported MDX geometry for " + profile.displayName);
        }
    }
}
