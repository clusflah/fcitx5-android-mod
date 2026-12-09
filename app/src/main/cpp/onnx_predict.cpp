/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Minimal JNI wrapper around the bundled libonnxruntime.so (from sherpa-onnx)
 * for offline next-word / short-phrase prediction.
 */
#include <jni.h>
#include <dlfcn.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <numeric>
#include <string>
#include <vector>

#include "third_party/onnxruntime_c_api.h"

namespace {

using OrtGetApiBaseFn = const OrtApiBase *(ORT_API_CALL *)(void);

struct OrtRuntime {
    void *dl = nullptr;
    const OrtApi *api = nullptr;
    OrtEnv *env = nullptr;
    OrtMemoryInfo *cpuMem = nullptr;
    std::string initError;
};

OrtRuntime &getOrt() {
    static OrtRuntime rt;
    static std::once_flag once;
    std::call_once(once, []() {
        rt.dl = dlopen("libonnxruntime.so", RTLD_LAZY | RTLD_LOCAL);
        if (!rt.dl) {
            const char *err = dlerror();
            rt.initError = std::string("dlopen(libonnxruntime.so) failed: ") + (err ? err : "unknown");
            return;
        }
        auto getBase = reinterpret_cast<OrtGetApiBaseFn>(dlsym(rt.dl, "OrtGetApiBase"));
        if (!getBase) {
            rt.initError = "dlsym(OrtGetApiBase) failed";
            return;
        }
        const OrtApiBase *base = getBase();
        if (!base) {
            rt.initError = "OrtGetApiBase() returned null";
            return;
        }
        rt.api = base->GetApi(ORT_API_VERSION);
        if (!rt.api) {
            rt.initError = "OrtApiBase::GetApi(ORT_API_VERSION) returned null";
            return;
        }
        if (OrtStatus *st = rt.api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "fcitx5_ime_predict", &rt.env)) {
            rt.initError = rt.api->GetErrorMessage(st);
            rt.api->ReleaseStatus(st);
            rt.env = nullptr;
            return;
        }
        if (OrtStatus *st = rt.api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &rt.cpuMem)) {
            rt.initError = rt.api->GetErrorMessage(st);
            rt.api->ReleaseStatus(st);
            rt.cpuMem = nullptr;
            return;
        }
    });
    return rt;
}

void throwRuntime(JNIEnv *env, const std::string &msg) {
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls) {
        env->ThrowNew(cls, msg.c_str());
        env->DeleteLocalRef(cls);
    }
}

bool checkOrt(JNIEnv *env, const OrtApi *api, OrtStatus *st) {
    if (!st) return true;
    std::string msg = api->GetErrorMessage(st);
    api->ReleaseStatus(st);
    throwRuntime(env, msg);
    return false;
}

struct PredictSession {
    const OrtApi *api = nullptr;
    OrtSession *session = nullptr;
    std::string inputName;
    std::string outputName;
};

} // namespace

extern "C"
JNIEXPORT jlong JNICALL
Java_org_fcitx_fcitx5_android_data_ai_OfflinePredictNative_nativeCreate(
        JNIEnv *env, jobject /* thiz */, jstring modelPath, jint numThreads) {
    auto &rt = getOrt();
    if (!rt.initError.empty() || !rt.api || !rt.env || !rt.cpuMem) {
        throwRuntime(env, rt.initError.empty() ? "ONNX Runtime not initialized" : rt.initError);
        return 0;
    }
    if (!modelPath) {
        throwRuntime(env, "modelPath is null");
        return 0;
    }

    const char *pathChars = env->GetStringUTFChars(modelPath, nullptr);
    std::string pathStr = pathChars ? pathChars : "";
    if (pathChars) env->ReleaseStringUTFChars(modelPath, pathChars);

    OrtSessionOptions *opts = nullptr;
    if (!checkOrt(env, rt.api, rt.api->CreateSessionOptions(&opts))) return 0;

    int threads = std::max(1, static_cast<int>(numThreads));
    if (!checkOrt(env, rt.api, rt.api->SetIntraOpNumThreads(opts, threads))) {
        rt.api->ReleaseSessionOptions(opts);
        return 0;
    }
    if (!checkOrt(env, rt.api, rt.api->SetInterOpNumThreads(opts, 1))) {
        rt.api->ReleaseSessionOptions(opts);
        return 0;
    }
    if (!checkOrt(env, rt.api, rt.api->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL))) {
        rt.api->ReleaseSessionOptions(opts);
        return 0;
    }

    OrtSession *session = nullptr;
    OrtStatus *st = rt.api->CreateSession(rt.env, pathStr.c_str(), opts, &session);
    rt.api->ReleaseSessionOptions(opts);
    if (!checkOrt(env, rt.api, st)) return 0;

    OrtAllocator *alloc = nullptr;
    if (!checkOrt(env, rt.api, rt.api->GetAllocatorWithDefaultOptions(&alloc))) {
        rt.api->ReleaseSession(session);
        return 0;
    }

    char *inName = nullptr;
    char *outName = nullptr;
    if (!checkOrt(env, rt.api, rt.api->SessionGetInputName(session, 0, alloc, &inName))) {
        rt.api->ReleaseSession(session);
        return 0;
    }
    if (!checkOrt(env, rt.api, rt.api->SessionGetOutputName(session, 0, alloc, &outName))) {
        (void) rt.api->AllocatorFree(alloc, inName);
        rt.api->ReleaseSession(session);
        return 0;
    }

    auto *holder = new PredictSession{
            rt.api,
            session,
            inName ? std::string(inName) : std::string("input_ids"),
            outName ? std::string(outName) : std::string("logits")
    };
    (void) rt.api->AllocatorFree(alloc, inName);
    (void) rt.api->AllocatorFree(alloc, outName);
    return reinterpret_cast<jlong>(holder);
}

extern "C"
JNIEXPORT jlongArray JNICALL
Java_org_fcitx_fcitx5_android_data_ai_OfflinePredictNative_nativeRunTopK(
        JNIEnv *env, jobject /* thiz */, jlong handle, jlongArray inputIds,
        jint batchSize, jint seqLen, jint topK) {
    auto *holder = reinterpret_cast<PredictSession *>(handle);
    if (!holder || !holder->session || !holder->api) {
        throwRuntime(env, "Invalid OfflinePredict session handle");
        return nullptr;
    }
    if (batchSize <= 0 || seqLen <= 0 || topK <= 0 || !inputIds) {
        throwRuntime(env, "Invalid inference dimensions");
        return nullptr;
    }

    jsize arrLen = env->GetArrayLength(inputIds);
    int64_t expected = static_cast<int64_t>(batchSize) * static_cast<int64_t>(seqLen);
    if (arrLen < expected) {
        throwRuntime(env, "inputIds length smaller than batchSize * seqLen");
        return nullptr;
    }

    std::vector<int64_t> buf(static_cast<size_t>(expected));
    jlong *raw = env->GetLongArrayElements(inputIds, nullptr);
    if (!raw) {
        throwRuntime(env, "Failed to access inputIds array");
        return nullptr;
    }
    for (int64_t i = 0; i < expected; ++i) {
        buf[static_cast<size_t>(i)] = static_cast<int64_t>(raw[i]);
    }
    env->ReleaseLongArrayElements(inputIds, raw, JNI_ABORT);

    auto &rt = getOrt();
    const OrtApi *api = holder->api;
    int64_t shape[2] = {batchSize, seqLen};
    OrtValue *inTensor = nullptr;
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem,
            buf.data(),
            buf.size() * sizeof(int64_t),
            shape,
            2,
            ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64,
            &inTensor))) {
        return nullptr;
    }

    const char *inNames[1] = {holder->inputName.c_str()};
    const char *outNames[1] = {holder->outputName.c_str()};
    OrtValue *outTensor = nullptr;
    OrtStatus *runSt = api->Run(holder->session, nullptr, inNames, &inTensor, 1, outNames, 1, &outTensor);
    api->ReleaseValue(inTensor);
    if (!checkOrt(env, api, runSt)) {
        if (outTensor) api->ReleaseValue(outTensor);
        return nullptr;
    }

    OrtTensorTypeAndShapeInfo *info = nullptr;
    if (!checkOrt(env, api, api->GetTensorTypeAndShape(outTensor, &info))) {
        api->ReleaseValue(outTensor);
        return nullptr;
    }
    size_t dimsCount = 0;
    if (!checkOrt(env, api, api->GetDimensionsCount(info, &dimsCount)) || dimsCount < 2) {
        api->ReleaseTensorTypeAndShapeInfo(info);
        api->ReleaseValue(outTensor);
        if (dimsCount < 2) throwRuntime(env, "Unexpected output rank");
        return nullptr;
    }
    std::vector<int64_t> outDims(dimsCount);
    if (!checkOrt(env, api, api->GetDimensions(info, outDims.data(), dimsCount))) {
        api->ReleaseTensorTypeAndShapeInfo(info);
        api->ReleaseValue(outTensor);
        return nullptr;
    }
    api->ReleaseTensorTypeAndShapeInfo(info);

    int64_t outBatch = outDims[0];
    int64_t vocabSize = outDims[dimsCount - 1];
    if (outBatch < batchSize || vocabSize <= 0) {
        api->ReleaseValue(outTensor);
        throwRuntime(env, "Unexpected output tensor shape");
        return nullptr;
    }

    float *logitsData = nullptr;
    if (!checkOrt(env, api, api->GetTensorMutableData(outTensor, reinterpret_cast<void **>(&logitsData)))) {
        api->ReleaseValue(outTensor);
        return nullptr;
    }

    int k = std::min<int>(topK, static_cast<int>(vocabSize));
    std::vector<jlong> packed(static_cast<size_t>(batchSize) * static_cast<size_t>(k));
    std::vector<int32_t> indices(static_cast<size_t>(vocabSize));

    for (int b = 0; b < batchSize; ++b) {
        const float *row = logitsData + static_cast<size_t>(b) * static_cast<size_t>(vocabSize);
        std::iota(indices.begin(), indices.end(), 0);
        std::partial_sort(
                indices.begin(),
                indices.begin() + k,
                indices.end(),
                [row](int32_t a, int32_t c) { return row[a] > row[c]; }
        );
        for (int j = 0; j < k; ++j) {
            int32_t tid = indices[static_cast<size_t>(j)];
            float val = row[tid];
            uint32_t fbits = 0;
            std::memcpy(&fbits, &val, sizeof(float));
            uint64_t entry = (static_cast<uint64_t>(static_cast<uint32_t>(tid)) << 32) | static_cast<uint64_t>(fbits);
            packed[static_cast<size_t>(b) * static_cast<size_t>(k) + static_cast<size_t>(j)] = static_cast<jlong>(entry);
        }
    }

    api->ReleaseValue(outTensor);

    jlongArray result = env->NewLongArray(static_cast<jsize>(packed.size()));
    if (!result) return nullptr;
    env->SetLongArrayRegion(result, 0, static_cast<jsize>(packed.size()), packed.data());
    return result;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_ai_OfflinePredictNative_nativeRelease(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    auto *holder = reinterpret_cast<PredictSession *>(handle);
    if (!holder) return;
    if (holder->api && holder->session) {
        holder->api->ReleaseSession(holder->session);
    }
    delete holder;
}
