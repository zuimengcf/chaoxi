#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <QNN/QnnInterface.h>
#include <QNN/QnnCommon.h>
#include <QNN/HTP/QnnHtpCommon.h>
#include <QNN/System/QnnSystemInterface.h>
#include <QNN/QnnContext.h>
#include <QNN/QnnGraph.h>
#include <QNN/QnnTypes.h>
#include <algorithm>
#include <cstdint>
#include <fstream>
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr char kLogTag[] = "QnnDirectBenchmark";
constexpr uint32_t kHtpBackendId = QNN_BACKEND_ID_HTP;
constexpr uint64_t kMaxBinaryBytes = 200ULL * 1024ULL * 1024ULL;

void throwJava(JNIEnv* env, const std::string& message) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) env->ThrowNew(cls, message.c_str());
}

std::string qnnStatus(const char* stage, Qnn_ErrorHandle_t status) {
    std::ostringstream out;
    out << stage << " failed: QNN status=" << static_cast<unsigned long long>(status)
        << " (code=" << static_cast<unsigned long long>(QNN_GET_ERROR_CODE(status));
    if (QNN_GET_ERROR_CODE(status) == QNN_DEVICE_ERROR_INVALID_CONFIG) {
        out << ", name=QNN_DEVICE_ERROR_INVALID_CONFIG";
    }
    out << ")";
    return out.str();
}

void requireQnn(Qnn_ErrorHandle_t status, const char* stage) {
    if (status != QNN_SUCCESS) throw std::runtime_error(qnnStatus(stage, status));
}

std::string dlError(const char* stage) {
    const char* error = dlerror();
    return std::string(stage) + ": " + (error == nullptr ? "dynamic loader returned no detail" : error);
}

class UtfChars {
public:
    UtfChars(JNIEnv* env, jstring value) : env_(env), value_(value) {
        if (value_ != nullptr) chars_ = env_->GetStringUTFChars(value_, nullptr);
    }
    ~UtfChars() { if (chars_ != nullptr) env_->ReleaseStringUTFChars(value_, chars_); }
    const char* get() const { return chars_; }
private:
    JNIEnv* env_;
    jstring value_;
    const char* chars_ = nullptr;
};

struct BinaryInfoView {
    uint32_t backendId = 0;
    uint32_t socModel = 0;
    const char* buildId = nullptr;
    const char* socVersion = nullptr;
    uint32_t numGraphs = 0;
    QnnSystemContext_GraphInfo_t* graphs = nullptr;
};

BinaryInfoView viewBinaryInfo(const QnnSystemContext_BinaryInfo_t* info) {
    if (info == nullptr) throw std::runtime_error("QNN System returned null binary metadata");
    BinaryInfoView view;
    switch (info->version) {
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1:
            view.backendId = info->contextBinaryInfoV1.backendId;
            view.buildId = info->contextBinaryInfoV1.buildId;
            view.socVersion = info->contextBinaryInfoV1.socVersion;
            view.numGraphs = info->contextBinaryInfoV1.numGraphs;
            view.graphs = info->contextBinaryInfoV1.graphs;
            break;
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2:
            view.backendId = info->contextBinaryInfoV2.backendId;
            view.buildId = info->contextBinaryInfoV2.buildId;
            view.socVersion = info->contextBinaryInfoV2.socVersion;
            view.numGraphs = info->contextBinaryInfoV2.numGraphs;
            view.graphs = info->contextBinaryInfoV2.graphs;
            break;
        case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3:
            view.backendId = info->contextBinaryInfoV3.backendId;
            view.buildId = info->contextBinaryInfoV3.buildId;
            view.socVersion = info->contextBinaryInfoV3.socVersion;
            view.socModel = info->contextBinaryInfoV3.socModel;
            view.numGraphs = info->contextBinaryInfoV3.numGraphs;
            view.graphs = info->contextBinaryInfoV3.graphs;
            break;
        default:
            throw std::runtime_error("Unsupported QNN context metadata version");
    }
    return view;
}

struct GraphInfoView {
    const char* name = nullptr;
    uint32_t numInputs = 0;
    Qnn_Tensor_t* inputs = nullptr;
    uint32_t numOutputs = 0;
    Qnn_Tensor_t* outputs = nullptr;
};

GraphInfoView viewGraphInfo(const QnnSystemContext_GraphInfo_t& info) {
    GraphInfoView view;
    switch (info.version) {
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1:
            view.name = info.graphInfoV1.graphName;
            view.numInputs = info.graphInfoV1.numGraphInputs;
            view.inputs = info.graphInfoV1.graphInputs;
            view.numOutputs = info.graphInfoV1.numGraphOutputs;
            view.outputs = info.graphInfoV1.graphOutputs;
            break;
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2:
            view.name = info.graphInfoV2.graphName;
            view.numInputs = info.graphInfoV2.numGraphInputs;
            view.inputs = info.graphInfoV2.graphInputs;
            view.numOutputs = info.graphInfoV2.numGraphOutputs;
            view.outputs = info.graphInfoV2.graphOutputs;
            break;
        case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3:
            view.name = info.graphInfoV3.graphName;
            view.numInputs = info.graphInfoV3.numGraphInputs;
            view.inputs = info.graphInfoV3.graphInputs;
            view.numOutputs = info.graphInfoV3.numGraphOutputs;
            view.outputs = info.graphInfoV3.graphOutputs;
            break;
        default:
            throw std::runtime_error("Unsupported QNN graph metadata version");
    }
    return view;
}

const char* tensorName(const Qnn_Tensor_t& tensor) {
    if (tensor.version == QNN_TENSOR_VERSION_1) return tensor.v1.name;
    if (tensor.version == QNN_TENSOR_VERSION_2) return tensor.v2.name;
    return nullptr;
}

Qnn_TensorType_t tensorType(const Qnn_Tensor_t& tensor) {
    if (tensor.version == QNN_TENSOR_VERSION_1) return tensor.v1.type;
    if (tensor.version == QNN_TENSOR_VERSION_2) return tensor.v2.type;
    return QNN_TENSOR_TYPE_UNDEFINED;
}

Qnn_DataType_t tensorDataType(const Qnn_Tensor_t& tensor) {
    if (tensor.version == QNN_TENSOR_VERSION_1) return tensor.v1.dataType;
    if (tensor.version == QNN_TENSOR_VERSION_2) return tensor.v2.dataType;
    return QNN_DATATYPE_UNDEFINED;
}

uint32_t tensorRank(const Qnn_Tensor_t& tensor) {
    if (tensor.version == QNN_TENSOR_VERSION_1) return tensor.v1.rank;
    if (tensor.version == QNN_TENSOR_VERSION_2) return tensor.v2.rank;
    return 0;
}

const uint32_t* tensorDimensions(const Qnn_Tensor_t& tensor) {
    if (tensor.version == QNN_TENSOR_VERSION_1) return tensor.v1.dimensions;
    if (tensor.version == QNN_TENSOR_VERSION_2) return tensor.v2.dimensions;
    return nullptr;
}

std::string shapeString(const Qnn_Tensor_t& tensor) {
    std::ostringstream out;
    out << '[';
    const uint32_t* dims = tensorDimensions(tensor);
    for (uint32_t i = 0; i < tensorRank(tensor); ++i) out << (i == 0 ? "" : ",") << (dims == nullptr ? 0 : dims[i]);
    out << ']';
    return out.str();
}

void validateTensor(const Qnn_Tensor_t& tensor, const char* expectedName, Qnn_TensorType_t expectedType,
                    uint32_t dimF, uint32_t dimT) {
    const char* name = tensorName(tensor);
    const uint32_t* dims = tensorDimensions(tensor);
    if (name == nullptr || expectedName != std::string(name)) {
        throw std::runtime_error(std::string("QNN graph tensor name mismatch; expected=") + expectedName +
                                 ", actual=" + (name == nullptr ? "<null>" : name));
    }
    if (tensorType(tensor) != expectedType) {
        throw std::runtime_error(std::string("QNN tensor type mismatch for ") + expectedName);
    }
    if (tensorDataType(tensor) != QNN_DATATYPE_FLOAT_32) {
        throw std::runtime_error(std::string("QNN tensor is not FP32: ") + expectedName);
    }
    if (tensorRank(tensor) != 4 || dims == nullptr || dims[0] != 1 || dims[1] != 4 ||
            dims[2] != dimF || dims[3] != dimT) {
        throw std::runtime_error(std::string("QNN tensor shape mismatch for ") + expectedName +
                                 "; actual=" + shapeString(tensor));
    }
}

void bindClientBuffer(Qnn_Tensor_t& tensor, void* data, uint32_t bytes) {
    if (tensor.version == QNN_TENSOR_VERSION_1) {
        tensor.v1.memType = QNN_TENSORMEMTYPE_RAW;
        tensor.v1.clientBuf.data = data;
        tensor.v1.clientBuf.dataSize = bytes;
    } else if (tensor.version == QNN_TENSOR_VERSION_2) {
        tensor.v2.memType = QNN_TENSORMEMTYPE_RAW;
        tensor.v2.clientBuf.data = data;
        tensor.v2.clientBuf.dataSize = bytes;
    } else {
        throw std::runtime_error("Unsupported QNN tensor version for graph execution");
    }
}

struct EngineHandle {
    void* htpLibrary = nullptr;
    void* systemLibrary = nullptr;
    const QnnInterface_t* qnn = nullptr;
    const QnnSystemInterface_t* system = nullptr;
    QnnSystemContext_Handle_t systemContext = nullptr;
    const QnnSystemContext_BinaryInfo_t* binaryInfo = nullptr;
    Qnn_BackendHandle_t backend = nullptr;
    Qnn_DeviceHandle_t device = nullptr;
    Qnn_ContextHandle_t context = nullptr;
    Qnn_GraphHandle_t graph = nullptr;
    Qnn_Tensor_t inputTemplate = QNN_TENSOR_INIT;
    Qnn_Tensor_t outputTemplate = QNN_TENSOR_INIT;
    std::vector<uint8_t> binary;
    uint32_t dimF = 0;
    uint32_t dimT = 0;
    uint32_t tensorBytes = 0;
    std::string description;
};

void releaseEngine(EngineHandle* handle) {
    if (handle == nullptr) return;
    if (handle->context != nullptr && handle->qnn != nullptr &&
            handle->qnn->QNN_INTERFACE_VER_NAME.contextFree != nullptr) {
        handle->qnn->QNN_INTERFACE_VER_NAME.contextFree(handle->context, nullptr);
        handle->context = nullptr;
    }
    if (handle->device != nullptr && handle->qnn != nullptr &&
            handle->qnn->QNN_INTERFACE_VER_NAME.deviceFree != nullptr) {
        handle->qnn->QNN_INTERFACE_VER_NAME.deviceFree(handle->device);
        handle->device = nullptr;
    }
    if (handle->backend != nullptr && handle->qnn != nullptr &&
            handle->qnn->QNN_INTERFACE_VER_NAME.backendFree != nullptr) {
        handle->qnn->QNN_INTERFACE_VER_NAME.backendFree(handle->backend);
        handle->backend = nullptr;
    }
    if (handle->systemContext != nullptr && handle->system != nullptr &&
            handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextFree != nullptr) {
        handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextFree(handle->systemContext);
        handle->systemContext = nullptr;
    }
    if (handle->systemLibrary != nullptr) dlclose(handle->systemLibrary);
    if (handle->htpLibrary != nullptr) dlclose(handle->htpLibrary);
    delete handle;
}

void* openLibrary(const std::string& directory, const char* name) {
    const std::string path = directory + "/" + name;
    void* library = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) throw std::runtime_error(dlError(path.c_str()));
    return library;
}

void verifyRuntimeFiles(const std::string& directory, uint32_t htpArch) {
    const std::string stub = "libQnnHtpV" + std::to_string(htpArch) + "Stub.so";
    const std::string skel = "libQnnHtpV" + std::to_string(htpArch) + "Skel.so";
    const char* required[] = {"libQnnHtp.so", "libQnnSystem.so", stub.c_str(), skel.c_str()};
    for (const char* name : required) {
        std::ifstream file(directory + "/" + name, std::ios::binary);
        if (!file.good()) throw std::runtime_error(std::string("Missing HTP v") + std::to_string(htpArch) +
                                                   " runtime file: " + name);
    }
}

void loadBinary(const std::string& path, std::vector<uint8_t>* bytes) {
    std::ifstream input(path, std::ios::binary | std::ios::ate);
    if (!input) throw std::runtime_error("Cannot open QNN Context Binary: " + path);
    const std::streamoff length = input.tellg();
    if (length <= 0 || static_cast<uint64_t>(length) > kMaxBinaryBytes) {
        throw std::runtime_error("QNN Context Binary length is outside the safe limit");
    }
    bytes->resize(static_cast<size_t>(length));
    input.seekg(0, std::ios::beg);
    if (!input.read(reinterpret_cast<char*>(bytes->data()), length)) {
        throw std::runtime_error("Cannot read complete QNN Context Binary");
    }
}

const QnnInterface_t* selectHtpProvider(void* library, uint32_t binaryBackendId) {
    using GetProvidersFn = Qnn_ErrorHandle_t (*)(const QnnInterface_t***, uint32_t*);
    auto getProviders = reinterpret_cast<GetProvidersFn>(dlsym(library, "QnnInterface_getProviders"));
    if (getProviders == nullptr) throw std::runtime_error(dlError("dlsym(QnnInterface_getProviders)"));
    const QnnInterface_t** providers = nullptr;
    uint32_t count = 0;
    requireQnn(getProviders(&providers, &count), "QnnInterface_getProviders");
    for (uint32_t i = 0; i < count; ++i) {
        if (providers[i] != nullptr && providers[i]->backendId == binaryBackendId) return providers[i];
    }
    throw std::runtime_error("Loaded QNN HTP library has no provider matching binary backend_id=" +
                             std::to_string(binaryBackendId));
}

const QnnSystemInterface_t* selectSystemProvider(void* library) {
    using GetProvidersFn = Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t***, uint32_t*);
    auto getProviders = reinterpret_cast<GetProvidersFn>(dlsym(library, "QnnSystemInterface_getProviders"));
    if (getProviders == nullptr) throw std::runtime_error(dlError("dlsym(QnnSystemInterface_getProviders)"));
    const QnnSystemInterface_t** providers = nullptr;
    uint32_t count = 0;
    requireQnn(getProviders(&providers, &count), "QnnSystemInterface_getProviders");
    if (count == 0 || providers == nullptr || providers[0] == nullptr) {
        throw std::runtime_error("QNN System library returned no interface provider");
    }
    return providers[0];
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_meng_audio_DirectQnnEngine_nativeCreate(
        JNIEnv* env, jclass, jstring binaryPath, jstring runtimeDirectory, jstring graphName,
        jint dimF, jint dimT, jint htpArchArg, jint expectedSocModel) {
    if (binaryPath == nullptr || runtimeDirectory == nullptr || graphName == nullptr || dimF <= 0 || dimT <= 0 ||
        htpArchArg <= 0 || expectedSocModel <= 0) {
        throwJava(env, "QNN direct loader arguments are invalid");
        return 0;
    }
    UtfChars binaryChars(env, binaryPath);
    UtfChars libraryChars(env, runtimeDirectory);
    UtfChars graphChars(env, graphName);
    if (binaryChars.get() == nullptr || libraryChars.get() == nullptr || graphChars.get() == nullptr) {
        throwJava(env, "Cannot read QNN direct loader arguments from Java");
        return 0;
    }

    std::unique_ptr<EngineHandle, void(*)(EngineHandle*)> handle(new EngineHandle(), releaseEngine);
    try {
        const std::string binaryFile(binaryChars.get());
        const std::string libraryDirectory(libraryChars.get());
        const std::string expectedGraph(graphChars.get());
        const uint32_t htpArch = static_cast<uint32_t>(htpArchArg);
        const uint32_t expectedSoc = static_cast<uint32_t>(expectedSocModel);
        handle->dimF = static_cast<uint32_t>(dimF);
        handle->dimT = static_cast<uint32_t>(dimT);
        const uint64_t elements = 4ULL * handle->dimF * handle->dimT;
        if (elements > UINT32_MAX / sizeof(float)) throw std::runtime_error("QNN tensor byte size overflows uint32");
        handle->tensorBytes = static_cast<uint32_t>(elements * sizeof(float));

        if (setenv("ADSP_LIBRARY_PATH", libraryDirectory.c_str(), 1) != 0) {
            throw std::runtime_error("Cannot set ADSP_LIBRARY_PATH for HTP runtime");
        }
        verifyRuntimeFiles(libraryDirectory, htpArch);
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Loading externally imported QNN HTP v%u from %s",
                            htpArch, libraryDirectory.c_str());
        handle->htpLibrary = openLibrary(libraryDirectory, "libQnnHtp.so");
        handle->systemLibrary = openLibrary(libraryDirectory, "libQnnSystem.so");
        handle->system = selectSystemProvider(handle->systemLibrary);
        if (handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextCreate == nullptr ||
                handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextGetMetaData == nullptr ||
                handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextFree == nullptr) {
            throw std::runtime_error("QNN System interface is missing required metadata functions");
        }
        requireQnn(handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextCreate(&handle->systemContext),
                   "QnnSystemContext_create");

        loadBinary(binaryFile, &handle->binary);
        requireQnn(handle->system->QNN_SYSTEM_INTERFACE_VER_NAME.systemContextGetMetaData(
                           handle->systemContext, handle->binary.data(), handle->binary.size(), &handle->binaryInfo),
                   "QnnSystemContext_getMetaData");
        BinaryInfoView binaryInfo = viewBinaryInfo(handle->binaryInfo);
        if (binaryInfo.backendId != kHtpBackendId) {
            throw std::runtime_error("Context Binary backend_id is not HTP (expected 6, got " +
                                     std::to_string(binaryInfo.backendId) + ")");
        }
        if (binaryInfo.socModel != 0 && binaryInfo.socModel != expectedSoc) {
            throw std::runtime_error("Context Binary socModel mismatch (expected " + std::to_string(expectedSoc) +
                                     ", got " + std::to_string(binaryInfo.socModel) + ")");
        }
        if (binaryInfo.numGraphs == 0 || binaryInfo.graphs == nullptr) {
            throw std::runtime_error("Context Binary contains no graph metadata");
        }

        GraphInfoView selectedGraph;
        bool graphFound = false;
        for (uint32_t i = 0; i < binaryInfo.numGraphs; ++i) {
            GraphInfoView candidate = viewGraphInfo(binaryInfo.graphs[i]);
            if (candidate.name != nullptr && expectedGraph == candidate.name) {
                selectedGraph = candidate;
                graphFound = true;
                break;
            }
        }
        if (!graphFound) throw std::runtime_error("Expected graph not found in Context Binary: " + expectedGraph);
        if (selectedGraph.numInputs != 1 || selectedGraph.inputs == nullptr ||
                selectedGraph.numOutputs != 1 || selectedGraph.outputs == nullptr) {
            throw std::runtime_error("Selected QNN Context Binary graph must expose one input and one output");
        }
        validateTensor(selectedGraph.inputs[0], "input", QNN_TENSOR_TYPE_APP_WRITE,
                       handle->dimF, handle->dimT);
        validateTensor(selectedGraph.outputs[0], "output", QNN_TENSOR_TYPE_APP_READ,
                       handle->dimF, handle->dimT);
        handle->inputTemplate = selectedGraph.inputs[0];
        handle->outputTemplate = selectedGraph.outputs[0];

        handle->qnn = selectHtpProvider(handle->htpLibrary, binaryInfo.backendId);
        const auto& api = handle->qnn->QNN_INTERFACE_VER_NAME;
        if (api.backendCreate == nullptr || api.backendFree == nullptr || api.deviceCreate == nullptr ||
                api.deviceFree == nullptr || api.contextCreateFromBinary == nullptr || api.contextFree == nullptr ||
                api.graphRetrieve == nullptr || api.graphExecute == nullptr) {
            throw std::runtime_error("QNN HTP interface is missing a required context/graph function");
        }
        requireQnn(api.backendCreate(nullptr, nullptr, &handle->backend), "QnnBackend_create(HTP)");
        __android_log_print(ANDROID_LOG_INFO, kLogTag,
                            "Creating default QNN HTP device with config=nullptr; expected binary target soc=%u/HTP v%u; CPU session disabled",
                            static_cast<unsigned>(expectedSoc), htpArch);
        requireQnn(api.deviceCreate(nullptr, nullptr, &handle->device),
                   "QnnDevice_create(HTP, config=nullptr/default)");
        if (api.contextValidateBinary != nullptr) {
            requireQnn(api.contextValidateBinary(handle->backend, handle->device, nullptr, handle->binary.data(),
                                                 handle->binary.size()),
                       "QnnContext_validateBinary(device=default_config)");
        }
        requireQnn(api.contextCreateFromBinary(handle->backend, handle->device, nullptr, handle->binary.data(),
                                               handle->binary.size(), &handle->context, nullptr),
                   "QnnContext_createFromBinary(device=default_config)");
        requireQnn(api.graphRetrieve(handle->context, expectedGraph.c_str(), &handle->graph),
                   "QnnGraph_retrieve");

        std::ostringstream description;
        description << "QNN_DIRECT_CONTEXT_READY | backend=HTP(6); graph=" << expectedGraph
                    << "; metadata_version=" << static_cast<uint32_t>(handle->binaryInfo->version)
                    << "; socModel=" << (binaryInfo.socModel == 0 ? "not-reported" : std::to_string(binaryInfo.socModel))
                    << "; htp_arch=v" << htpArch
                    << "; buildId=" << (binaryInfo.buildId == nullptr ? "not-reported" : binaryInfo.buildId)
                    << "; input=" << tensorName(handle->inputTemplate) << shapeString(handle->inputTemplate)
                    << "; output=" << tensorName(handle->outputTemplate) << shapeString(handle->outputTemplate)
                    << "; graph=restored_from_finalized_context_binary; runtime_dir=" << libraryDirectory;
        handle->description = description.str();
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "%s", handle->description.c_str());
        return reinterpret_cast<jlong>(handle.release());
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "QNN context initialization failed: %s", error.what());
        throwJava(env, error.what());
        return 0;
    } catch (...) {
        throwJava(env, "QNN direct context initialization failed with an unknown native error");
        return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_meng_audio_DirectQnnEngine_nativeDescribe(
        JNIEnv* env, jclass, jlong nativeHandle) {
    auto* handle = reinterpret_cast<EngineHandle*>(nativeHandle);
    if (handle == nullptr) return env->NewStringUTF("QNN context handle is null");
    return env->NewStringUTF(handle->description.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_meng_audio_DirectQnnEngine_nativeRun(
        JNIEnv* env, jclass, jlong nativeHandle, jobject inputBuffer, jobject outputBuffer) {
    auto* handle = reinterpret_cast<EngineHandle*>(nativeHandle);
    if (handle == nullptr || inputBuffer == nullptr || outputBuffer == nullptr) {
        throwJava(env, "QNN graph or direct tensor buffer is null");
        return;
    }
    void* input = env->GetDirectBufferAddress(inputBuffer);
    void* output = env->GetDirectBufferAddress(outputBuffer);
    const jlong inputCapacity = env->GetDirectBufferCapacity(inputBuffer);
    const jlong outputCapacity = env->GetDirectBufferCapacity(outputBuffer);
    if (input == nullptr || output == nullptr || inputCapacity < handle->tensorBytes ||
            outputCapacity < handle->tensorBytes) {
        throwJava(env, "QNN requires direct ByteBuffers with at least the validated FP32 tensor size");
        return;
    }
    Qnn_Tensor_t inputTensor = handle->inputTemplate;
    Qnn_Tensor_t outputTensor = handle->outputTemplate;
    try {
        bindClientBuffer(inputTensor, input, handle->tensorBytes);
        bindClientBuffer(outputTensor, output, handle->tensorBytes);
        const Qnn_ErrorHandle_t status = handle->qnn->QNN_INTERFACE_VER_NAME.graphExecute(
                handle->graph, &inputTensor, 1, &outputTensor, 1, nullptr, nullptr);
        if (status != QNN_SUCCESS) throw std::runtime_error(qnnStatus("QnnGraph_execute(HTP)", status));
    } catch (const std::exception& error) {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "QNN graph execution failed: %s", error.what());
        throwJava(env, error.what());
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_meng_audio_DirectQnnEngine_nativeDestroy(
        JNIEnv*, jclass, jlong nativeHandle) {
    releaseEngine(reinterpret_cast<EngineHandle*>(nativeHandle));
}
