package com.lrcstudio.app.domain.autosync

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min

/** One aligned word inside the window, in seconds from the window's first sample. */
data class DecodedWord(val text: String, val startSec: Double, val endSec: Double)

/**
 * Port of HubertFA's forced-alignment decoder (Apache-2.0, `tools/decoder.py`):
 * a Viterbi pass over the phone sequence with three move types (stay, advance
 * one phone, skip a phone) driven by the frame logits and the boundary logits.
 *
 * The vocabulary is the model's own (`vocab.json`); `SP` is class 0 and is the
 * separator the G2P puts around every word.
 */
class PhonemeDecoder(
    private val vocab: Map<String, Int>,
    private val sampleRate: Int = SAMPLE_RATE,
    private val hopSize: Int = HOP_SIZE
) {
    private val frameSeconds = hopSize.toDouble() / sampleRate

    /**
     * Aligns [sequence] to the window the logits were produced from.
     *
     * [wavLengthSeconds] is the length of that window: the model may answer with
     * a frame or two more than the audio covers, and those extra frames are
     * dropped here exactly as the reference implementation does.
     */
    fun decode(logits: AlignmentLogits, wavLengthSeconds: Double, sequence: PhoneSequence): List<DecodedWord> {
        if (sequence.words.isEmpty()) return emptyList()
        val frames = min(logits.frames, ((wavLengthSeconds * sampleRate + 0.5) / hopSize).toInt())
        val ids = IntArray(sequence.phones.size) { index ->
            requireNotNull(vocab[sequence.phones[index]]) { "phone ${sequence.phones[index]} is not in the model vocabulary" }
        }
        if (frames <= 0 || ids.size > frames) return emptyList()

        val vocabSize = logits.vocabSize
        val mask = FloatArray(vocabSize) { 1e9f }
        for (id in ids) mask[id] = 0f
        mask[0] = 0f

        // log-softmax over the whole vocabulary for each frame, then keep only the
        // classes this line can use: the reference masks the rest with 1e9.
        val phoneLogProb = Array(ids.size) { DoubleArray(frames) }
        for (frame in 0 until frames) {
            var max = Double.NEGATIVE_INFINITY
            for (classIndex in 0 until vocabSize) {
                val value = logits.phFrameLogits[classIndex * logits.frames + frame].toDouble() - mask[classIndex]
                if (value > max) max = value
            }
            var sum = 0.0
            for (classIndex in 0 until vocabSize) {
                val value = logits.phFrameLogits[classIndex * logits.frames + frame].toDouble() - mask[classIndex]
                sum += exp(value - max)
            }
            val logSum = max + ln(sum)
            for (phone in ids.indices) {
                val classIndex = ids[phone]
                phoneLogProb[phone][frame] =
                    logits.phFrameLogits[classIndex * logits.frames + frame].toDouble() - mask[classIndex] - logSum
            }
        }

        val edge = DoubleArray(frames) { frame -> sigmoid(logits.phEdgeLogits[frame].toDouble()) }
        val edgeDiff = DoubleArray(frames) { frame -> if (frame + 1 < frames) edge[frame + 1] - edge[frame] else 0.0 }
        val edgeProb = DoubleArray(frames) { frame ->
            (edge[frame] + if (frame > 0) edge[frame - 1] else 0.0).coerceIn(0.0, 1.0)
        }

        val path = viterbi(ids, phoneLogProb, edgeProb, frames) ?: return emptyList()
        val phoneTimes = DoubleArray(path.phoneStarts.size + 1)
        for (index in path.phoneStarts.indices) {
            val fractional = (edgeDiff[path.phoneStarts[index]] / 2).coerceIn(-0.5, 0.5)
            phoneTimes[index] = (frameSeconds * (path.phoneStarts[index] + fractional)).coerceAtLeast(0.0)
        }
        phoneTimes[path.phoneStarts.size] = frameSeconds * frames

        return wordsFromPath(path, phoneTimes, sequence)
    }

    private class Path(val phones: List<Int>, val phoneStarts: List<Int>)

    private fun viterbi(
        ids: IntArray,
        phoneLogProb: Array<DoubleArray>,
        edgeProb: DoubleArray,
        frames: Int
    ): Path? {
        val states = ids.size
        val skip = if (states >= 2) 2 else 1
        val negInf = Double.NEGATIVE_INFINITY
        val dp = DoubleArray(states * frames) { negInf }
        val back = IntArray(states * frames) { -1 }
        val currentMax = DoubleArray(states) { negInf }

        dp[0] = phoneLogProb[0][0]
        currentMax[0] = phoneLogProb[0][0]
        if (ids[0] == 0 && states > 1) {
            dp[frames] = phoneLogProb[1][0]
            currentMax[1] = phoneLogProb[1][0]
        }

        val skipCandidate = DoubleArray(states)
        val skipAllowed = BooleanArray(states)
        val scale = frames.toDouble() / states
        for (frame in 1 until frames) {
            val edgeLog = ln(edgeProb[frame] + 1e-6)
            val notEdgeLog = ln(1.0 - edgeProb[frame] + 1e-6)
            skipCandidate.fill(negInf)
            skipAllowed.fill(false)
            for (state in skip until states) {
                val from = state - skip
                val resetIndex = (from + 1).coerceAtMost(states - 1)
                skipAllowed[state] = resetIndex >= states - 1 || ids[resetIndex] == 0
                skipCandidate[state] = dp[from * frames + (frame - 1)] +
                    phoneLogProb[from][frame] + edgeLog + currentMax[from] * scale
            }
            for (state in 0 until states) {
                val previous = state * frames + (frame - 1)
                val stay = dp[previous] + phoneLogProb[state][frame] + notEdgeLog
                val advance = if (state >= 1) {
                    dp[previous - frames] + phoneLogProb[state - 1][frame] + edgeLog +
                        currentMax[state - 1] * scale
                } else {
                    negInf
                }
                val jump = if (state >= skip && skipAllowed[state]) skipCandidate[state] else negInf
                var best = stay
                var move = 0
                if (advance > best) {
                    best = advance
                    move = 1
                }
                if (jump > best) {
                    best = jump
                    move = 2
                }
                dp[state * frames + frame] = best
                back[state * frames + frame] = move
            }
            for (state in 0 until states) {
                currentMax[state] = if (back[state * frames + frame] == 0) {
                    maxOf(currentMax[state], phoneLogProb[state][frame])
                } else {
                    phoneLogProb[state][frame]
                }
                if (ids[state] == 0) currentMax[state] = 0.0
            }
        }

        var state = when {
            states > 1 && dp[(states - 2) * frames + (frames - 1)] > dp[(states - 1) * frames + (frames - 1)] && ids[states - 1] == 0 ->
                states - 2
            else -> states - 1
        }
        val phones = ArrayList<Int>(states)
        val starts = ArrayList<Int>(states)
        // Frame 0 is part of the walk: its backtrack entry is still -1, which
        // the reference treats as "enter this phone at the first frame", so the
        // walk always ends with one extra phone pinned to the window start.
        for (frame in frames - 1 downTo 0) {
            val move = back[state * frames + frame]
            if (move != 0) {
                phones += state
                starts += frame
                if (move == 1) state -= 1 else if (move == 2) state -= 2
            }
        }
        phones.reverse()
        starts.reverse()
        return Path(phones, starts)
    }

    private fun wordsFromPath(path: Path, phoneTimes: DoubleArray, sequence: PhoneSequence): List<DecodedWord> {
        val words = ArrayList<DecodedWord>()
        var currentWord = -1
        var start = 0.0
        var end = 0.0
        for (index in path.phones.indices) {
            val phoneIndex = path.phones[index]
            if (sequence.phones[phoneIndex] == "SP") continue
            val wordIndex = sequence.phoneWordIndex[phoneIndex]
            if (wordIndex < 0 || wordIndex >= sequence.words.size) continue
            val phoneStart = phoneTimes[index]
            val phoneEnd = phoneTimes[index + 1]
            if (phoneStart >= phoneEnd) continue
            if (wordIndex != currentWord) {
                if (currentWord >= 0) words += DecodedWord(sequence.words[currentWord], start, end)
                currentWord = wordIndex
                start = phoneStart
            }
            end = phoneEnd
        }
        if (currentWord >= 0) words += DecodedWord(sequence.words[currentWord], start, end)
        return words
    }

    private fun sigmoid(value: Double): Double = 1.0 / (1.0 + exp(-value))

    companion object {
        const val SAMPLE_RATE = 44_100
        /** The model's mel hop at 44.1 kHz: one output frame is exactly 10 ms. */
        const val HOP_SIZE = 441
    }
}
