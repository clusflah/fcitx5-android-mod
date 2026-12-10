/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * Shared dlopen-based ONNX Runtime C API loader (reuses libonnxruntime.so from sherpa-onnx).
 */
#pragma once

#include <jni.h>
#include <dlfcn.h>

#include <mutex>
#include <string>

#include "third_party/onnxruntime_c_api.h"

namespace fcitx_ort {

using OrtGetApiBaseFn = const OrtApiBase *(ORT_API_CALL *)(void);

struct OrtRuntime {
    void *dl = nullptr;
    const OrtApi *api = nullptr;
    OrtEnv *env = nullptr;
    OrtMemoryInfo *cpuMem = nullptr;
    std::string initError;
};

inline OrtRuntime &getOrt() {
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
        if (OrtStatus *st = rt.api->CreateEnv(ORT_LOGGING_LEVEL_WARNING, "fcitx5_ort", &rt.env)) {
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

inline void throwRuntime(JNIEnv *env, const std::string &msg) {
    jclass cls = env->FindClass("java/lang/RuntimeException");
    if (cls) {
        env->ThrowNew(cls, msg.c_str());
        env->DeleteLocalRef(cls);
    }
}

inline bool checkOrt(JNIEnv *env, const OrtApi *api, OrtStatus *st) {
    if (!st) return true;
    std::string msg = api->GetErrorMessage(st);
    api->ReleaseStatus(st);
    throwRuntime(env, msg);
    return false;
}

} // namespace fcitx_ort
