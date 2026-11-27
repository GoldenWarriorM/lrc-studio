package com.lrcstudio.app.domain.autosync

/** One line to align: its LRC timestamp is the authority for where it starts. */
data class AutoSyncLine(val startMs: Long, val text: String)

/** A word placed inside its line, in song time. */
data class AutoSyncWord(val text: String, val startMs: Long, val endMs: Long)

data class AutoSyncLineResult(
    val line: AutoSyncLine,
    val words: List<AutoSyncWord>,
    /** Tokens the dictionary did not know; they are left without timings. */
    val missing: List<String> = emptyList(),
    val error: String? = null
) {
    val aligned: Boolean get() = error == null && words.isNotEmpty()
}

/**
 * Runs HubertFA over each line's own audio window and turns phone boundaries into
 * word timings.
 *
 * The window starts exactly at the line's LRC timestamp and ends where the next
 * line starts, so the model can never slide a word into the neighbouring line;
 * every produced word is clamped into that interval as well. [window] returns
 * mono 44.1 kHz samples for a `[startMs, endMs)` range, which the platform layer
 * decodes (whole-song decoding would need ~40 MB for a four-minute track).
 */
class AutoSyncEngine(
    private val session: AlignmentOnnxSession,
    private val dictionary: Cmudict,
    vocab: Map<String, Int>,
    private val language: String = "en",
    private val decoder: PhonemeDecoder = PhonemeDecoder(vocab)
) {
    fun align(
        lines: List<AutoSyncLine>,
        durationMs: Long,
        onLine: ((done: Int, total: Int) -> Unit)? = null,
        window: (startMs: Long, endMs: Long) -> FloatArray
    ): List<AutoSyncLineResult> {
        val ordered = lines.sortedBy { it.startMs }
        return ordered.mapIndexed { index, line ->
            onLine?.invoke(index, ordered.size)
            val nextStart = ordered.getOrNull(index + 1)?.startMs
            val lineEnd = nextStart?.takeIf { it > line.startMs } ?: durationMs
            val windowEnd = windowEnd(line.startMs, nextStart, lineEnd)
            if (windowEnd <= line.startMs) {
                return@mapIndexed AutoSyncLineResult(line, emptyList(), error = "line is outside the audio")
            }
            alignLine(line, lineEnd, window(line.startMs, windowEnd))
        }
    }

    /**
     * A middle line's window runs up to the next line's timestamp. The last line
     * has no next timestamp to stop at, so it gets a bounded tail instead of the
     * whole instrumental outro.
     */
    private fun windowEnd(lineStart: Long, nextStart: Long?, lineEnd: Long): Long {
        val raw = nextStart?.takeIf { it > lineStart } ?: (lineStart + LAST_LINE_TAIL_MS)
        return maxOf(raw, lineStart + MIN_LINE_WINDOW_MS)
            .coerceAtMost(maxOf(lineEnd, lineStart + MIN_LINE_WINDOW_MS))
            .coerceAtMost(lineStart + MAX_LINE_WINDOW_MS)
    }

    private fun alignLine(
        line: AutoSyncLine,
        lineEndMs: Long,
        samples: FloatArray
    ): AutoSyncLineResult {
        val tokens = line.text.split(WHITESPACE).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return AutoSyncLineResult(line, emptyList(), error = "empty line")
        // "years," is looked up as "years" but written back with its comma, and
        // the decoded words are matched to tokens by position: a chorus repeats
        // the same word many times, so the text alone cannot identify a word.
        val keys = tokens.map(::lookupKey)
        val tokenIndexes = keys.indices.filter { keys[it].isNotEmpty() }
        val sequence = CmudictG2p.prepare(tokenIndexes.map { keys[it] }, dictionary, language)
        if (sequence.nothingToAlign) {
            return AutoSyncLineResult(line, emptyList(), missing = sequence.missing, error = "no known words")
        }
        val seconds = samples.size.toDouble() / PhonemeDecoder.SAMPLE_RATE
        val decoded = try {
            decoder.decode(session.run(samples), seconds, sequence)
        } catch (error: Exception) {
            return AutoSyncLineResult(line, emptyList(), missing = sequence.missing, error = error.message)
        }
        val words = decoded.mapIndexedNotNull { index, word ->
            val tokenIndex = tokenIndexes.getOrNull(index) ?: return@mapIndexedNotNull null
            val start = (line.startMs + (word.startSec * 1000).toLong()).coerceIn(line.startMs, lineEndMs)
            val end = (line.startMs + (word.endSec * 1000).toLong()).coerceIn(start, lineEndMs)
            AutoSyncWord(tokens[tokenIndex], start, end)
        }
        return AutoSyncLineResult(line, words, missing = sequence.missing)
    }

    private fun lookupKey(token: String): String =
        token.trim { !it.isLetterOrDigit() && it != '\'' }.lowercase()

    private companion object {
        val WHITESPACE = Regex("\\s+")
        const val MIN_LINE_WINDOW_MS = 800L
        const val LAST_LINE_TAIL_MS = 3_000L
        /**
         * A big instrumental gap between two lines would otherwise give the
         * model 20+ seconds of music to place the words into, and on "de
         * messiah" that moved whole phrases by 12-22 s. Six seconds is well
         * above the slowest sung line here (3.5 s).
         */
        const val MAX_LINE_WINDOW_MS = 6_000L
    }
}
