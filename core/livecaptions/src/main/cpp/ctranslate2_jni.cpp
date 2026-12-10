// Optional JNI bridge to CTranslate2 (https://github.com/OpenNMT/CTranslate2, MIT) and
// SentencePiece (https://github.com/google/sentencepiece, Apache-2.0) for English -> Persian
// sentence translation. Built only with -Plivecaptions.ct2=true (see CMakeLists.txt and
// docs/LIVE_CAPTIONS_LATENCY.md). Written for Next Player's live captions.
//
// The model directory is a CTranslate2 model (model.bin, *vocabulary*, config.json), for example
// a Marian/OPUS-MT model converted with ct2-transformers-converter, plus the SentencePiece models
// source.spm and target.spm of the original model. Source tokens get the "</s>" end marker that
// Marian models expect.
#include "jni_util.h"

#include <ctranslate2/translator.h>
#include <sentencepiece_processor.h>

#include <exception>
#include <memory>
#include <string>
#include <vector>

#define JNI_FN(name) Java_dev_anilbeesetti_nextplayer_core_livecaptions_translate_CTranslate2Native_##name

namespace {

struct Ct2Translator {
    std::unique_ptr<ctranslate2::Translator> translator;
    sentencepiece::SentencePieceProcessor source;
    sentencepiece::SentencePieceProcessor target;
};

}  // namespace

extern "C" {

// Loads the model on the CPU with [threads] intra-op threads and the given compute type
// ("int8", "int8_float32", "float32", ...). Returns a handle; throws IllegalStateException on
// failure.
JNIEXPORT jlong JNICALL JNI_FN(nativeLoad)(JNIEnv *env, jclass, jstring modelDir, jint threads,
                                           jstring computeType) {
    lc::JString dir(env, modelDir), compute(env, computeType);
    if (!dir.get() || !compute.get()) { lc::throwIllegalState(env, "null argument"); return 0; }
    try {
        auto t = std::make_unique<Ct2Translator>();
        const std::string base(dir.get());
        auto status = t->source.Load(base + "/source.spm");
        if (!status.ok()) { lc::throwIllegalState(env, "source.spm: " + status.ToString()); return 0; }
        status = t->target.Load(base + "/target.spm");
        if (!status.ok()) { lc::throwIllegalState(env, "target.spm: " + status.ToString()); return 0; }

        ctranslate2::ReplicaPoolConfig config;
        config.num_threads_per_replica = threads > 0 ? static_cast<size_t>(threads) : 1;
        config.max_queued_batches = 0;
        t->translator = std::make_unique<ctranslate2::Translator>(
            base, ctranslate2::Device::CPU, ctranslate2::str_to_compute_type(compute.get()),
            std::vector<int>{0}, false, config);
        return reinterpret_cast<jlong>(t.release());
    } catch (const std::exception &e) {
        lc::throwIllegalState(env, std::string("CTranslate2 load: ") + e.what());
        return 0;
    }
}

// Translates one sentence (UTF-8 bytes); returns the translation as UTF-8 bytes.
JNIEXPORT jbyteArray JNICALL JNI_FN(nativeTranslate)(JNIEnv *env, jclass, jlong handle, jbyteArray utf8,
                                                     jint beam, jint maxDecodingLength) {
    auto *t = reinterpret_cast<Ct2Translator *>(handle);
    if (!t || !utf8) { lc::throwIllegalState(env, "null argument"); return nullptr; }
    const jsize n = env->GetArrayLength(utf8);
    std::string text(static_cast<size_t>(n), '\0');
    if (n > 0) env->GetByteArrayRegion(utf8, 0, n, reinterpret_cast<jbyte *>(&text[0]));
    try {
        std::vector<std::string> tokens;
        const auto status = t->source.Encode(text, &tokens);
        if (!status.ok()) { lc::throwIllegalState(env, "encode: " + status.ToString()); return nullptr; }
        tokens.emplace_back("</s>");

        ctranslate2::TranslationOptions options;
        options.beam_size = beam > 0 ? static_cast<size_t>(beam) : 1;
        options.max_decoding_length = maxDecodingLength > 0 ? static_cast<size_t>(maxDecodingLength) : 256;
        options.num_hypotheses = 1;
        const std::vector<std::vector<std::string>> batch{tokens};
        const auto results = t->translator->translate_batch(batch, options);
        if (results.empty() || results[0].hypotheses.empty()) return lc::utf8Bytes(env, "");

        std::vector<std::string> pieces;
        for (const auto &piece : results[0].output()) {
            if (piece != "</s>" && piece != "<pad>") pieces.push_back(piece);
        }
        std::string out;
        const auto decoded = t->target.Decode(pieces, &out);
        if (!decoded.ok()) { lc::throwIllegalState(env, "decode: " + decoded.ToString()); return nullptr; }
        return lc::utf8Bytes(env, out.c_str());
    } catch (const std::exception &e) {
        lc::throwIllegalState(env, std::string("CTranslate2 translate: ") + e.what());
        return nullptr;
    }
}

JNIEXPORT void JNICALL JNI_FN(nativeFree)(JNIEnv *, jclass, jlong handle) {
    delete reinterpret_cast<Ct2Translator *>(handle);
}

}  // extern "C"
