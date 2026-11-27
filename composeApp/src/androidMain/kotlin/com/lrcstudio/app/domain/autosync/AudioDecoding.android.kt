package com.lrcstudio.app.domain.autosync

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Decodes any container the platform codecs know (opus, mp3, m4a, flac, wav …)
 * with MediaExtractor/MediaCodec and resamples it to the models' 44.1 kHz.
 *
 * The output is accumulated as 16-bit frames first: a four-minute stereo track
 * then costs ~42 MB instead of ~85 MB, which matters next to the separator's own
 * buffers.
 */
actual fun decodeAudioFile(path: String): StereoPcm? {
    val file = File(path.removePrefix("file://"))
    if (!file.isFile) return null
    val extractor = MediaExtractor()
    var codec: MediaCodec? = null
    return try {
        extractor.setDataSource(file.absolutePath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (index in 0 until extractor.trackCount) {
            val candidate = extractor.getTrackFormat(index)
            val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = index
                format = candidate
                break
            }
        }
        if (trackIndex < 0 || format == null) return null
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val left = ShortFrames()
        val right = ShortFrames()
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val buffer = codec.getInputBuffer(inputIndex)
                    val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                    if (size < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(inputIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                outputIndex >= 0 -> {
                    if (bufferInfo.size > 0) {
                        val buffer = codec.getOutputBuffer(outputIndex)
                        if (buffer != null) {
                            buffer.position(bufferInfo.offset)
                            buffer.limit(bufferInfo.offset + bufferInfo.size)
                            val samples = ShortArray(bufferInfo.size / 2)
                            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples)
                            appendFrames(samples, channels, left, right)
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
        }
        val leftSamples = resampleTo44k(left.toFloatArray(), sampleRate)
        val rightSamples = resampleTo44k(right.toFloatArray(), sampleRate)
        StereoPcm(left = leftSamples, right = rightSamples)
    } catch (error: Throwable) {
        null
    } finally {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor.release() }
    }
}

actual fun isAudioPathSupported(path: String): Boolean {
    val extension = path.substringAfterLast('.', "").lowercase()
    return extension in setOf("opus", "ogg", "mp3", "m4a", "aac", "flac", "wav", "wave", "webm", "mp4")
}

private fun appendFrames(samples: ShortArray, channels: Int, left: ShortFrames, right: ShortFrames) {
    if (channels <= 0) return
    var index = 0
    while (index + channels <= samples.size) {
        val l = samples[index]
        val r = if (channels >= 2) samples[index + 1] else l
        left.add(l)
        right.add(r)
        index += channels
    }
}

private fun resampleTo44k(input: FloatArray, sourceRate: Int): FloatArray {
    if (sourceRate <= 0 || input.isEmpty()) return FloatArray(0)
    if (sourceRate == 44_100) return input
    val ratio = sourceRate.toDouble() / 44_100.0
    val length = (input.size / ratio).toInt().coerceAtLeast(1)
    return FloatArray(length) { index ->
        val position = index * ratio
        val first = min(position.toInt(), input.size - 1)
        val second = min(first + 1, input.size - 1)
        val fraction = (position - first).toFloat()
        input[first] * (1f - fraction) + input[second] * fraction
    }
}

/** Growable short buffer: a whole track must not be copied on every growth step. */
private class ShortFrames {
    private var data = ShortArray(1 shl 18)
    private var size = 0

    fun add(value: Short) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = value
    }

    fun toFloatArray(): FloatArray {
        data = data.copyOf(size)
        return FloatArray(size) { data[it] / 32768f }
    }
}
