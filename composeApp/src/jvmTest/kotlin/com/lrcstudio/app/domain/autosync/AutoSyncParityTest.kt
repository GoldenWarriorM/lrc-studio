package com.lrcstudio.app.domain.autosync

import java.io.File
import javax.sound.sampled.AudioSystem
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Compares the Kotlin decoder against the Python spike on one and the same file.
 *
 * The test is skipped unless the environment points at the unpacked model and a
 * reference run, because both are large local artifacts:
 *
 *     HFA_MODEL_DIR=/tmp/hfa-spike/release/1218_hfa_model_new_dict
 *     HFA_AUDIO=/tmp/hfa-spike/data/noise.wav
 *     HFA_REPORT=/tmp/hfa-spike/data/noise.report.json
 *
 * One frame is 10 ms, so a 20 ms tolerance catches any real divergence in the
 * Viterbi pass while ignoring float32 rounding.
 */
class AutoSyncParityTest {

    private val toleranceMs = 20.0

    @Test
    fun kotlinTimingsMatchPythonReference() {
        val modelDir = System.getenv("HFA_MODEL_DIR")?.let(::File)
        val audioFile = System.getenv("HFA_AUDIO")?.let(::File)
        val reportFile = System.getenv("HFA_REPORT")?.let(::File)
        if (modelDir == null || audioFile == null || reportFile == null ||
            !modelDir.isDirectory || !audioFile.isFile || !reportFile.isFile
        ) {
            println("AutoSyncParityTest: set HFA_MODEL_DIR, HFA_AUDIO and HFA_REPORT to run")
            return
        }

        val vocab = readVocab(File(modelDir, "vocab.json"))
        val dictionary = Cmudict.parse(File(modelDir, "ds_cmudict-07b.txt").readText())
        val samples = readMonoPcm(audioFile)
        val report = Json.parseToJsonElement(reportFile.readText()).jsonObject
        val referenceLines = report["lines"]?.jsonArray ?: error("report has no lines")

        val lines = referenceLines.map { element ->
            val entry = element.jsonObject
            AutoSyncLine(
                startMs = entry.getValue("start_ms").jsonPrimitive.long,
                text = entry.getValue("text").jsonPrimitive.content
            )
        }
        val durationMs = samples.size.toLong() * 1000L / PhonemeDecoder.SAMPLE_RATE

        val session = AlignmentOnnxSession(File(modelDir, "model.onnx").absolutePath)
        val results = try {
            AutoSyncEngine(session, dictionary, vocab).align(lines, durationMs) { startMs, endMs ->
                val from = (startMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(0, samples.size)
                val to = (endMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(from, samples.size)
                samples.copyOfRange(from, to)
            }
        } finally {
            session.close()
        }

        var compared = 0
        val problems = mutableListOf<String>()
        referenceLines.forEachIndexed line@{ index, element ->
            val entry = element.jsonObject
            val expected = entry["timings"]?.jsonArray ?: return@line
            val actual = results.getOrNull(index)?.words.orEmpty()
            if (actual.size != expected.size) {
                problems += "line ${index + 1}: ${actual.size} words, expected ${expected.size}" +
                    (results.getOrNull(index)?.error?.let { " (${it})" } ?: "")
            }
            expected.forEachIndexed word@{ wordIndex, wordElement ->
                val expectedWord = wordElement.jsonObject
                val actualWord = actual.getOrNull(wordIndex) ?: return@word
                val expectedStart = expectedWord.getValue("start_ms").jsonPrimitive.content.toDouble()
                val expectedEnd = expectedWord.getValue("end_ms").jsonPrimitive.content.toDouble()
                if (expectedWord.getValue("text").jsonPrimitive.content != actualWord.text) {
                    problems += "line ${index + 1} word ${wordIndex + 1}: '${actualWord.text}' vs " +
                        "'${expectedWord.getValue("text").jsonPrimitive.content}'"
                    return@word
                }
                val startDelta = abs(actualWord.startMs - expectedStart)
                val endDelta = abs(actualWord.endMs - expectedEnd)
                if (startDelta > toleranceMs || endDelta > toleranceMs) {
                    problems += "line ${index + 1} word ${wordIndex + 1} '${actualWord.text}': " +
                        "start ${expectedStart} → ${actualWord.startMs}, end ${expectedEnd} → ${actualWord.endMs}"
                }
                compared++
            }
        }

        println("AutoSyncParityTest: compared $compared words across ${referenceLines.size} lines")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    private fun readVocab(file: File): Map<String, Int> {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        return root.getValue("vocab").jsonObject.mapValues { (_, value) -> value.jsonPrimitive.content.toInt() }
    }

    /** The reference runs decode mono 16-bit PCM; anything else is not comparable. */
    private fun readMonoPcm(file: File): FloatArray {
        AudioSystem.getAudioInputStream(file).use { stream ->
            val format = stream.format
            require(format.channels == 1) { "expected mono, got ${format.channels} channels" }
            require(format.sampleSizeInBits == 16) { "expected 16-bit PCM, got ${format.sampleSizeInBits}" }
            require(format.sampleRate.toInt() == PhonemeDecoder.SAMPLE_RATE) {
                "expected ${PhonemeDecoder.SAMPLE_RATE} Hz, got ${format.sampleRate}"
            }
            val bytes = stream.readBytes()
            return FloatArray(bytes.size / 2) { index ->
                val low = bytes[index * 2].toInt() and 0xFF
                val high = bytes[index * 2 + 1].toInt()
                ((low or (high shl 8)).toShort()).toFloat() / 32768f
            }
        }
    }
}
