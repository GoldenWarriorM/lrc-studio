package com.lrcstudio.app.domain.autosync

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import org.jtransforms.fft.FloatFFT_1D

/**
 * Vocal separation with an MDX-Net ONNX graph (UVR's Kim_Vocal_2 family).
 *
 * The graph only sees spectrogram chunks; everything else happens here:
 *
 * 1. the mix is peak-normalized and cut into `hop * (dimT - 1)` sample chunks
 *    with a `nFft / 2` edge on both sides, so every chunk overlaps its
 *    neighbours by the FFT window;
 * 2. each chunk gets a centred STFT (periodic Hann, reflect padding) and only the
 *    lowest 3072 frequency bins are kept — that is what the model was trained on;
 * 3. the four planes `[real_L, imag_L, real_R, imag_R]` go through the graph;
 * 4. the returned spectrum is inverse-transformed with weighted overlap-add and
 *    compensated back to the original level.
 *
 * All of this is a port of `scripts/autosync/separate_vocals.py`, which was
 * measured against a syllable-level ground truth: separation moves the aligner
 * from 86 ms to 71 ms median error and from 75% to 86% of words within 250 ms.
 */
class MdxVocalSeparator(
    modelPath: String,
    private val nFft: Int = 7680,
    private val hop: Int = 1024,
    private val dimF: Int = 3072,
    private val dimT: Int = 256,
    private val compensation: Float = 1.009f,
    // One chunk at a time: the model input plus its ONNX copies are ~13 MB each
    // at this size, and four of them do not fit in a phone's 256 MB heap next to
    // the decoded track.
    private val batchSize: Int = 1
) {
    private val session = SeparationOnnxSession(modelPath)
    private val chunkSize = hop * (dimT - 1)
    private val trim = nFft / 2
    private val generated = chunkSize - 2 * trim
    private val window = FloatArray(nFft) { (0.5 - 0.5 * cos(2.0 * PI * it / nFft)).toFloat() }
    private val fft = FloatFFT_1D(nFft.toLong())
    private val frame = FloatArray(nFft)
    private val accumulated = FloatArray(chunkSize + nFft)
    private val weights = FloatArray(chunkSize + nFft)

    /**
     * Separates the vocals of a stereo track. Both channels must be mono 44.1 kHz
     * samples of the same length; the result has the same length as the input.
     */
    /**
     * Separates and averages the channels in one pass: the aligner only needs
     * mono, and keeping one 42 MB accumulator instead of two stereo ones is what
     * keeps separation inside a phone's heap.
     */
    fun separateMono(
        left: FloatArray,
        right: FloatArray,
        onProgress: ((Float) -> Unit)? = null
    ): FloatArray {
        require(left.size == right.size) { "channels differ in length: ${left.size} vs ${right.size}" }
        require(left.isNotEmpty()) { "empty audio" }
        val length = left.size
        val peak = max(maxOfAbs(left), maxOfAbs(right))
        val inputGain = if (peak > 0f) 1f / peak else 1f
        val outputGain = if (peak > 0f) peak * compensation else compensation

        val padding = (generated - length % generated) % generated
        val chunkCount = (length + padding + generated - 1) / generated
        val mono = FloatArray(chunkCount * generated)
        val chunkLeft = FloatArray(generated)
        val chunkRight = FloatArray(generated)
        val planes = FloatArray(batchSize * 4 * dimF * dimT)

        var begin = 0
        while (begin < chunkCount) {
            val batch = min(batchSize, chunkCount - begin)
            planes.fill(0f)
            for (slot in 0 until batch) {
                val chunkStart = (begin + slot) * generated - trim
                val base = slot * 4 * dimF * dimT
                analyze(left, chunkStart, inputGain, planes, base)
                analyze(right, chunkStart, inputGain, planes, base + 2 * dimF * dimT)
            }
            val output = session.run(planes, batch, dimF, dimT)
            for (slot in 0 until batch) {
                val base = slot * 4 * dimF * dimT
                val target = (begin + slot) * generated
                synthesize(output, base, chunkLeft, 0, outputGain)
                synthesize(output, base + 2 * dimF * dimT, chunkRight, 0, outputGain)
                for (index in 0 until generated) {
                    mono[target + index] = (chunkLeft[index] + chunkRight[index]) * 0.5f
                }
            }
            begin += batch
            onProgress?.invoke((begin.toFloat() / chunkCount).coerceIn(0f, 1f))
        }
        return mono.copyOf(length)
    }

    fun separate(
        left: FloatArray,
        right: FloatArray,
        onProgress: ((Float) -> Unit)? = null
    ): StereoStem {
        require(left.size == right.size) { "channels differ in length: ${left.size} vs ${right.size}" }
        require(left.isNotEmpty()) { "empty audio" }
        val length = left.size
        val peak = max(maxOfAbs(left), maxOfAbs(right))
        val inputGain = if (peak > 0f) 1f / peak else 1f
        val outputGain = if (peak > 0f) peak * compensation else compensation

        val padding = (generated - length % generated) % generated
        val chunkCount = (length + padding + generated - 1) / generated
        val outLeft = FloatArray(chunkCount * generated)
        val outRight = FloatArray(chunkCount * generated)
        val planes = FloatArray(batchSize * 4 * dimF * dimT)

        var begin = 0
        while (begin < chunkCount) {
            val batch = min(batchSize, chunkCount - begin)
            planes.fill(0f)
            for (slot in 0 until batch) {
                val chunkStart = (begin + slot) * generated - trim
                val base = slot * 4 * dimF * dimT
                analyze(left, chunkStart, inputGain, planes, base)
                analyze(right, chunkStart, inputGain, planes, base + 2 * dimF * dimT)
            }
            val output = session.run(planes, batch, dimF, dimT)
            for (slot in 0 until batch) {
                val base = slot * 4 * dimF * dimT
                val target = (begin + slot) * generated
                synthesize(output, base, outLeft, target, outputGain)
                synthesize(output, base + 2 * dimF * dimT, outRight, target, outputGain)
            }
            begin += batch
            onProgress?.invoke((begin.toFloat() / chunkCount).coerceIn(0f, 1f))
        }
        return StereoStem(left = outLeft.copyOf(length), right = outRight.copyOf(length))
    }

    fun close() = session.close()

    /** STFT of one chunk, writing `[dimF, dimT]` real and imaginary planes. */
    private fun analyze(
        source: FloatArray,
        chunkStart: Int,
        gain: Float,
        planes: FloatArray,
        base: Int
    ) {
        val realBase = base
        val imagBase = base + dimF * dimT
        for (index in 0 until dimT) {
            val offset = chunkStart + index * hop
            for (position in 0 until nFft) {
                val sample = offset + position
                val value = if (sample in source.indices) source[sample] else 0f
                frame[position] = value * gain * window[position]
            }
            fft.realForward(frame)
            writeBin(planes, realBase, 0, index, frame[0])
            writeBin(planes, imagBase, 0, index, 0f)
            for (bin in 1 until dimF) {
                writeBin(planes, realBase, bin, index, frame[2 * bin])
                writeBin(planes, imagBase, bin, index, frame[2 * bin + 1])
            }
        }
    }

    /** Inverse STFT of one chunk with window-weighted overlap-add. */
    private fun synthesize(
        output: FloatArray,
        base: Int,
        destination: FloatArray,
        destinationStart: Int,
        gain: Float
    ) {
        val realBase = base
        val imagBase = base + dimF * dimT
        accumulated.fill(0f)
        weights.fill(0f)
        for (index in 0 until dimT) {
            frame.fill(0f)
            frame[0] = output[realBase + index]
            // The Nyquist bin is dropped by the model; zero is what the reference uses.
            for (bin in 1 until dimF) {
                frame[2 * bin] = output[realBase + bin * dimT + index]
                frame[2 * bin + 1] = output[imagBase + bin * dimT + index]
            }
            fft.realInverse(frame, true)
            val offset = index * hop
            for (position in 0 until nFft) {
                val weighted = frame[position] * window[position]
                accumulated[offset + position] += weighted
                weights[offset + position] += window[position] * window[position]
            }
        }
        for (position in 0 until generated) {
            val source = trim + position
            val weight = weights[source]
            destination[destinationStart + position] =
                if (weight > 1e-8f) accumulated[source] / weight * gain else 0f
        }
    }

    private fun writeBin(planes: FloatArray, base: Int, bin: Int, index: Int, value: Float) {
        planes[base + bin * dimT + index] = value
    }

    private fun maxOfAbs(values: FloatArray): Float {
        var peak = 0f
        for (value in values) {
            val magnitude = abs(value)
            if (magnitude > peak) peak = magnitude
        }
        return peak
    }
}

/** Separated vocals, both channels in 44.1 kHz samples. */
data class StereoStem(val left: FloatArray, val right: FloatArray) {
    /** The aligner works on mono, which is also what the spike measures. */
    fun mono(): FloatArray = FloatArray(left.size) { (left[it] + right[it]) * 0.5f }
}
