package com.lrcstudio.app.domain.autosync

import androidx.compose.runtime.Immutable
import com.lrcstudio.app.data.model.LrcLine
import com.lrcstudio.app.data.model.Song
import com.lrcstudio.app.data.repository.SongRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One auto-sync run, from the moment it starts until its result is dismissed. */
@Immutable
data class AutoSyncRunState(
    /** Identity of this run, so an editor applies its result exactly once. */
    val id: Long,
    val songId: String,
    val songTitle: String,
    val busy: Boolean,
    val stage: AutoSyncStage? = null,
    /** The lyrics as they were before the run, kept for the one-step revert. */
    val before: List<LrcLine> = emptyList(),
    val outcome: AutoSyncOutcome? = null,
    val error: String? = null
)

/**
 * Owns the running auto-sync at app level instead of inside the editor.
 *
 * Closing the editor (going to the library, opening another song) used to
 * cancel the run: the job lived in the view model's scope, so its progress
 * disappeared and its result was never written. The run and its result now live
 * here, next to the model downloads, and [SongRepository] is written from this
 * scope: a sync that finishes while the user is elsewhere still lands in the
 * song, and the editor only mirrors the state.
 */
class AutoSyncController(
    private val runner: AutoSyncRunner?,
    private val songRepository: SongRepository,
    private val notifier: AutoSyncNotifier? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _run = MutableStateFlow<AutoSyncRunState?>(null)
    val run: StateFlow<AutoSyncRunState?> = _run.asStateFlow()

    private var job: Job? = null
    private var nextId = 1L

    fun start(song: Song, request: AutoSyncRequest) {
        val runner = runner ?: return
        if (_run.value?.busy == true) return
        val state = AutoSyncRunState(
            id = nextId++,
            songId = song.id,
            songTitle = song.title,
            busy = true,
            stage = AutoSyncStage.Preparing,
            before = request.lines
        )
        _run.value = state
        notifier?.start("Preparing the audio…")
        job = scope.launch {
            val outcome = try {
                withContext(Dispatchers.Default) {
                    runner.run(request) { stage ->
                        _run.update { current ->
                            if (current?.id == state.id) current.copy(stage = stage) else current
                        }
                        notifyStage(stage)
                    }
                }
            } catch (cancelled: CancellationException) {
                notifier?.cancel()
                _run.value = state.copy(busy = false, stage = null, error = "Cancelled")
                throw cancelled
            } catch (error: Throwable) {
                // OutOfMemoryError is an Error: report it instead of dying.
                AutoSyncOutcome(
                    lyrics = emptyList(),
                    alignedLines = 0,
                    skippedLines = 0,
                    missingWords = 0,
                    seconds = 0.0,
                    separatedVocals = false,
                    error = error.message ?: "Auto-sync failed"
                )
            } finally {
                job = null
            }
            finish(state, outcome)
        }
    }

    private fun finish(state: AutoSyncRunState, outcome: AutoSyncOutcome) {
        val error = outcome.error
        if (error != null) {
            notifier?.finish("Auto-sync failed", error)
            _run.value = state.copy(busy = false, stage = null, error = error)
            return
        }
        if (outcome.lyrics.isEmpty()) {
            notifier?.cancel()
            _run.value = state.copy(busy = false, stage = null, error = "Nothing to apply")
            return
        }
        // Saved here, not by the editor: the result must land even if the user
        // left the editor before the aligner finished.
        songRepository.getById(state.songId)?.let { song ->
            songRepository.update(
                song.copy(lyrics = outcome.lyrics, wordSyncEnabled = true)
            )
        }
        notifier?.finish(
            "Auto-sync finished",
            "${outcome.alignedLines} lines placed · ${outcome.seconds.toInt()} s"
        )
        _run.value = state.copy(busy = false, stage = null, outcome = outcome)
    }

    fun cancel() {
        val state = _run.value ?: return
        if (!state.busy) return
        notifier?.cancel()
        job?.cancel()
        job = null
        _run.value = state.copy(busy = false, stage = null, error = "Cancelled")
    }

    /** Puts the pre-run lyrics back and forgets the finished run. */
    fun revert() {
        val state = _run.value ?: return
        if (state.busy || state.outcome == null) return
        songRepository.getById(state.songId)?.let { song ->
            songRepository.update(song.copy(lyrics = state.before))
        }
        _run.value = null
    }

    fun clearError() {
        _run.update { state ->
            if (state != null && !state.busy) state.copy(error = null) else state
        }
    }

    /** Forgets the finished run (its result was dismissed). */
    fun dismiss() {
        if (_run.value?.busy != true) _run.value = null
    }

    fun close() {
        scope.cancel()
    }

    /** Mirrors the pipeline stage into the ongoing notification. */
    private fun notifyStage(stage: AutoSyncStage) {
        val notifier = notifier ?: return
        when (stage) {
            is AutoSyncStage.Decoding -> notifier.update(
                "Reading the audio · ${(stage.fraction * 100).toInt()}%",
                stage.fraction
            )

            is AutoSyncStage.Separating -> notifier.update(
                "Separating the vocal · ${(stage.fraction * 100).toInt()}%",
                stage.fraction
            )

            is AutoSyncStage.Aligning -> notifier.update(
                if (stage.total > 0) "Aligning lines ${stage.done}/${stage.total}" else "Aligning lines",
                if (stage.total > 0) stage.done.toFloat() / stage.total else null
            )

            AutoSyncStage.Preparing -> notifier.update("Preparing the audio…", null)
        }
    }
}
