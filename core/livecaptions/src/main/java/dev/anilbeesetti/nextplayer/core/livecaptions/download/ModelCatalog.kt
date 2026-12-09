package dev.anilbeesetti.nextplayer.core.livecaptions.download

/**
 * Models used by live captions, pinned to exact upstream revisions and verified by SHA-256.
 * Nothing is bundled in the APK: they are downloaded on first use, after the user saw the sizes.
 *
 * Licenses: tinyasr en-fa model and silero_vad.onnx as distributed in the tinyasr repository
 * (tinyasr: GPL-3.0-or-later; Silero VAD: MIT), tinylid model (GPL-3.0-or-later),
 * Marian en-fa ONNX int8 (MIT, as declared by the model repository).
 */
object ModelCatalog {
    private const val TINYASR_COMMIT = "529f4b15dcef77c7f05787aa0f056b9a29fc5dc5"
    private const val TINYASR =
        "https://raw.githubusercontent.com/dkaraush/tinyasr/$TINYASR_COMMIT/models"
    private const val MARIAN_REVISION = "1939c8a2caa04fe269768e3831d739114792cbe5"
    private const val MARIAN =
        "https://huggingface.co/omid1989ahmadi/marian-en-fa/resolve/$MARIAN_REVISION/onnx-int8"

    /** Bump when any model changes; old versions are deleted. */
    const val VERSION = 1

    val ASR = ModelFile(
        group = ModelGroup.SPEECH,
        url = "$TINYASR/en-fa.tzf.gz",
        fileName = "en-fa.tzf",
        downloadBytes = 30_111_631,
        downloadSha256 = "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411",
        gzip = true,
        installedBytes = 34_619_127,
        installedSha256 = "35464d05b0f542c898a1194fb7d5abcb99f2743760abcf4dc48934e08a0583c8",
    )
    val VAD = ModelFile(
        group = ModelGroup.SPEECH,
        url = "$TINYASR/silero_vad.onnx.gz",
        fileName = "silero_vad.onnx",
        downloadBytes = 1_936_861,
        downloadSha256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13",
        gzip = true,
        installedBytes = 2_204_103,
        installedSha256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
    )
    val LID = ModelFile(
        group = ModelGroup.LANGUAGE_ID,
        url = "$TINYASR/tinylid.bin.gz",
        fileName = "tinylid.bin",
        downloadBytes = 3_873_157,
        downloadSha256 = "bdbe2aa4284e50a3e925e9d691288dfc1a5e30ae17a4239683029a191ba773c5",
        gzip = true,
        installedBytes = 4_438_743,
        installedSha256 = "866dcbc28e0c02df2ef06bed564d0b94ccb7c680baa835fcc3f06ab01e7c123b",
    )

    private fun marian(name: String, bytes: Long, sha256: String) = ModelFile(
        group = ModelGroup.TRANSLATION,
        url = "$MARIAN/$name",
        fileName = "marian-en-fa/$name",
        downloadBytes = bytes,
        downloadSha256 = sha256,
        gzip = false,
        installedBytes = bytes,
        installedSha256 = sha256,
    )

    val MARIAN_FILES = listOf(
        marian(
            "encoder_model_quantized.onnx",
            35_626_929,
            "62bc743a3db5b6d0e08e8ae3ad656ad6fa27b3937edec93fd0f723d1dd2681be",
        ),
        marian(
            "decoder_model_quantized.onnx",
            42_330_508,
            "ad147b8729fcd3bcc144d4c2bea7f73bb71ac406eedc593a978aa40fa9e05fd8",
        ),
        marian(
            "decoder_with_past_model_quantized.onnx",
            39_118_564,
            "c6737d83d924b6e808d0129976666e891a4ae6ccbd8473c59a592de404054363",
        ),
        marian(
            "tokenizer_source.json",
            4_293_790,
            "962190a69b7436df45b2a3eed0d78eec868a6e0e3e827ff3f4c93fc428730357",
        ),
    )

    val ALL: List<ModelFile> = listOf(
        ASR,
        VAD,
        LID,
    ) + MARIAN_FILES
}

enum class ModelGroup { SPEECH, LANGUAGE_ID, TRANSLATION }

data class ModelFile(
    val group: ModelGroup,
    val url: String,
    /** Path relative to the models directory. */
    val fileName: String,
    val downloadBytes: Long,
    val downloadSha256: String,
    /** Downloaded as .gz and stored decompressed (tinyasr / tinylid read uncompressed files). */
    val gzip: Boolean,
    val installedBytes: Long,
    val installedSha256: String,
) {
    /**
     * Path of the file as published, relative to a mirror's base URL: the same layout as the
     * models directory, with `.gz` for compressed models (`en-fa.tzf.gz`,
     * `marian-en-fa/encoder_model_quantized.onnx`).
     */
    val mirrorPath: String get() = if (gzip) "$fileName.gz" else fileName
}
