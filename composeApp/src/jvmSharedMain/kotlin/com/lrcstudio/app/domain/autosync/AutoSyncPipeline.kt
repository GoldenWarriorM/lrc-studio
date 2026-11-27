package com.lrcstudio.app.domain.autosync

/**
 * The full auto-sync pipeline: separate the vocals once, then align every line
 * against the vocal stem.
 *
 * Separation is per track, not per line: the same stem serves all lines, and it
 * is what makes sparse lines safe — the aligner no longer hears the instrumental
 * passages it used to drift into. On "de messiah" this is the difference between
 * 86 ms and 72 ms median word error.
 */
class AutoSyncPipeline(
    private val aligner: AutoSyncEngine,
    private val separator: MdxVocalSeparator
) {
    /**
     * Aligns [lines] of a stereo 44.1 kHz track. [onSeparated] receives progress
     * in `0..1` while the model runs over the track, so a phone can show it.
     */
    fun align(
        lines: List<AutoSyncLine>,
        left: FloatArray,
        right: FloatArray,
        onSeparated: ((Float) -> Unit)? = null
    ): List<AutoSyncLineResult> {
        onSeparated?.invoke(0f)
        val stem = separator.separate(left, right) { fraction -> onSeparated?.invoke(fraction) }
        onSeparated?.invoke(1f)
        val mono = stem.mono()
        val durationMs = mono.size.toLong() * 1000L / PhonemeDecoder.SAMPLE_RATE
        return aligner.align(lines, durationMs) { startMs, endMs ->
            val from = (startMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(0, mono.size)
            val to = (endMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(from, mono.size)
            mono.copyOfRange(from, to)
        }
    }

    fun close() {
        separator.close()
    }
}
