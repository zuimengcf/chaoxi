package com.meng.audio;

import org.jtransforms.fft.FloatFFT_1D;
import java.nio.FloatBuffer;
import java.util.Arrays;

/** Float32 CPU STFT/iSTFT matching the audio-separator MDX implementation. */
final class AudioDsp {
    private final MdxModelConfig config;
    private final FloatFFT_1D fft;
    private final float[] hann;
    private final float[] inverseDenominator;
    /** 复用的工作缓冲：每次 FFT 前由调用方 Arrays.fill 清零，杜绝每块新分配。 */
    private final float[] complex;

    AudioDsp(MdxModelConfig config) {
        this.config = config;
        this.fft = new FloatFFT_1D(config.N_FFT);
        this.hann = new float[config.N_FFT];
        this.inverseDenominator = new float[config.CHUNK_SIZE + config.N_FFT];
        this.complex = new float[2 * config.N_FFT];
        for (int i = 0; i < hann.length; i++) {
            hann[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / config.N_FFT));
        }
        Arrays.fill(inverseDenominator, 0f);
        for (int frame = 0; frame < config.DIM_T; frame++) {
            int start = frame * config.HOP_LENGTH;
            for (int i = 0; i < hann.length; i++) {
                float w = hann[i];
                inverseDenominator[start + i] += w * w;
            }
        }
    }

    /** Input is interleaved stereo, exactly CHUNK_SIZE frames; output is [4, DIM_F, DIM_T]. */
    void stft(float[] stereo, FloatBuffer output) {
        if (stereo.length < config.CHUNK_SIZE * 2) throw new IllegalArgumentException("Short audio chunk");
        if (output.capacity() < config.TENSOR_FLOATS) throw new IllegalArgumentException("Short spectrum buffer");
        output.clear();
        float[] complex = this.complex;
        for (int channel = 0; channel < 2; channel++) {
            for (int frame = 0; frame < config.DIM_T; frame++) {
                Arrays.fill(complex, 0f);
                int center = frame * config.HOP_LENGTH;
                for (int n = 0; n < config.N_FFT; n++) {
                    int sourceIndex = reflectIndex(center + n - config.TRIM, config.CHUNK_SIZE);
                    complex[n] = stereo[sourceIndex * 2 + channel] * hann[n];
                }
                fft.realForwardFull(complex);
                for (int bin = 3; bin < config.DIM_F; bin++) {
                    int outRe = ((channel * 2) * config.DIM_F + bin) * config.DIM_T + frame;
                    int outIm = ((channel * 2 + 1) * config.DIM_F + bin) * config.DIM_T + frame;
                    output.put(outRe, complex[bin * 2]);
                    output.put(outIm, complex[bin * 2 + 1]);
                }
            }
        }
    }

    /** Consumes [4, DIM_F, DIM_T] float32 output and writes interleaved stereo CHUNK_SIZE frames. */
    void istft(FloatBuffer spectrum, float[] stereoOutput) {
        if (spectrum.capacity() < config.TENSOR_FLOATS) throw new IllegalArgumentException("Short spectrum buffer");
        if (stereoOutput.length < config.CHUNK_SIZE * 2) throw new IllegalArgumentException("Short output chunk");
        Arrays.fill(stereoOutput, 0, config.CHUNK_SIZE * 2, 0f);
        float[] complex = this.complex;
        int centeredStart = config.TRIM;
        for (int channel = 0; channel < 2; channel++) {
            for (int frame = 0; frame < config.DIM_T; frame++) {
                Arrays.fill(complex, 0f);
                for (int bin = 0; bin < config.DIM_F; bin++) {
                    int reIndex = ((channel * 2) * config.DIM_F + bin) * config.DIM_T + frame;
                    int imIndex = ((channel * 2 + 1) * config.DIM_F + bin) * config.DIM_T + frame;
                    float real = spectrum.get(reIndex);
                    float imag = spectrum.get(imIndex);
                    complex[bin * 2] = real;
                    complex[bin * 2 + 1] = imag;
                    if (bin > 0 && bin < config.N_FFT / 2) {
                        int mirror = config.N_FFT - bin;
                        complex[mirror * 2] = real;
                        complex[mirror * 2 + 1] = -imag;
                    }
                }
                fft.complexInverse(complex, true);
                int frameStart = frame * config.HOP_LENGTH;
                for (int n = 0; n < config.N_FFT; n++) {
                    int centered = frameStart + n - centeredStart;
                    if (centered >= 0 && centered < config.CHUNK_SIZE) {
                        float denom = inverseDenominator[frameStart + n];
                        if (denom > 1.0e-10f) {
                            stereoOutput[centered * 2 + channel] += complex[n * 2] * hann[n] / denom;
                        }
                    }
                }
            }
        }
    }

    private static int reflectIndex(int index, int length) {
        if (length < 2) return 0;
        while (index < 0 || index >= length) {
            if (index < 0) index = -index;
            if (index >= length) index = 2 * length - 2 - index;
        }
        return index;
    }
}
