package com.lrcstudio.app.domain.autosync

import com.lrcstudio.app.data.model.LrcLine
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end check of the runner the editor uses: decode the track, separate the
 * vocals, align every line and build word timings. Skipped unless a storage
 * directory with `models/` and a 44.1 kHz WAV plus its line-level LRC are given:
 *
 *     AUTOSYNC_STORAGE=/tmp/hfa-spike/appstorage
 *     AUTOSYNC_AUDIO=/tmp/hfa-spike/data/de_messiah_stereo.wav
 *     AUTOSYNC_LRC=scripts/autosync/testdata/de_messiah.lines.lrc
 */
class AutoSyncRunnerTest {

    @Test
    fun fullRunProducesWordTimings() {
        val storage = System.getenv("AUTOSYNC_STORAGE")?.let(::File) ?: return
        val audio = System.getenv("AUTOSYNC_AUDIO")?.let(::File) ?: return
        val lrc = System.getenv("AUTOSYNC_LRC")?.let(::File) ?: return
        val runner = createAutoSyncRunner(storage.absolutePath)
        try {
            val alignment = System.getenv("AUTOSYNC_ALIGNMENT")?.let { AutoSyncModel.byId(it) }
                ?: AutoSyncModel.ALIGNMENT_EN
            assertEquals(ModelStatus.Ready::class, runner.status(alignment)::class)
            assertEquals(ModelStatus.Ready::class, runner.status(AutoSyncModel.SEPARATION)::class)
            assertTrue(runner.isAudioSupported(audio.name))

            val lines = lrc.readLines()
                .mapIndexedNotNull { index, raw -> LrcLine.fromLrcString(raw, index) }
                .take(6)
            var lastStage: AutoSyncStage? = null
            val outcome = kotlinx.coroutines.runBlocking {
                runner.run(
                    AutoSyncRequest(
                        audioPath = audio.absolutePath,
                        lines = lines,
                        separateVocals = true,
                        splitSyllables = true,
                        alignmentModel = alignment
                    )
                ) { stage -> lastStage = stage }
            }
            println(
                "AutoSyncRunnerTest: ${outcome.alignedLines}/${lines.size} lines, " +
                    "skipped ${outcome.skippedLines}, separated=${outcome.separatedVocals}, " +
                    "${outcome.seconds.toInt()} s, stage=$lastStage"
            )
            assertTrue(outcome.error == null, outcome.error)
            assertTrue(outcome.alignedLines > 0, "no lines aligned")
            assertTrue(outcome.separatedVocals)
            val first = outcome.lyrics.first { it.words.isNotEmpty() }
            println("  first line: ${first.text}")
            println("  words: " + first.words.joinToString { "${it.text}@${it.startTime}" })
            assertTrue(first.words.any { it.startTime > 0L })
            assertTrue(first.words.any { it.joinsPrevious }, "syllables were requested")
        } finally {
            runner.close()
        }
    }
}
