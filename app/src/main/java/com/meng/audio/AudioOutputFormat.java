package com.meng.audio;

enum AudioOutputFormat {
    WAV("WAV", "wav", "audio/wav"),
    MP3("MP3", "mp3", "audio/mpeg"),
    FLAC("FLAC", "flac", "audio/flac"),
    M4A("M4A (AAC)", "m4a", "audio/mp4"),
    OPUS("OPUS", "opus", "audio/ogg");

    final String label;
    final String extension;
    final String mimeType;

    AudioOutputFormat(String label, String extension, String mimeType) {
        this.label = label;
        this.extension = extension;
        this.mimeType = mimeType;
    }

    /** 是否需要码率参数（有损压缩格式）。 */
    boolean usesBitrate() {
        return this == MP3 || this == M4A || this == OPUS;
    }

    /** Spinner 标签按枚举顺序生成，保证位置与 values() 一一对应（杜绝错位）。 */
    static String[] fromAllLabels() {
        AudioOutputFormat[] values = values();
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) labels[i] = values[i].label;
        return labels;
    }
    static AudioOutputFormat fromPreference(String value) {
        if (value == null) return MP3;
        try {
            return valueOf(value);
        } catch (IllegalArgumentException ignored) {
            return MP3;
        }
    }
}
