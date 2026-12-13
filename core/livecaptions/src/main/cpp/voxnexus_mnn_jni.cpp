// JNI bridge to VoxNexus-sherpa-mnn's C API (sherpa-mnn/c-api/c-api.h; VoxNexus-sherpa-mnn is
// Apache-2.0, https://github.com/VoxNexusAI/VoxNexus-sherpa-mnn), for the streaming
// VoxNexus-ASR-en-24M-v1 model (Zipformer2 transducer, MNN W8). Written for Next Player's live
// captions. The model weights are NOT part of the app: they are downloaded at run time under the
// VoxNexus ASR Community License 1.0 (see docs/LIVE_CAPTIONS_ASR.md).
//
// Thin on purpose: Kotlin (MnnTransducer / SherpaAsrEngine) owns the streaming logic, as it does
// for sherpa-onnx, so both runtimes behave the same in the caption pipeline.
#include "jni_util.h"
#include "sherpa-mnn/c-api/c-api.h"

#include <cstring>
#include <string>
#include <vector>

#define JNI_FN(name) Java_dev_anilbeesetti_nextplayer_core_livecaptions_asr_VoxMnnNative_##name

namespace {
struct Stream {
    const SherpaMnnOnlineStream *s;
};
}  // namespace

extern "C" {

// Returns the recognizer handle, or 0 (the reason goes to logcat / stderr from sherpa-mnn).
JNIEXPORT jlong JNICALL JNI_FN(nativeCreate)(JNIEnv *env, jclass, jstring encoder, jstring decoder,
                                             jstring joiner, jstring tokens, jint threads,
                                             jstring decodingMethod, jint maxActivePaths,
                                             jfloat rule2Silence, jfloat rule3MaxUtterance,
                                             jfloat blankPenalty) {
    lc::JString enc(env, encoder), dec(env, decoder), joi(env, joiner), tok(env, tokens),
        method(env, decodingMethod);
    if (!enc.get() || !dec.get() || !joi.get() || !tok.get()) {
        lc::throwIllegalState(env, "null model path");
        return 0;
    }
    SherpaMnnOnlineRecognizerConfig cfg;
    std::memset(&cfg, 0, sizeof cfg);
    cfg.feat_config.sample_rate = 16000;
    cfg.feat_config.feature_dim = 80;
    cfg.model_config.transducer.encoder = enc.get();
    cfg.model_config.transducer.decoder = dec.get();
    cfg.model_config.transducer.joiner = joi.get();
    cfg.model_config.tokens = tok.get();
    cfg.model_config.num_threads = threads > 0 ? threads : 2;
    cfg.model_config.provider = "cpu";
    cfg.model_config.model_type = "zipformer2";
    cfg.decoding_method = method.get() ? method.get() : "greedy_search";
    cfg.max_active_paths = maxActivePaths > 0 ? maxActivePaths : 4;
    cfg.enable_endpoint = 1;
    cfg.rule1_min_trailing_silence = 2.4f;
    cfg.rule2_min_trailing_silence = rule2Silence;
    cfg.rule3_min_utterance_length = rule3MaxUtterance;
    cfg.blank_penalty = blankPenalty;
    const SherpaMnnOnlineRecognizer *r = SherpaMnnCreateOnlineRecognizer(&cfg);
    if (!r) {
        lc::throwIllegalState(env, "SherpaMnnCreateOnlineRecognizer failed (bad model files?)");
        return 0;
    }
    return reinterpret_cast<jlong>(r);
}

JNIEXPORT void JNICALL JNI_FN(nativeDestroy)(JNIEnv *, jclass, jlong rec) {
    if (rec) SherpaMnnDestroyOnlineRecognizer(reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec));
}

JNIEXPORT jlong JNICALL JNI_FN(nativeCreateStream)(JNIEnv *, jclass, jlong rec) {
    auto *r = reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec);
    if (!r) return 0;
    const SherpaMnnOnlineStream *s = SherpaMnnCreateOnlineStream(r);
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL JNI_FN(nativeDestroyStream)(JNIEnv *, jclass, jlong stream) {
    if (stream) SherpaMnnDestroyOnlineStream(reinterpret_cast<const SherpaMnnOnlineStream *>(stream));
}

JNIEXPORT void JNICALL JNI_FN(nativeAccept)(JNIEnv *env, jclass, jlong stream, jfloatArray samples) {
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (!s || !samples) return;
    jsize n = env->GetArrayLength(samples);
    if (n <= 0) return;
    std::vector<float> buf(static_cast<size_t>(n));
    env->GetFloatArrayRegion(samples, 0, n, buf.data());
    SherpaMnnOnlineStreamAcceptWaveform(s, 16000, buf.data(), n);
}

JNIEXPORT void JNICALL JNI_FN(nativeDecodeReady)(JNIEnv *, jclass, jlong rec, jlong stream) {
    auto *r = reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec);
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (!r || !s) return;
    while (SherpaMnnIsOnlineStreamReady(r, s)) SherpaMnnDecodeOnlineStream(r, s);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeIsEndpoint)(JNIEnv *, jclass, jlong rec, jlong stream) {
    auto *r = reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec);
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (!r || !s) return JNI_FALSE;
    return SherpaMnnOnlineStreamIsEndpoint(r, s) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativeReset)(JNIEnv *, jclass, jlong rec, jlong stream) {
    auto *r = reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec);
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (r && s) SherpaMnnOnlineStreamReset(r, s);
}

JNIEXPORT void JNICALL JNI_FN(nativeInputFinished)(JNIEnv *, jclass, jlong stream) {
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (s) SherpaMnnOnlineStreamInputFinished(s);
}

// Tokens of the current utterance, '\n'-separated UTF-8 ("" when none); times via nativeTimes.
// One call returns both as a token block followed by "\t" and space-separated times, so a result
// is read once per decode.
JNIEXPORT jbyteArray JNICALL JNI_FN(nativeResult)(JNIEnv *env, jclass, jlong rec, jlong stream) {
    auto *r = reinterpret_cast<const SherpaMnnOnlineRecognizer *>(rec);
    auto *s = reinterpret_cast<const SherpaMnnOnlineStream *>(stream);
    if (!r || !s) return lc::utf8Bytes(env, "");
    const SherpaMnnOnlineRecognizerResult *res = SherpaMnnGetOnlineStreamResult(r, s);
    if (!res) return lc::utf8Bytes(env, "");
    std::string out;
    for (int32_t i = 0; i < res->count; i++) {
        if (i) out += '\n';
        if (res->tokens_arr && res->tokens_arr[i]) out += res->tokens_arr[i];
    }
    out += '\t';
    for (int32_t i = 0; res->timestamps && i < res->count; i++) {
        if (i) out += ' ';
        out += std::to_string(res->timestamps[i]);
    }
    SherpaMnnDestroyOnlineRecognizerResult(res);
    return lc::utf8Bytes(env, out.c_str());
}

}  // extern "C"
