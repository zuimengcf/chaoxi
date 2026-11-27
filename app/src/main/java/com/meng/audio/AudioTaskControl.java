package com.meng.audio;

interface AudioTaskControl {
    void onProgress(String stage, int percent);
    boolean isCancelled();

    default void onDiagnostic(String detail) {}

    default void checkCancelled() throws InterruptedException {
        if (isCancelled() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("Benchmark cancelled");
        }
    }
}
