package com.meng.audio;

enum AudioOutputFormat {
    WAV("WAV", "wav", "audio/wav"),
    MP3("MP3", "mp3", "audio/mpeg"),
    FLAC("FLAC", "flac", "audio/flac");

    final String label;
    final String extension;
    final String mimeType;

    AudioOutputFormat(String label, String extension, String mimeType) {
        this.label = label;
        this.extension = extension;
        this.mimeType = mimeType;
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
