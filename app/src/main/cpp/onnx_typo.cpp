/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Minimal JNI wrapper around libonnxruntime.so for Touch-Aware Pinyin Typo Correction.
 */
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

#include "ort_shared.h"

namespace {

using fcitx_ort::checkOrt;
using fcitx_ort::getOrt;
using fcitx_ort::throwRuntime;

struct TypoSession {
    const OrtApi *api = nullptr;
    OrtSession *session = nullptr;
};

void computeSoftmax(const float *logits, int count, std::vector<float> &probs) {
    probs.resize(static_cast<size_t>(count));
    float maxVal = logits[0];
    for (int i = 1; i < count; ++i) {
        if (logits[i] > maxVal) maxVal = logits[i];
    }
    double sum = 0.0;
    for (int i = 0; i < count; ++i) {
        double e = std::exp(static_cast<double>(logits[i] - maxVal));
        probs[static_cast<size_t>(i)] = static_cast<float>(e);
        sum += e;
    }
    float inv = sum > 0.0 ? static_cast<float>(1.0 / sum) : 0.0f;
    for (int i = 0; i < count; ++i) {
        probs[static_cast<size_t>(i)] *= inv;
    }
}

} // namespace

extern "C"
JNIEXPORT jlong JNICALL
Java_org_fcitx_fcitx5_android_data_ai_PinyinTypoNative_nativeCreate(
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
    if (!checkOrt(env, rt.api, rt.api->SetIntraOpNumThreads(opts, threads)) ||
        !checkOrt(env, rt.api, rt.api->SetInterOpNumThreads(opts, 1)) ||
        !checkOrt(env, rt.api, rt.api->SetSessionGraphOptimizationLevel(opts, ORT_ENABLE_ALL))) {
        rt.api->ReleaseSessionOptions(opts);
        return 0;
    }

    OrtSession *session = nullptr;
    OrtStatus *st = rt.api->CreateSession(rt.env, pathStr.c_str(), opts, &session);
    rt.api->ReleaseSessionOptions(opts);
    if (!checkOrt(env, rt.api, st)) return 0;

    auto *holder = new TypoSession{rt.api, session};
    return reinterpret_cast<jlong>(holder);
}

extern "C"
JNIEXPORT jfloatArray JNICALL
Java_org_fcitx_fcitx5_android_data_ai_PinyinTypoNative_nativeRun(
        JNIEnv *env, jobject /* thiz */, jlong handle,
        jlongArray charIds, jfloatArray touchXy, jint seqLen) {
    auto *holder = reinterpret_cast<TypoSession *>(handle);
    if (!holder || !holder->session || !holder->api) {
        throwRuntime(env, "Invalid PinyinTypo session handle");
        return nullptr;
    }
    if (seqLen <= 0 || !charIds || !touchXy) {
        throwRuntime(env, "Invalid typo inference dimensions");
        return nullptr;
    }
    if (env->GetArrayLength(charIds) < seqLen || env->GetArrayLength(touchXy) < seqLen * 2) {
        throwRuntime(env, "Input array smaller than seqLen");
        return nullptr;
    }

    std::vector<int64_t> idsBuf(static_cast<size_t>(seqLen));
    jlong *rawIds = env->GetLongArrayElements(charIds, nullptr);
    if (!rawIds) {
        throwRuntime(env, "Failed to read charIds");
        return nullptr;
    }
    for (int i = 0; i < seqLen; ++i) {
        idsBuf[static_cast<size_t>(i)] = static_cast<int64_t>(rawIds[i]);
    }
    env->ReleaseLongArrayElements(charIds, rawIds, JNI_ABORT);

    std::vector<float> xyBuf(static_cast<size_t>(seqLen) * 2);
    jfloat *rawXy = env->GetFloatArrayElements(touchXy, nullptr);
    if (!rawXy) {
        throwRuntime(env, "Failed to read touchXy");
        return nullptr;
    }
    std::copy(rawXy, rawXy + seqLen * 2, xyBuf.begin());
    env->ReleaseFloatArrayElements(touchXy, rawXy, JNI_ABORT);

    auto &rt = getOrt();
    const OrtApi *api = holder->api;

    int64_t idsShape[2] = {1, seqLen};
    int64_t xyShape[3] = {1, seqLen, 2};
    OrtValue *inTensors[2] = {nullptr, nullptr};
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem, idsBuf.data(), idsBuf.size() * sizeof(int64_t),
            idsShape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &inTensors[0]))) {
        return nullptr;
    }
    if (!checkOrt(env, api, api->CreateTensorWithDataAsOrtValue(
            rt.cpuMem, xyBuf.data(), xyBuf.size() * sizeof(float),
            xyShape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inTensors[1]))) {
        api->ReleaseValue(inTensors[0]);
        return nullptr;
    }

    const char *inNames[2] = {"char_ids", "touch_xy"};
    const char *outNames[2] = {"sub_logits", "ins_logits"};
    OrtValue *outTensors[2] = {nullptr, nullptr};
    OrtStatus *runSt = api->Run(holder->session, nullptr, inNames, inTensors, 2, outNames, 2, outTensors);
    api->ReleaseValue(inTensors[0]);
    api->ReleaseValue(inTensors[1]);
    if (!checkOrt(env, api, runSt)) {
        if (outTensors[0]) api->ReleaseValue(outTensors[0]);
        if (outTensors[1]) api->ReleaseValue(outTensors[1]);
        return nullptr;
    }

    auto readShape2 = [&](OrtValue *val, int64_t &outClasses) -> bool {
        OrtTensorTypeAndShapeInfo *info = nullptr;
        if (!checkOrt(env, api, api->GetTensorTypeAndShape(val, &info))) return false;
        size_t rank = 0;
        if (!checkOrt(env, api, api->GetDimensionsCount(info, &rank)) || rank != 3) {
            api->ReleaseTensorTypeAndShapeInfo(info);
            if (rank != 3) throwRuntime(env, "Unexpected typo output rank");
            return false;
        }
        int64_t dims[3] = {0, 0, 0};
        if (!checkOrt(env, api, api->GetDimensions(info, dims, 3))) {
            api->ReleaseTensorTypeAndShapeInfo(info);
            return false;
        }
        api->ReleaseTensorTypeAndShapeInfo(info);
        if (dims[0] != 1 || dims[1] != seqLen || dims[2] <= 1) {
            throwRuntime(env, "Unexpected typo output tensor shape");
            return false;
        }
        outClasses = dims[2];
        return true;
    };

    int64_t subClasses = 0;
    int64_t insClasses = 0;
    if (!readShape2(outTensors[0], subClasses) || !readShape2(outTensors[1], insClasses)) {
        api->ReleaseValue(outTensors[0]);
        api->ReleaseValue(outTensors[1]);
        return nullptr;
    }

    float *subLogits = nullptr;
    float *insLogits = nullptr;
    if (!checkOrt(env, api, api->GetTensorMutableData(outTensors[0], reinterpret_cast<void **>(&subLogits))) ||
        !checkOrt(env, api, api->GetTensorMutableData(outTensors[1], reinterpret_cast<void **>(&insLogits)))) {
        api->ReleaseValue(outTensors[0]);
        api->ReleaseValue(outTensors[1]);
        return nullptr;
    }

    // Per position: [bestSubId, bestSubProb, origCharProb, secondSubId, secondSubProb, bestInsId, bestInsProb, insNoneProb]
    std::vector<float> out(static_cast<size_t>(seqLen) * 8);
    std::vector<float> probs;
    const int sCnt = static_cast<int>(subClasses);
    const int iCnt = static_cast<int>(insClasses);

    for (int i = 0; i < seqLen; ++i) {
        const float *sRow = subLogits + static_cast<size_t>(i) * static_cast<size_t>(sCnt);
        computeSoftmax(sRow, sCnt, probs);

        int bestSub = 0;
        int secSub = 1;
        if (probs[1] > probs[0]) {
            bestSub = 1;
            secSub = 0;
        }
        for (int c = 2; c < sCnt; ++c) {
            if (probs[c] > probs[bestSub]) {
                secSub = bestSub;
                bestSub = c;
            } else if (probs[c] > probs[secSub]) {
                secSub = c;
            }
        }
        float bestSubProb = probs[static_cast<size_t>(bestSub)];
        float secSubProb = probs[static_cast<size_t>(secSub)];
        int64_t origId = idsBuf[static_cast<size_t>(i)];
        float origProb = (origId >= 0 && origId < sCnt) ? probs[static_cast<size_t>(origId)] : 0.0f;

        const float *iRow = insLogits + static_cast<size_t>(i) * static_cast<size_t>(iCnt);
        computeSoftmax(iRow, iCnt, probs);
        int bestIns = 0;
        for (int c = 1; c < iCnt; ++c) {
            if (probs[c] > probs[bestIns]) bestIns = c;
        }
        float insNoneProb = probs[0];

        size_t off = static_cast<size_t>(i) * 8;
        out[off + 0] = static_cast<float>(bestSub);
        out[off + 1] = bestSubProb;
        out[off + 2] = origProb;
        out[off + 3] = static_cast<float>(secSub);
        out[off + 4] = secSubProb;
        out[off + 5] = static_cast<float>(bestIns);
        out[off + 6] = probs[static_cast<size_t>(bestIns)];
        out[off + 7] = insNoneProb;
    }

    api->ReleaseValue(outTensors[0]);
    api->ReleaseValue(outTensors[1]);

    jfloatArray res = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (!res) return nullptr;
    env->SetFloatArrayRegion(res, 0, static_cast<jsize>(out.size()), out.data());
    return res;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_ai_PinyinTypoNative_nativeRelease(
        JNIEnv * /* env */, jobject /* thiz */, jlong handle) {
    auto *holder = reinterpret_cast<TypoSession *>(handle);
    if (!holder) return;
    if (holder->api && holder->session) {
        holder->api->ReleaseSession(holder->session);
    }
    delete holder;
}
