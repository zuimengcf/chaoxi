#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

#include "FLAC/stream_encoder.h"

namespace {

void throwIllegalState(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message);
}

FLAC__StreamEncoder* encoderFrom(jlong handle) {
    return reinterpret_cast<FLAC__StreamEncoder*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_meng_audio_FlacWriter_nativeCreate(
        JNIEnv* env, jclass, jstring destination, jint sampleRate,
        jint bitsPerSample, jint compressionLevel) {
    if (destination == nullptr || sampleRate <= 0 || bitsPerSample < 16 || bitsPerSample > 24 ||
        compressionLevel < 0 || compressionLevel > 8) {
        throwIllegalState(env, "Invalid FLAC encoder parameters");
        return 0;
    }
    const char* path = env->GetStringUTFChars(destination, nullptr);
    if (path == nullptr) return 0;

    FLAC__StreamEncoder* encoder = FLAC__stream_encoder_new();
    bool configured = encoder != nullptr;
    configured = configured && FLAC__stream_encoder_set_channels(encoder, 2);
    configured = configured && FLAC__stream_encoder_set_bits_per_sample(encoder, static_cast<uint32_t>(bitsPerSample));
    configured = configured && FLAC__stream_encoder_set_sample_rate(encoder, static_cast<uint32_t>(sampleRate));
    configured = configured && FLAC__stream_encoder_set_compression_level(encoder, static_cast<uint32_t>(compressionLevel));
    FLAC__StreamEncoderInitStatus status = FLAC__STREAM_ENCODER_INIT_STATUS_ENCODER_ERROR;
    if (configured) status = FLAC__stream_encoder_init_file(encoder, path, nullptr, nullptr);
    env->ReleaseStringUTFChars(destination, path);

    if (!configured || status != FLAC__STREAM_ENCODER_INIT_STATUS_OK) {
        if (encoder != nullptr) FLAC__stream_encoder_delete(encoder);
        throwIllegalState(env, "libFLAC initialization failed");
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(encoder));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_meng_audio_FlacWriter_nativeEncode(
        JNIEnv* env, jclass, jlong handle, jfloatArray interleaved, jint frames) {
    FLAC__StreamEncoder* encoder = encoderFrom(handle);
    if (encoder == nullptr || interleaved == nullptr || frames < 0 ||
        static_cast<jlong>(frames) * 2 > env->GetArrayLength(interleaved)) {
        throwIllegalState(env, "Invalid FLAC PCM buffer");
        return JNI_FALSE;
    }
    if (frames == 0) return JNI_TRUE;

    jfloat* samples = env->GetFloatArrayElements(interleaved, nullptr);
    if (samples == nullptr) return JNI_FALSE;
    std::vector<FLAC__int32> pcm(static_cast<size_t>(frames) * 2);
    constexpr float scale = 8388607.0f;
    for (size_t i = 0; i < pcm.size(); ++i) {
        float value = samples[i];
        if (!std::isfinite(value)) value = 0.0f;
        value = std::max(-1.0f, std::min(1.0f, value));
        pcm[i] = static_cast<FLAC__int32>(std::lround(value * scale));
    }
    env->ReleaseFloatArrayElements(interleaved, samples, JNI_ABORT);
    const FLAC__bool ok = FLAC__stream_encoder_process_interleaved(
            encoder, pcm.data(), static_cast<uint32_t>(frames));
    if (!ok) throwIllegalState(env, "libFLAC failed to encode PCM frames");
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_meng_audio_FlacWriter_nativeFinish(JNIEnv*, jclass, jlong handle) {
    FLAC__StreamEncoder* encoder = encoderFrom(handle);
    if (encoder == nullptr) return JNI_FALSE;
    const FLAC__bool ok = FLAC__stream_encoder_finish(encoder);
    FLAC__stream_encoder_delete(encoder);
    return ok ? JNI_TRUE : JNI_FALSE;
}
