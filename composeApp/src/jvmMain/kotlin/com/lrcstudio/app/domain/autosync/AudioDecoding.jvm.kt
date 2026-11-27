package com.lrcstudio.app.domain.autosync

import java.io.File
import javax.sound.sampled.AudioSystem
import kotlin.math.min

/** Desktop: the JDK decodes WAV/AIFF; other containers need ffmpeg, which the app does not ship. */
actual fun decodeAudioFile(path: String): StereoPcm? {
    val file = File(path.removePrefix("file://"))
    if (!file.isFile) return null
    return try {
        AudioSystem.getAudioInputStream(file).use { stream ->
            val format = stream.format
            if (format.sampleSizeInBits != 16) return null
            val channels = format.channels
            val bytes = stream.readBytes()
            val frames = bytes.size / (2 * channels)
            val left = FloatArray(frames)
            val right = FloatArray(frames)
            for (index in 0 until frames) {
                val base = index * 2 * channels
                left[index] = sample(bytes, base)
                right[index] = if (channels >= 2) sample(bytes, base + 2) else left[index]
            }
            val rate = format.sampleRate.toInt()
            StereoPcm(resampleTo44k(left, rate), resampleTo44k(right, rate))
        }
    } catch (_: Exception) {
        null
    }
}

actual fun isAudioPathSupported(path: String): Boolean =
    path.substringAfterLast('.', "").lowercase() in setOf("wav", "wave", "aiff", "aif")

private fun sample(bytes: ByteArray, offset: Int): Float {
    val low = bytes[offset].toInt() and 0xFF
    val high = bytes[offset + 1].toInt()
    return ((low or (high shl 8)).toShort()).toFloat() / 32768f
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
