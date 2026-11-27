#include <jni.h>
#include <MNN/Interpreter.hpp>
#include <MNN/Tensor.hpp>
#include <algorithm>
#include <cstring>
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
struct EngineHandle {
    std::shared_ptr<MNN::Interpreter> interpreter;
    MNN::Session* session = nullptr;
    MNN::Tensor* input = nullptr;
    MNN::Tensor* output = nullptr;
    std::unique_ptr<MNN::Tensor> hostInput;
    std::unique_ptr<MNN::Tensor> hostOutput;
    size_t inputBytes = 0;
    size_t outputBytes = 0;
};

void throwJava(JNIEnv* env, const char* message) {
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass != nullptr) env->ThrowNew(exceptionClass, message);
}

bool isExpectedShape(const std::vector<int>& shape, int dimF, int dimT) {
    return shape.size() == 4 && shape[0] == 1 && shape[1] == 4 && shape[2] == dimF && shape[3] == dimT;
}

void releaseHandle(EngineHandle* handle) {
    if (handle == nullptr) return;
    if (handle->interpreter != nullptr && handle->session != nullptr) {
        handle->interpreter->releaseSession(handle->session);
        handle->session = nullptr;
    }
    delete handle;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_zuimeng_audiosep_benchmark_MnnEngine_nativeCreate(
        JNIEnv* env, jclass, jstring modelPath, jint backend, jint threads, jint dimF, jint dimT) {
    if (backend != 0) {
        throwJava(env, "此 APK 仅构建 MNN CPU；MNN-QNN/HTP 尚未配置 QAIRT SDK");
        return 0;
    }
    if (modelPath == nullptr || dimF <= 0 || dimT <= 0) {
        throwJava(env, "MNN model path 或模型形状无效");
        return 0;
    }
    const char* path = env->GetStringUTFChars(modelPath, nullptr);
    if (path == nullptr) return 0;
    std::unique_ptr<EngineHandle> handle(new EngineHandle());
    try {
        handle->interpreter.reset(MNN::Interpreter::createFromFile(path), MNN::Interpreter::destroy);
        env->ReleaseStringUTFChars(modelPath, path);
        path = nullptr;
        if (handle->interpreter == nullptr) throw std::runtime_error("MNN 无法读取 .mnn 模型");
        handle->interpreter->setSessionMode(MNN::Interpreter::Session_Release);
        MNN::ScheduleConfig schedule;
        schedule.type = MNN_FORWARD_CPU;
        schedule.backupType = MNN_FORWARD_CPU;
        schedule.numThread = std::max(1, static_cast<int>(threads));
        handle->session = handle->interpreter->createSession(schedule);
        if (handle->session == nullptr) throw std::runtime_error("MNN createSession 失败");
        handle->input = handle->interpreter->getSessionInput(handle->session, "input");
        if (handle->input == nullptr) throw std::runtime_error("MNN 模型缺少名为 input 的输入 tensor");
        const std::vector<int> expected{1, 4, static_cast<int>(dimF), static_cast<int>(dimT)};
        if (!isExpectedShape(handle->input->shape(), dimF, dimT)) {
            handle->interpreter->resizeTensor(handle->input, expected);
            handle->interpreter->resizeSession(handle->session);
            handle->input = handle->interpreter->getSessionInput(handle->session, "input");
        }
        handle->output = handle->interpreter->getSessionOutput(handle->session, "output");
        if (handle->input == nullptr || handle->output == nullptr) {
            throw std::runtime_error("MNN resize 后 input/output tensor 不可用");
        }
        if (!isExpectedShape(handle->input->shape(), dimF, dimT) ||
                !isExpectedShape(handle->output->shape(), dimF, dimT)) {
            std::ostringstream message;
            message << "MNN tensor shape 不匹配；input=[";
            for (size_t i = 0; i < handle->input->shape().size(); ++i) message << (i ? "," : "") << handle->input->shape()[i];
            message << "] output=[";
            for (size_t i = 0; i < handle->output->shape().size(); ++i) message << (i ? "," : "") << handle->output->shape()[i];
            message << "] expected=[1,4," << dimF << "," << dimT << "]";
            throw std::runtime_error(message.str());
        }
        if (handle->input->getType().code != halide_type_float ||
                handle->output->getType().code != halide_type_float) {
            throw std::runtime_error("MNN Kim Vocal 2 输入/输出必须为 float32");
        }
        handle->hostInput.reset(new MNN::Tensor(handle->input, MNN::Tensor::CAFFE));
        handle->hostOutput.reset(new MNN::Tensor(handle->output, MNN::Tensor::CAFFE));
        if (handle->hostInput->host<float>() == nullptr || handle->hostOutput->host<float>() == nullptr) {
            throw std::runtime_error("MNN host tensor 分配失败");
        }
        const size_t expectedBytes = static_cast<size_t>(4) * static_cast<size_t>(dimF) * static_cast<size_t>(dimT) * sizeof(float);
        if (static_cast<size_t>(handle->hostInput->elementSize()) * sizeof(float) != expectedBytes ||
                static_cast<size_t>(handle->hostOutput->elementSize()) * sizeof(float) != expectedBytes) {
            throw std::runtime_error("MNN host tensor 元素数不符合 Kim Vocal 2 输入几何");
        }
        handle->inputBytes = expectedBytes;
        handle->outputBytes = expectedBytes;
        return reinterpret_cast<jlong>(handle.release());
    } catch (const std::exception& error) {
        if (path != nullptr) env->ReleaseStringUTFChars(modelPath, path);
        throwJava(env, error.what());
        return 0;
    } catch (...) {
        if (path != nullptr) env->ReleaseStringUTFChars(modelPath, path);
        throwJava(env, "MNN nativeCreate 遇到未知错误");
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_zuimeng_audiosep_benchmark_MnnEngine_nativeRun(
        JNIEnv* env, jclass, jlong nativeHandle, jobject inputBuffer, jobject outputBuffer) {
    auto* handle = reinterpret_cast<EngineHandle*>(nativeHandle);
    if (handle == nullptr || inputBuffer == nullptr || outputBuffer == nullptr) {
        throwJava(env, "MNN session 或 tensor buffer 为空");
        return;
    }
    auto* inputData = static_cast<const float*>(env->GetDirectBufferAddress(inputBuffer));
    auto* outputData = static_cast<float*>(env->GetDirectBufferAddress(outputBuffer));
    const jlong inputCapacity = env->GetDirectBufferCapacity(inputBuffer);
    const jlong outputCapacity = env->GetDirectBufferCapacity(outputBuffer);
    if (inputData == nullptr || outputData == nullptr || inputCapacity < static_cast<jlong>(handle->inputBytes) ||
            outputCapacity < static_cast<jlong>(handle->outputBytes)) {
        throwJava(env, "MNN 需要容量足够的 direct ByteBuffer");
        return;
    }
    std::memcpy(handle->hostInput->host<float>(), inputData, handle->inputBytes);
    if (!handle->input->copyFromHostTensor(handle->hostInput.get())) {
        throwJava(env, "MNN input copyFromHostTensor 失败");
        return;
    }
    if (handle->interpreter->runSession(handle->session) != MNN::NO_ERROR) {
        throwJava(env, "MNN runSession 返回错误");
        return;
    }
    if (!handle->output->copyToHostTensor(handle->hostOutput.get())) {
        throwJava(env, "MNN output copyToHostTensor 失败");
        return;
    }
    std::memcpy(outputData, handle->hostOutput->host<float>(), handle->outputBytes);
}

extern "C" JNIEXPORT void JNICALL
Java_com_zuimeng_audiosep_benchmark_MnnEngine_nativeDestroy(JNIEnv*, jclass, jlong nativeHandle) {
    releaseHandle(reinterpret_cast<EngineHandle*>(nativeHandle));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_zuimeng_audiosep_benchmark_MnnEngine_nativeVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF(MNN::getVersion());
}
