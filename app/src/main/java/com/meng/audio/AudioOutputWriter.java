package com.meng.audio;

import java.io.File;
import java.io.IOException;

interface AudioOutputWriter extends AutoCloseable {
    void writeInterleaved(float[] samples, int frames) throws IOException;

    @Override
    void close() throws IOException;

    static AudioOutputWriter create(File destination, int sampleRate, AudioOutputFormat format,
                                    int mp3BitrateKbps) throws IOException {
        switch (format) {
            case WAV:
                return new WavWriter(destination, sampleRate);
            case MP3:
                return new Mp3Writer(destination, sampleRate, mp3BitrateKbps);
            case FLAC:
                return new FlacWriter(destination, sampleRate);
            default:
                throw new IllegalArgumentException("Unsupported audio output format: " + format);
        }
    }
}
