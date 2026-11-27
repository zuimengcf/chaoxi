#include <jni.h>
#include <cstdint>
#include <limits>
#include <vector>

#include "lame.h"

namespace {

void throwIllegalState(JNIEnv* env, const char* message) {
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr) env->ThrowNew(type, message);
}

lame_t encoderFrom(jlong handle) {
    return reinterpret_cast<lame_t>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_meng_audio_Mp3Writer_nativeCreate(
        JNIEnv* env, jclass, jint sampleRate, jint bitRateKbps) {
    if (sampleRate <= 0 || bitRateKbps < 128 || bitRateKbps > 320) {
        throwIllegalState(env, "Invalid MP3 encoder parameters");
        return 0;
    }
    lame_t encoder = lame_init();
    if (encoder == nullptr) {
        throwIllegalState(env, "lame_init failed");
        return 0;
    }
    const bool configured =
            lame_set_in_samplerate(encoder, sampleRate) == 0 &&
            lame_set_out_samplerate(encoder, sampleRate) == 0 &&
            lame_set_num_channels(encoder, 2) == 0 &&
            lame_set_mode(encoder, JOINT_STEREO) == 0 &&
            lame_set_brate(encoder, bitRateKbps) == 0 &&
            lame_set_quality(encoder, 2) == 0;
    if (!configured || lame_init_params(encoder) < 0) {
        lame_close(encoder);
        throwIllegalState(env, "LAME encoder initialization failed");
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(encoder));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_meng_audio_Mp3Writer_nativeEncode(
        JNIEnv* env, jclass, jlong handle, jfloatArray interleaved, jint frames, jbyteArray output) {
    lame_t encoder = encoderFrom(handle);
    if (encoder == nullptr || interleaved == nullptr || output == nullptr || frames < 0 ||
        static_cast<jlong>(frames) * 2 > env->GetArrayLength(interleaved)) {
        throwIllegalState(env, "Invalid MP3 PCM buffer");
        return -1;
    }
    if (frames == 0) return 0;
    const jlong requiredCapacity = static_cast<jlong>(frames) * 2 + 7200;
    if (requiredCapacity > env->GetArrayLength(output) ||
        static_cast<jlong>(frames) * 5 / 4 + 7200 > std::numeric_limits<int>::max()) {
        throwIllegalState(env, "MP3 output buffer is too small");
        return -1;
    }

    jfloat* samples = env->GetFloatArrayElements(interleaved, nullptr);
    if (samples == nullptr) return -1;
    const int capacity = static_cast<int>(static_cast<jlong>(frames) * 5 / 4 + 7200);
    std::vector<unsigned char> encoded(static_cast<size_t>(capacity));
    const int bytes = lame_encode_buffer_interleaved_ieee_float(
            encoder, samples, frames, encoded.data(), capacity);
    env->ReleaseFloatArrayElements(interleaved, samples, JNI_ABORT);
    if (bytes < 0 || bytes > capacity) {
        throwIllegalState(env, "LAME MP3 encoding failed");
        return -1;
    }
    if (bytes > 0) env->SetByteArrayRegion(output, 0, bytes, reinterpret_cast<const jbyte*>(encoded.data()));
    return bytes;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_meng_audio_Mp3Writer_nativeFlush(
        JNIEnv* env, jclass, jlong handle, jbyteArray output) {
    lame_t encoder = encoderFrom(handle);
    if (encoder == nullptr || output == nullptr || env->GetArrayLength(output) < 7200) {
        throwIllegalState(env, "Invalid MP3 flush buffer");
        return -1;
    }
    std::vector<unsigned char> tail(7200);
    const int bytes = lame_encode_flush(encoder, tail.data(), static_cast<int>(tail.size()));
    if (bytes < 0 || bytes > static_cast<int>(tail.size())) {
        throwIllegalState(env, "LAME MP3 flush failed");
        return -1;
    }
    if (bytes > 0) env->SetByteArrayRegion(output, 0, bytes, reinterpret_cast<const jbyte*>(tail.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL
Java_com_meng_audio_Mp3Writer_nativeClose(JNIEnv*, jclass, jlong handle) {
    lame_t encoder = encoderFrom(handle);
    if (encoder != nullptr) lame_close(encoder);
}
