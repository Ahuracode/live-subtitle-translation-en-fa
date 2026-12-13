package dev.anilbeesetti.nextplayer.core.livecaptions.translate

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import dev.anilbeesetti.nextplayer.core.livecaptions.SentenceTranslator
import dev.anilbeesetti.nextplayer.core.livecaptions.TranslatorUnavailableException
import dev.anilbeesetti.nextplayer.core.livecaptions.download.ModelCatalog
import java.io.Closeable
import java.util.concurrent.TimeUnit

/**
 * English → Persian with Google ML Kit's on-device translation (the default translator).
 *
 * The EN→FA model (~30 MB) is downloaded from Google's servers by ML Kit's own
 * [RemoteModelManager] (there is no supported way to load it from elsewhere); translation then
 * runs fully on the device. ML Kit is proprietary (Google APIs Terms of Service; the models count
 * as "related software" that may not be extracted or redistributed), unlike this GPL-3.0 app.
 *
 * All calls block: use them from background threads only (the engine's translation thread, the
 * controller's IO scope).
 */
class MlKitTranslator private constructor(private val translator: Translator) :
    SentenceTranslator,
    Closeable {

    override val label: String = LABEL

    override fun translate(sentence: String): String = Tasks.await(
        translator.translate(sentence),
        TRANSLATE_TIMEOUT_S,
        TimeUnit.SECONDS,
    )

    override fun close() = translator.close()

    /** ML Kit could not provide its model; the message is shown in the log and the UI. */
    class ModelUnavailableException(message: String, cause: Throwable? = null) :
        TranslatorUnavailableException(message, cause)

    companion object {
        const val LABEL = "mlkit-translate/en-fa"

        /** Approximate download size of the Persian model (ML Kit does not report it). */
        const val APPROX_MODEL_BYTES = ModelCatalog.MLKIT_APPROX_BYTES

        private const val TRANSLATE_TIMEOUT_S = 20L
        private const val CHECK_TIMEOUT_S = 15L

        private fun options() = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PERSIAN)
            .build()

        private fun model(language: String) = TranslateRemoteModel.Builder(language).build()

        /** Whether the EN and FA models are on the device. Blocking. */
        fun isDownloaded(): Boolean = runCatching {
            val manager = RemoteModelManager.getInstance()
            listOf(TranslateLanguage.ENGLISH, TranslateLanguage.PERSIAN).all {
                Tasks.await(manager.isModelDownloaded(model(it)), CHECK_TIMEOUT_S, TimeUnit.SECONDS)
            }
        }.getOrDefault(false)

        /**
         * Downloads the models from Google (any network). Blocking, up to [timeoutMinutes].
         * Throws [ModelUnavailableException] with the reason (Google unreachable, ...).
         */
        fun download(timeoutMinutes: Long = 15) {
            val manager = RemoteModelManager.getInstance()
            try {
                for (language in listOf(TranslateLanguage.ENGLISH, TranslateLanguage.PERSIAN)) {
                    Tasks.await(
                        manager.download(model(language), DownloadConditions.Builder().build()),
                        timeoutMinutes,
                        TimeUnit.MINUTES,
                    )
                }
            } catch (e: Exception) {
                throw ModelUnavailableException(
                    "ML Kit could not download the English→Persian model from Google: " +
                        (e.cause?.message ?: e.message ?: e.javaClass.simpleName),
                    e,
                )
            }
        }

        /** Deletes the downloaded Persian model (English is part of ML Kit). Blocking. */
        fun delete() {
            runCatching {
                Tasks.await(
                    RemoteModelManager.getInstance().deleteDownloadedModel(model(TranslateLanguage.PERSIAN)),
                    CHECK_TIMEOUT_S,
                    TimeUnit.SECONDS,
                )
            }
        }

        /** The translator, or [ModelUnavailableException] when the model is not downloaded. */
        fun load(): MlKitTranslator {
            if (!isDownloaded()) {
                throw ModelUnavailableException("ML Kit English→Persian model is not downloaded")
            }
            return MlKitTranslator(Translation.getClient(options()))
        }
    }
}
