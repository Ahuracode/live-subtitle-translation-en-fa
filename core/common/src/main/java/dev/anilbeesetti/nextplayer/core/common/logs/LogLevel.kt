package dev.anilbeesetti.nextplayer.core.common.logs

/**
 * Log levels as the single letters logcat uses (V, D, I, W, E, plus F/A for fatal/assert).
 * Without detailed logging only INFO and above are kept.
 */
object LogLevel {
    const val VERBOSE = 'V'
    const val DEBUG = 'D'
    const val INFO = 'I'
    const val WARN = 'W'
    const val ERROR = 'E'

    private const val ORDER = "VDIWEFA"

    /** Position of [level] in V < D < I < W < E < F < A (unknown letters rank as VERBOSE). */
    fun rank(level: Char): Int = ORDER.indexOf(level).coerceAtLeast(0)

    /** Whether a line at [level] is kept: everything when [detailed], otherwise INFO and up. */
    fun isLoggable(level: Char, detailed: Boolean): Boolean = detailed || rank(level) >= rank(INFO)
}
