/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Minimal JNI wrapper around libonnxruntime.so for Context-Cached Neural
 * Chinese Pinyin Candidate Reranking (reranker_ctx + reranker_score).
 */
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "ort_shared.h"

namespace {

using fcitx_ort::checkOrt;
using fcitx_ort::getOrt;
using fcitx_ort::throwRuntime;

struct RerankSession {
    const OrtApi *api = nullptr;
    OrtSession *ctxSession = nullptr;
    OrtSession *scoreSession = nullptr;
    std::vector<int64_t> cachedCtxIds;
    std::vector<float> cachedCtxHidden;
    int64_t cachedCtxLen = 0;
    int64_t hiddenDim = 384;
};

OrtSession *createOrtSession(JNIEnv *env, const OrtApi *api, OrtEnv *ortEnv,
                             const std::string &path, int threads) {
    OrtSessionOptions *opts = nullptr;
    if (!checkOrt(env, api, api->CreateSessionOptions(&opts))) return nullptr;
    if (!checkOrt(env, api, api->SetIntraOpNumThreads(opts, threads)) ||
        !checkOrt(env, api, api->SetInterOpNumThreads(opts, 1)) ||
        !checkOrt(env, api, api->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL))) {
        api->ReleaseSessionOptions(opts);
        return nullptr;
    }
    OrtSession *session = nullptr;
    OrtStatus *st = api->CreateSession(ortEnv, path.c_str(), opts, &session);
    api->ReleaseSessionOptions(opts);
    if (!checkOrt(env, api, st)) return nullptr;
    return session;
}

bool ensureContextHidden(JNIEnv *env, RerankSession *holder, const std::vector<int64_t> &ctxIds) {
    int64_t ctxLen = static_cast<int64_t>(ctxIds.size());
    if (ctxLen <= 0) {
        throwRuntime(env, "ctxIds must be non-empty");
        return false;
    }
    if (!holder->cachedCtxHidden.empty() &&
        holder->cachedCtxLen == ctxLen &&
        holder->cachedCtxIds == ctxIds) {
        return true;
    }

    auto &rt = getOrt();
    const OrtApi *api = holder->api;

    int64_t inShape[2] = {1, ctxLen};
    OrtValue *inTensor = nullptr;
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem,
            const_cast<int64_t *>(ctxIds.data()),
            ctxIds.size() * sizeof(int64_t),
            inShape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &inTensor))) {
        return false;
    }

    const char *inNames[1] = {"ctx_ids"};
    const char *outNames[1] = {"ctx_hidden"};
    OrtValue *outTensor = nullptr;
    OrtStatus *runSt = api->Run(holder->ctxSession, nullptr, inNames, &inTensor, 1, outNames, 1, &outTensor);
    api->ReleaseValue(inTensor);
    if (!checkOrt(env, api, runSt)) {
        if (outTensor) api->ReleaseValue(outTensor);
        return false;
    }

    OrtTensorTypeAndShapeInfo *info = nullptr;
    if (!checkOrt(env, api, api->GetTensorTypeAndShape(outTensor, &info))) {
        api->ReleaseValue(outTensor);
        return false;
    }
    size_t dimsCount = 0;
    if (!checkOrt(env, api, api->GetDimensionsCount(info, &dimsCount)) || dimsCount != 3) {
        api->ReleaseTensorTypeAndShapeInfo(info);
        api->ReleaseValue(outTensor);
        throwRuntime(env, "Unexpected ctx_hidden rank");
        return false;
    }
    int64_t dims[3] = {0, 0, 0};
    if (!checkOrt(env, api, api->GetDimensions(info, dims, 3))) {
        api->ReleaseTensorTypeAndShapeInfo(info);
        api->ReleaseValue(outTensor);
        return false;
    }
    api->ReleaseTensorTypeAndShapeInfo(info);

    float *hidData = nullptr;
    if (!checkOrt(env, api, api->GetTensorMutableData(outTensor, reinterpret_cast<void **>(&hidData)))) {
        api->ReleaseValue(outTensor);
        return false;
    }

    int64_t outCtxLen = dims[1];
    int64_t dim = dims[2];
    size_t totalFloats = static_cast<size_t>(outCtxLen) * static_cast<size_t>(dim);
    holder->cachedCtxHidden.assign(hidData, hidData + totalFloats);
    holder->cachedCtxIds = ctxIds;
    holder->cachedCtxLen = outCtxLen;
    holder->hiddenDim = dim;

    api->ReleaseValue(outTensor);
    return true;
}

} // namespace

extern "C"
JNIEXPORT jlong JNICALL
Java_org_fcitx_fcitx5_android_data_ai_CandidateRerankerNative_nativeCreate(
        JNIEnv *env, jobject /* thiz */, jstring ctxModelPath, jstring scoreModelPath, jint numThreads) {
    auto &rt = getOrt();
    if (!rt.initError.empty() || !rt.api || !rt.env || !rt.cpuMem) {
        throwRuntime(env, rt.initError.empty() ? "ONNX Runtime not initialized" : rt.initError);
        return 0;
    }
    if (!ctxModelPath || !scoreModelPath) {
        throwRuntime(env, "Model path is null");
        return 0;
    }

    const char *ctxChars = env->GetStringUTFChars(ctxModelPath, nullptr);
    std::string ctxPath = ctxChars ? ctxChars : "";
    if (ctxChars) env->ReleaseStringUTFChars(ctxModelPath, ctxChars);

    const char *scChars = env->GetStringUTFChars(scoreModelPath, nullptr);
    std::string scPath = scChars ? scChars : "";
    if (scChars) env->ReleaseStringUTFChars(scoreModelPath, scChars);

    int threads = std::max(1, static_cast<int>(numThreads));
    OrtSession *ctxSession = createOrtSession(env, rt.api, rt.env, ctxPath, threads);
    if (!ctxSession) return 0;

    OrtSession *scoreSession = createOrtSession(env, rt.api, rt.env, scPath, threads);
    if (!scoreSession) {
        rt.api->ReleaseSession(ctxSession);
        return 0;
    }

    auto *holder = new RerankSession();
    holder->api = rt.api;
    holder->ctxSession = ctxSession;
    holder->scoreSession = scoreSession;
    return reinterpret_cast<jlong>(holder);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_ai_CandidateRerankerNative_nativePrewarmContext(
        JNIEnv *env, jobject /* thiz */, jlong handle, jlongArray ctxIds) {
    auto *holder = reinterpret_cast<RerankSession *>(handle);
    if (!holder || !holder->ctxSession || !holder->api || !ctxIds) return;

    jsize len = env->GetArrayLength(ctxIds);
    if (len <= 0) return;

    std::vector<int64_t> idsBuf(static_cast<size_t>(len));
    jlong *raw = env->GetLongArrayElements(ctxIds, nullptr);
    if (!raw) return;
    for (jsize i = 0; i < len; ++i) {
        idsBuf[static_cast<size_t>(i)] = static_cast<int64_t>(raw[i]);
    }
    env->ReleaseLongArrayElements(ctxIds, raw, JNI_ABORT);

    (void) ensureContextHidden(env, holder, idsBuf);
}

extern "C"
JNIEXPORT jfloatArray JNICALL
Java_org_fcitx_fcitx5_android_data_ai_CandidateRerankerNative_nativeScore(
        JNIEnv *env, jobject /* thiz */, jlong handle,
        jlongArray ctxIds, jlongArray candIds, jfloatArray candMask,
        jint numCands, jint maxCandLen) {
    auto *holder = reinterpret_cast<RerankSession *>(handle);
    if (!holder || !holder->ctxSession || !holder->scoreSession || !holder->api) {
        throwRuntime(env, "Invalid CandidateReranker session handle");
        return nullptr;
    }
    if (!ctxIds || !candIds || !candMask || numCands <= 0 || maxCandLen <= 0) {
        throwRuntime(env, "Invalid reranker inference arguments");
        return nullptr;
    }

    jsize ctxLen = env->GetArrayLength(ctxIds);
    if (ctxLen <= 0) {
        throwRuntime(env, "Empty ctxIds");
        return nullptr;
    }
    int64_t expectedCand = static_cast<int64_t>(numCands) * static_cast<int64_t>(maxCandLen);
    if (env->GetArrayLength(candIds) < expectedCand || env->GetArrayLength(candMask) < expectedCand) {
        throwRuntime(env, "candIds/candMask smaller than numCands * maxCandLen");
        return nullptr;
    }

    std::vector<int64_t> ctxBuf(static_cast<size_t>(ctxLen));
    jlong *rawCtx = env->GetLongArrayElements(ctxIds, nullptr);
    if (!rawCtx) {
        throwRuntime(env, "Failed to read ctxIds");
        return nullptr;
    }
    for (jsize i = 0; i < ctxLen; ++i) {
        ctxBuf[static_cast<size_t>(i)] = static_cast<int64_t>(rawCtx[i]);
    }
    env->ReleaseLongArrayElements(ctxIds, rawCtx, JNI_ABORT);

    if (!ensureContextHidden(env, holder, ctxBuf)) {
        return nullptr;
    }

    std::vector<int64_t> cidsBuf(static_cast<size_t>(expectedCand));
    jlong *rawCids = env->GetLongArrayElements(candIds, nullptr);
    if (!rawCids) {
        throwRuntime(env, "Failed to read candIds");
        return nullptr;
    }
    for (int64_t i = 0; i < expectedCand; ++i) {
        cidsBuf[static_cast<size_t>(i)] = static_cast<int64_t>(rawCids[i]);
    }
    env->ReleaseLongArrayElements(candIds, rawCids, JNI_ABORT);

    std::vector<float> cmaskBuf(static_cast<size_t>(expectedCand));
    jfloat *rawMask = env->GetFloatArrayElements(candMask, nullptr);
    if (!rawMask) {
        throwRuntime(env, "Failed to read candMask");
        return nullptr;
    }
    std::copy(rawMask, rawMask + expectedCand, cmaskBuf.begin());
    env->ReleaseFloatArrayElements(candMask, rawMask, JNI_ABORT);

    auto &rt = getOrt();
    const OrtApi *api = holder->api;

    int64_t hidShape[3] = {1, holder->cachedCtxLen, holder->hiddenDim};
    int64_t candShape[2] = {numCands, maxCandLen};

    OrtValue *inTensors[3] = {nullptr, nullptr, nullptr};
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem,
            holder->cachedCtxHidden.data(),
            holder->cachedCtxHidden.size() * sizeof(float),
            hidShape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inTensors[0]))) {
        return nullptr;
    }
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem,
            cidsBuf.data(),
            cidsBuf.size() * sizeof(int64_t),
            candShape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &inTensors[1]))) {
        api->ReleaseValue(inTensors[0]);
        return nullptr;
    }
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem,
            cmaskBuf.data(),
            cmaskBuf.size() * sizeof(float),
            candShape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inTensors[2]))) {
        api->ReleaseValue(inTensors[0]);
        api->ReleaseValue(inTensors[1]);
        return nullptr;
    }

    const char *inNames[3] = {"ctx_hidden", "cand_ids", "cand_mask"};
    const char *outNames[1] = {"scores"};
    OrtValue *outTensor = nullptr;
    OrtStatus *runSt = api->Run(holder->scoreSession, nullptr, inNames, inTensors, 3, outNames, 1, &outTensor);
    api->ReleaseValue(inTensors[0]);
    api->ReleaseValue(inTensors[1]);
    api->ReleaseValue(inTensors[2]);
    if (!checkOrt(env, api, runSt)) {
        if (outTensor) api->ReleaseValue(outTensor);
        return nullptr;
    }

    float *scoresData = nullptr;
    if (!checkOrt(env, api, api->GetTensorMutableData(outTensor, reinterpret_cast<void **>(&scoresData)))) {
        api->ReleaseValue(outTensor);
        return nullptr;
    }

    jfloatArray outArr = env->NewFloatArray(numCands);
    if (!outArr) {
        api->ReleaseValue(outTensor);
        return nullptr;
    }
    env->SetFloatArrayRegion(outArr, 0, numCands, scoresData);
    api->ReleaseValue(outTensor);
    return outArr;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_ai_CandidateRerankerNative_nativeRelease(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    auto *holder = reinterpret_cast<RerankSession *>(handle);
    if (!holder) return;
    if (holder->api) {
        if (holder->ctxSession) holder->api->ReleaseSession(holder->ctxSession);
        if (holder->scoreSession) holder->api->ReleaseSession(holder->scoreSession);
    }
    delete holder;
}
