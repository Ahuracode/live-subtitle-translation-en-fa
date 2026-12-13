package dev.anilbeesetti.nextplayer.core.livecaptions.download

/**
 * Models used by live captions, pinned to exact upstream revisions and verified by SHA-256.
 * Nothing is bundled in the APK: they are downloaded on first use, after the user saw the sizes.
 *
 * Licenses: tinyasr en-fa model and silero_vad.onnx as distributed in the tinyasr repository
 * (tinyasr: GPL-3.0-or-later; Silero VAD: MIT), Marian en-fa ONNX int8 (MIT, as declared by the
 * model repository), sherpa-onnx streaming Zipformer en-20M int8 and the online punctuation model
 * (Apache-2.0, k2-fsa; the punctuation files are byte-identical to the k2-fsa release
 * sherpa-onnx-online-punct-en-2024-08-06.tar.bz2, served from a Hugging Face copy because k2-fsa
 * publishes them only as a tarball). No language identification model: the speech is always
 * English.
 */
object ModelCatalog {
    private const val TINYASR_COMMIT = "529f4b15dcef77c7f05787aa0f056b9a29fc5dc5"
    private const val TINYASR =
        "https://raw.githubusercontent.com/dkaraush/tinyasr/$TINYASR_COMMIT/models"
    private const val MARIAN_REVISION = "1939c8a2caa04fe269768e3831d739114792cbe5"
    private const val MARIAN =
        "https://huggingface.co/omid1989ahmadi/marian-en-fa/resolve/$MARIAN_REVISION/onnx-int8"

    private const val ZIPFORMER_REVISION = "d42f2d9f7ca24806fb667456a18a9f1b60f70d16"
    private const val ZIPFORMER =
        "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/" +
            "resolve/$ZIPFORMER_REVISION"
    private const val PUNCT_REVISION = "29a49a07620ef067e6fa40580da620c11db07b83"
    private const val PUNCT =
        "https://huggingface.co/brady-pplx/sherpa-onnx-online-punct-en-2024-08-06/resolve/$PUNCT_REVISION"

    /**
     * VoxNexus-ASR-en-24M-v1, streaming, 8-bit MNN weights (the mnn/ folder of the model repo):
     * the default recognizer, part of [ALL]. The Hugging Face repository is gated (VoxNexus ASR
     * Community License; free for personal / non-commercial use, commercial use needs a free
     * registration) and the license is not GPL, so the weights are never in the APK or in git.
     * The license allows redistribution together with its LICENSE and NOTICE, so the project's
     * CI copies the files (with LICENSE and NOTICE) to the GitHub release [VOXNEXUS_RELEASE_TAG]
     * (.github/workflows/voxnexus-models.yaml) and the app downloads them from there by default.
     * With a Hugging Face token of an account that was granted access (Settings), they come from
     * Hugging Face itself ([ModelFile.authUrl]). Every source is checked against the same
     * pinned SHA-256.
     */
    private const val VOXNEXUS_REVISION = "4e25a9508c73841d9cf364dc3e807095a3cc2410"
    const val VOXNEXUS_REPO = "https://huggingface.co/voxnexusai/VoxNexus-ASR-en-24M-v1"
    private const val VOXNEXUS_HF = "$VOXNEXUS_REPO/resolve/$VOXNEXUS_REVISION"
    const val VOXNEXUS_RELEASE_TAG = "models-voxnexus-en-24m-v1"
    const val VOXNEXUS_RELEASE =
        "https://github.com/Ahuracode/live-subtitle-translation-en-fa/releases/download/$VOXNEXUS_RELEASE_TAG"
    const val VOXNEXUS_DIR = "voxnexus-en-24M-mnn"
    const val VOXNEXUS_LICENSE_URL = "$VOXNEXUS_REPO/blob/$VOXNEXUS_REVISION/LICENSE"

    /**
     * [hfPath]: path in the Hugging Face repository; the release has the same files flat
     * (encoder.mnn, ..., LICENSE, NOTICE). SHA-256 pinned from the repository's mnn/SHA256SUMS
     * at [VOXNEXUS_REVISION] (checked against the downloaded files, 2026-12-13).
     */
    private fun voxnexus(hfPath: String, bytes: Long, sha256: String): ModelFile {
        val name = hfPath.substringAfterLast('/')
        return ModelFile(
            group = ModelGroup.SPEECH,
            url = "$VOXNEXUS_RELEASE/$name",
            fileName = "$VOXNEXUS_DIR/$name",
            downloadBytes = bytes,
            downloadSha256 = sha256,
            gzip = false,
            installedBytes = bytes,
            installedSha256 = sha256,
            authUrl = "$VOXNEXUS_HF/$hfPath",
        )
    }

    val VOXNEXUS_FILES = listOf(
        voxnexus("mnn/encoder.mnn", 25_921_988, "f3bf3f06d70d7c895011616568ca83b51547da75b25cd115772fa3fa160c5d8b"),
        voxnexus("mnn/decoder.mnn", 1_912_160, "09bf6397540b97883a6999c6ad31d0d6000ffb33e7b98688f866c7548b10ebac"),
        voxnexus("mnn/joiner.mnn", 399_168, "df67b4845cb4c5201ef694769efd81e83d16f52c7fd6f5aaed552e040bc6275b"),
        voxnexus("mnn/tokens.txt", 7_874, "c3a1239dd3078f0fed1104c6cc51c2eccfcfec0a0b7db1bf5097cc30acdd889a"),
        // the license and notice travel with the weights (VoxNexus ASR Community License 4.1)
        voxnexus("LICENSE", 16_095, "bfb82ba15498d92223ee4503e5a1d3538a6eda7fb5725fa9ea79b38c5c92c9ef"),
        voxnexus("NOTICE", 1_017, "81f61e4fe4d41fa73bfc696eefd791d552f9cfcb9eba0c72d7f5bdc1381a0633"),
    )

    /** Whether every VoxNexus file has a pinned hash (see [VOXNEXUS_FILES]). */
    val VOXNEXUS_PINNED: Boolean get() = VOXNEXUS_FILES.all { it.installedSha256.length == 64 }

    /**
     * Approximate download of Google ML Kit's English → Persian translation model (ML Kit does
     * not report it; ~30 MB), downloaded by ML Kit itself from Google's servers.
     */
    const val MLKIT_APPROX_BYTES = 30L * 1024 * 1024

    /** Directory of the Zipformer recognizer (and its punct/ model) in the models directory. */
    const val SHERPA_DIR = "zipformer-en-20M"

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

    private fun sherpa(url: String, name: String, bytes: Long, sha256: String) = ModelFile(
        group = ModelGroup.SPEECH,
        url = url,
        fileName = "$SHERPA_DIR/$name",
        downloadBytes = bytes,
        downloadSha256 = sha256,
        gzip = false,
        installedBytes = bytes,
        installedSha256 = sha256,
    )

    /** The faster recognizer (see SherpaAsrEngine); tinyasr ([ASR], [VAD]) stays the fallback. */
    val SHERPA_FILES = listOf(
        sherpa(
            "$ZIPFORMER/encoder-epoch-99-avg-1.int8.onnx",
            "encoder-epoch-99-avg-1.int8.onnx",
            42_845_182,
            "3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3",
        ),
        sherpa(
            "$ZIPFORMER/decoder-epoch-99-avg-1.int8.onnx",
            "decoder-epoch-99-avg-1.int8.onnx",
            539_499,
            "21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c",
        ),
        sherpa(
            "$ZIPFORMER/joiner-epoch-99-avg-1.int8.onnx",
            "joiner-epoch-99-avg-1.int8.onnx",
            259_572,
            "e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e",
        ),
        sherpa(
            "$ZIPFORMER/tokens.txt",
            "tokens.txt",
            5_048,
            "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb",
        ),
        sherpa(
            "$PUNCT/model.int8.onnx",
            "punct/model.int8.onnx",
            7_490_500,
            "9d611f445fe4a46186080fe161be6059d87d72eb88d3a8cb00c1a06e83a6067e",
        ),
        sherpa(
            "$PUNCT/bpe.vocab",
            "punct/bpe.vocab",
            149_430,
            "e118b7ad88c54db562517df49e1cffd4836d166c34fb190fd311d7f34eb238f5",
        ),
    )

    /**
     * The required downloads (the first screen installs them): VoxNexus-ASR-en-24M (default
     * recognizer) and tinyasr with its VAD (the fallback recognizer). The translator is Google
     * ML Kit, whose model ML Kit downloads itself from Google (not a file of this catalog).
     */
    val ALL: List<ModelFile> = listOf(
        ASR,
        VAD,
    ) + VOXNEXUS_FILES

    /**
     * Files the app knows but does not download: the Zipformer-20M recognizer (comparison only;
     * its runtime is not in default builds) and Marian (developer translator). They can be
     * imported from a folder and are kept if already installed (no orphan deletion).
     */
    val OPTIONAL: List<ModelFile> = SHERPA_FILES + MARIAN_FILES

    /** Every file the app may use: [ALL] and [OPTIONAL]. */
    val KNOWN: List<ModelFile> = ALL + OPTIONAL
}

enum class ModelGroup { SPEECH, TRANSLATION }

data class ModelFile(
    val group: ModelGroup,
    val url: String,
    /** Path relative to the models directory. */
    val fileName: String,
    val downloadBytes: Long,
    val downloadSha256: String,
    /** Downloaded as .gz and stored decompressed (tinyasr reads uncompressed files). */
    val gzip: Boolean,
    val installedBytes: Long,
    val installedSha256: String,
    /** Served only to an authenticated account (a gated Hugging Face repository). */
    val requiresAuth: Boolean = false,
    /**
     * Upstream URL used instead of [url] when the user set a Hugging Face token (the gated
     * VoxNexus repository); null: none.
     */
    val authUrl: String? = null,
) {
    /**
     * Path of the file as published, relative to a mirror's base URL: the same layout as the
     * models directory, with `.gz` for compressed models (`en-fa.tzf.gz`,
     * `marian-en-fa/encoder_model_quantized.onnx`).
     */
    val mirrorPath: String get() = if (gzip) "$fileName.gz" else fileName
}
