package com.meng.audio;

import android.content.Context;
import java.nio.ByteBuffer;

interface BenchmarkEngine extends AutoCloseable {
    String id();
    String label();
    String loadModel(Context context, String modelPath, int intraOpThreads, String graphName,
                     int dimF, int dimT) throws Exception;
    void infer(ByteBuffer input, ByteBuffer output) throws Exception;
    String diagnostic();
    String executionSummary();
    @Override void close();
}
