package com.meng.audio;

/** Public intent contract for invoking Tide from the saltaudio host app. */
public final class SaltAudioContract {
    public static final String ACTION_SEPARATE = "com.meng.audio.action.SEPARATE";
    public static final String EXTRA_INPUT_URI = "com.meng.audio.extra.INPUT_URI";
    public static final String EXTRA_OUTPUT_URIS = "com.meng.audio.extra.OUTPUT_URIS";
    public static final String EXTRA_ERROR = "com.meng.audio.extra.ERROR";

    private SaltAudioContract() {}
}
