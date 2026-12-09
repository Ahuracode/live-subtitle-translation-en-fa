// JNI bridge to tinylid's C API (include/tinylid.h, https://github.com/dkaraush/tinylid,
// GPL-3.0-or-later). Written for Next Player's live captions; not derived from other apps' code.
#include "jni_util.h"
#include "tinylid.h"

#define JNI_FN(name) Java_dev_anilbeesetti_nextplayer_core_livecaptions_lid_TinyLidNative_##name

extern "C" {

JNIEXPORT jlong JNICALL JNI_FN(nativeLoad)(JNIEnv *env, jclass, jstring modelPath) {
    lc::JString path(env, modelPath);
    if (!path.get()) { lc::throwIllegalState(env, "null path"); return 0; }
    std::vector<uint8_t> bytes;
    std::string err;
    if (!lc::readFile(path.get(), bytes, err)) { lc::throwIllegalState(env, err); return 0; }
    TinylidModel *m = tinylid_load(bytes.data(), bytes.size());
    if (!m) { lc::throwIllegalState(env, "tinylid_load: invalid model file"); return 0; }
    return reinterpret_cast<jlong>(m);
}

JNIEXPORT void JNICALL JNI_FN(nativeFree)(JNIEnv *, jclass, jlong model) {
    tinylid_free(reinterpret_cast<TinylidModel *>(model));
}

JNIEXPORT jobjectArray JNICALL JNI_FN(nativeLanguages)(JNIEnv *env, jclass, jlong model) {
    auto *m = reinterpret_cast<TinylidModel *>(model);
    uint32_t n = m ? tinylid_num_languages(m) : 0;
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(n), strCls, nullptr);
    for (uint32_t i = 0; arr && i < n; i++) {
        const char *code = tinylid_language(m, i);
        jstring s = env->NewStringUTF(code ? code : "");
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Language probabilities (one per tinylid_language) for count samples of mono float audio.
// exact = false runs only on the real audio (faster for short clips). Null on failure.
JNIEXPORT jfloatArray JNICALL JNI_FN(nativePredict)(JNIEnv *env, jclass, jlong model, jfloatArray audio,
                                                     jint offset, jint count, jint sampleRate, jboolean exact) {
    auto *m = reinterpret_cast<TinylidModel *>(model);
    if (!m || !audio || count <= 0) return nullptr;
    std::vector<float> buf(static_cast<size_t>(count));
    env->GetFloatArrayRegion(audio, offset, count, buf.data());
    if (env->ExceptionCheck()) return nullptr;
    uint32_t n = tinylid_num_languages(m);
    std::vector<float> probs(n);
    if (tinylid_predict(m, buf.data(), buf.size(), static_cast<uint32_t>(sampleRate), exact ? 1 : 0,
                        probs.data()) != 0) {
        return nullptr;
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(n));
    if (out) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(n), probs.data());
    return out;
}

}  // extern "C"
