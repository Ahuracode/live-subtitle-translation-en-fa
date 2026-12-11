package dev.anilbeesetti.nextplayer.core.livecaptions.audio

/** Receives the 16 kHz mono stream tapped from the player's audio pipeline. */
interface CaptionsAudioSink {
    /** Whether the tap should convert and deliver audio at all (false: pure pass-through). */
    val isCapturing: Boolean

    /**
     * A new continuous stream starts (playback start, seek, new item, format change). The next
     * sample delivered by [onPcm] is at media position [positionUs] (C.TIME_UNSET if unknown).
     */
    fun onStreamStart(positionUs: Long)

    /**
     * 16 kHz mono float samples; the first one is at media position [positionUs]. Called on the
     * audio thread.
     */
    fun onPcm(samples: FloatArray, count: Int, positionUs: Long)

    /** The current stream reached its end (end of media item). */
    fun onStreamEnd()

    /**
     * The player's audio cannot be tapped: a PCM encoding the tap does not convert (it is then
     * skipped by the pipeline). Passthrough, offload and tunneling skip the tap entirely and are
     * noticed by the absence of audio while playing instead.
     */
    fun onCaptureUnsupported() {}

    /**
     * The player's decoded audio format the tap converts from (for the log): sample rate,
     * channel count and PCM encoding name. Called when the pipeline is configured.
     */
    fun onAudioFormat(sampleRate: Int, channels: Int, encoding: String) {}
}
