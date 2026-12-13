// JNI bridge to tinyasr's C API (include/tinyasr.h, https://github.com/dkaraush/tinyasr,
// GPL-3.0-or-later). Written for Next Player's live captions; not derived from other apps' code.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE  // CPU_SET / sched_setaffinity
#endif
#include "jni_util.h"
#include "tinyasr.h"

#include <memory>
#include <vector>

#if defined(__linux__) || defined(__ANDROID__)
#include <sched.h>
#endif

#define JNI_FN(name) Java_dev_anilbeesetti_nextplayer_core_livecaptions_asr_TinyAsrNative_##name

extern "C" {

JNIEXPORT jint JNICALL JNI_FN(nativeVersion)(JNIEnv *, jclass) {
    return static_cast<jint>(tinyasr_version());
}

// Loads the recognizer (.tzf, uncompressed) and Silero VAD (.onnx) from files.
// Returns the models handle; throws IllegalStateException with tinyasr's reason on failure.
JNIEXPORT jlong JNICALL JNI_FN(nativeLoad)(JNIEnv *env, jclass, jstring asrPath, jstring vadPath) {
    lc::JString asr(env, asrPath), vad(env, vadPath);
    if (!asr.get() || !vad.get()) { lc::throwIllegalState(env, "null path"); return 0; }
    std::vector<uint8_t> asrBytes, vadBytes;
    std::string err;
    if (!lc::readFile(asr.get(), asrBytes, err) || !lc::readFile(vad.get(), vadBytes, err)) {
        lc::throwIllegalState(env, err);
        return 0;
    }
    char reason[512] = {0};
    tinyasr_models *m = tinyasr_load(asrBytes.data(), asrBytes.size(), vadBytes.data(), vadBytes.size(),
                                     reason, sizeof reason);
    // tinyasr copies the model bytes; the vectors are freed here.
    if (!m) { lc::throwIllegalState(env, std::string("tinyasr_load: ") + reason); return 0; }
    return reinterpret_cast<jlong>(m);
}

JNIEXPORT void JNICALL JNI_FN(nativeFree)(JNIEnv *, jclass, jlong models) {
    tinyasr_free(reinterpret_cast<tinyasr_models *>(models));
}

JNIEXPORT void JNICALL JNI_FN(nativeSetThreads)(JNIEnv *, jclass, jlong models, jint threads) {
    tinyasr_set_threads(reinterpret_cast<tinyasr_models *>(models), static_cast<uint32_t>(threads < 0 ? 0 : threads));
}

JNIEXPORT jint JNICALL JNI_FN(nativeChunkMs)(JNIEnv *, jclass, jlong models) {
    return static_cast<jint>(tinyasr_chunk_ms(reinterpret_cast<tinyasr_models *>(models)));
}

JNIEXPORT jobjectArray JNICALL JNI_FN(nativeLanguages)(JNIEnv *env, jclass, jlong models) {
    auto *m = reinterpret_cast<tinyasr_models *>(models);
    uint32_t n = tinyasr_lang_count(m);
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(n), strCls, nullptr);
    for (uint32_t i = 0; arr && i < n; i++) {
        const char *code = tinyasr_lang(m, i);  // ASCII codes
        jstring s = env->NewStringUTF(code ? code : "");
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Which cores the recognition thread may run on, from their cpu_capacity: the fastest cluster (as
// tinyasr.h recommends for Android). When that cluster is a single core, as on most current 1+3+4
// phones (one prime core), the next cluster is added: alone on its one core the recognizer got one
// thread (about 1.5x slower, measured) and had to wait whenever the UI or the video renderer ran
// there, while the 3 nearly as fast cores beside it stayed idle. Little cores are never included.
// Returns how many cores were selected (0: capacities unknown, nothing selected).
static int selectRecognitionCores(const int *cap, int n, bool *selected) {
    int max = 0;
    for (int i = 0; i < n; i++) {
        selected[i] = false;
        if (cap[i] > max) max = cap[i];
    }
    if (max <= 0) return 0;
    int count = 0;
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max * 9) { selected[i] = true; count++; }
    }
    if (count == 1) {
        for (int i = 0; i < n; i++) {
            if (!selected[i] && cap[i] * 10 >= max * 6) { selected[i] = true; count++; }
        }
    }
    return count;
}

// Pins the calling thread to the cores selectRecognitionCores picks and returns how many there are
// (0: unknown, nothing pinned).
JNIEXPORT jint JNICALL JNI_FN(nativePinToBigCores)(JNIEnv *, jclass) {
#if defined(__linux__) || defined(__ANDROID__)
    int cap[CPU_SETSIZE];
    bool selected[CPU_SETSIZE];
    int n = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
    }
    int big = selectRecognitionCores(cap, n, selected);
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (selected[i]) CPU_SET(i, &set);
    }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
#else
    return 0;
#endif
}

// Pins the calling thread to the cores selectRecognitionCores does NOT pick (the little cores), so
// work started from it (the translator's ONNX Runtime threads inherit the affinity) leaves the big
// cores to the recognizer. Returns how many cores it was pinned to (0: unknown or no little cores;
// the affinity is then unchanged).
JNIEXPORT jint JNICALL JNI_FN(nativePinToLittleCores)(JNIEnv *, jclass) {
#if defined(__linux__) || defined(__ANDROID__)
    int cap[CPU_SETSIZE];
    bool selected[CPU_SETSIZE];
    int n = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
    }
    int big = selectRecognitionCores(cap, n, selected);
    if (big <= 0 || big >= n) return 0;
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (!selected[i]) CPU_SET(i, &set);
    }
    if (sched_setaffinity(0, sizeof set, &set) != 0) return 0;
    return n - big;
#else
    return 0;
#endif
}

// For tests: the selection for the given capacities, as a boolean per core.
JNIEXPORT jbooleanArray JNICALL JNI_FN(nativeSelectCores)(JNIEnv *env, jclass, jintArray capacities) {
    jsize n = capacities ? env->GetArrayLength(capacities) : 0;
    std::vector<int> cap(static_cast<size_t>(n) + 1);
    if (n > 0) env->GetIntArrayRegion(capacities, 0, n, reinterpret_cast<jint *>(cap.data()));
    std::unique_ptr<bool[]> selected(new bool[n + 1]);
    selectRecognitionCores(cap.data(), n, selected.get());
    jbooleanArray out = env->NewBooleanArray(n);
    if (!out) return nullptr;
    std::vector<jboolean> values(static_cast<size_t>(n) + 1);
    for (jsize i = 0; i < n; i++) values[static_cast<size_t>(i)] = selected[i] ? JNI_TRUE : JNI_FALSE;
    if (n > 0) env->SetBooleanArrayRegion(out, 0, n, values.data());
    return out;
}

// langs: comma-separated codes or null (all of the model's). beam 0: default (4), 1: greedy.
JNIEXPORT jlong JNICALL JNI_FN(nativeSessionNew)(JNIEnv *env, jclass, jlong models, jstring langs, jstring startLang,
                                                  jint beam, jboolean lowCpu) {
    lc::JString l(env, langs), s(env, startLang);
    tinyasr_session *session = tinyasr_session_new(reinterpret_cast<tinyasr_models *>(models), l.get(), s.get(),
                                                   nullptr, static_cast<uint32_t>(beam < 0 ? 0 : beam),
                                                   lowCpu ? 1 : 0);
    return reinterpret_cast<jlong>(session);
}

// Pushes count samples of pcm (16 kHz mono float) and returns the events JSON as UTF-8 bytes.
JNIEXPORT jbyteArray JNICALL JNI_FN(nativeSessionPush)(JNIEnv *env, jclass, jlong session, jfloatArray pcm,
                                                        jint offset, jint count) {
    auto *s = reinterpret_cast<tinyasr_session *>(session);
    if (!s || !pcm || count <= 0) return lc::utf8Bytes(env, "[]");
    // Copy instead of a critical section: a push can run a full re-decode (tens of ms or more).
    std::vector<float> buf(static_cast<size_t>(count));
    env->GetFloatArrayRegion(pcm, offset, count, buf.data());
    if (env->ExceptionCheck()) return nullptr;
    return lc::utf8Bytes(env, tinyasr_session_push(s, buf.data(), buf.size()));
}

JNIEXPORT jbyteArray JNICALL JNI_FN(nativeSessionFinish)(JNIEnv *env, jclass, jlong session) {
    return lc::utf8Bytes(env, tinyasr_session_finish(reinterpret_cast<tinyasr_session *>(session)));
}

JNIEXPORT jstring JNICALL JNI_FN(nativeSessionLang)(JNIEnv *env, jclass, jlong session) {
    const char *code = tinyasr_session_lang(reinterpret_cast<tinyasr_session *>(session));
    return code ? env->NewStringUTF(code) : nullptr;
}

JNIEXPORT void JNICALL JNI_FN(nativeSessionFree)(JNIEnv *, jclass, jlong session) {
    tinyasr_session_free(reinterpret_cast<tinyasr_session *>(session));
}

}  // extern "C"
