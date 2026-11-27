package com.lrcstudio.app.ui.editor

import androidx.compose.runtime.Immutable
import com.lrcstudio.app.data.model.LrcLine
import com.lrcstudio.app.data.model.Song
import com.lrcstudio.app.data.model.WordTimestamp
import com.lrcstudio.app.data.repository.SettingsRepository
import com.lrcstudio.app.data.repository.SongRepository
import com.lrcstudio.app.domain.autosync.AutoSyncModel
import com.lrcstudio.app.domain.autosync.AutoSyncModelRole
import com.lrcstudio.app.domain.autosync.AutoSyncNotifier
import com.lrcstudio.app.domain.autosync.AutoSyncOutcome
import com.lrcstudio.app.domain.autosync.AutoSyncRequest
import com.lrcstudio.app.domain.autosync.AutoSyncRunner
import com.lrcstudio.app.domain.autosync.AutoSyncStage
import com.lrcstudio.app.domain.autosync.ModelStatus
import com.lrcstudio.app.domain.usecase.Punctuation
import com.lrcstudio.app.domain.usecase.SyncUseCase
import com.lrcstudio.app.ui.player.AudioPlayer
import com.lrcstudio.app.ui.player.PlaybackState
import com.lrcstudio.app.util.extractAudioMetadata
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import com.lrcstudio.app.data.model.VocalRole
import com.lrcstudio.app.domain.usecase.Syllabifier
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

@Immutable
data class EditorState(
    val song: Song? = null,
    val lyrics: List<LrcLine> = emptyList(),
    val currentLineIndex: Int = -1,
    val currentWordIndex: Int = -1,
    val selectedLineIndex: Int = 0,
    val wordCursorIndex: Int = -1,
    val wordSyncMode: Boolean = false,
    val isRecording: Boolean = false,
    val newLyricText: String = "",
    val editingLineIndex: Int = -1,
    val editingText: String = "",
    val showPlaybackOptions: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    /** Auto-sync sheet: open state, model statuses, progress and the last result. */
    val autoSync: AutoSyncUiState = AutoSyncUiState()
)

class EditorViewModel(
    private val songRepository: SongRepository,
    private val syncUseCase: SyncUseCase,
    val audioPlayer: AudioPlayer,
    private val autoSyncRunner: AutoSyncRunner? = null,
    private val settingsRepository: SettingsRepository? = null,
    /** Keeps a run visible (and the process alive) while the app is backgrounded. */
    private val autoSyncNotifier: AutoSyncNotifier? = null
) {
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var positionUpdateJob: Job? = null

    // The separated vocal of the open song, when a previous run cached it. The
    // player can then switch between the mix and the stem for A/B checking.
    private val _vocalStem = MutableStateFlow<String?>(null)
    val vocalStem: StateFlow<String?> = _vocalStem
    private val _playsVocalStem = MutableStateFlow(false)
    val playsVocalStem: StateFlow<Boolean> = _playsVocalStem

    private val undoStack = mutableListOf<List<LrcLine>>()
    private val redoStack = mutableListOf<List<LrcLine>>()
    private var nextUid = 0

    init {
        // The runner owns model downloads, so this only mirrors their status; a
        // download started here keeps going after the editor is closed.
        autoSyncRunner?.let { runner ->
            scope.launch {
                runner.modelStatus.collect { statuses ->
                    _state.value = _state.value.copy(
                        autoSync = _state.value.autoSync.copy(models = statuses)
                    )
                }
            }
        }
    }

    private fun pushUndo() = pushUndoSnapshot(_state.value.lyrics)

    private fun pushUndoSnapshot(before: List<LrcLine>) {
        undoStack.add(before)
        if (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
        _state.value = _state.value.copy(canUndo = true, canRedo = false)
    }

    fun undo() {
        val current = _state.value.lyrics
        val previous = undoStack.removeLastOrNull() ?: return
        redoStack.add(current)
        val changedIdx = changedLineIndex(current, previous)
        _state.value = _state.value.copy(lyrics = previous, selectedLineIndex = changedIdx)
        saveLyrics(previous)
        if (changedIdx >= 0) {
            val ts = nearestTimestamp(previous, changedIdx)
            audioPlayer.seekTo(ts)
        }
        _state.value = _state.value.copy(
            canUndo = undoStack.isNotEmpty(),
            canRedo = true
        )
    }

    fun redo() {
        val current = _state.value.lyrics
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.add(current)
        val changedIdx = changedLineIndex(current, next)
        _state.value = _state.value.copy(lyrics = next, selectedLineIndex = changedIdx)
        saveLyrics(next)
        if (changedIdx >= 0) {
            val ts = nearestTimestamp(next, changedIdx)
            audioPlayer.seekTo(ts)
        }
        _state.value = _state.value.copy(
            canUndo = true,
            canRedo = redoStack.isNotEmpty()
        )
    }

    private fun changedLineIndex(before: List<LrcLine>, after: List<LrcLine>): Int {
        val maxLen = maxOf(before.size, after.size)
        for (i in 0 until maxLen) {
            if (i >= before.size || i >= after.size || before[i] != after[i]) return i
        }
        return -1
    }

    private fun nearestTimestamp(lyrics: List<LrcLine>, at: Int): Long {
        if (at in lyrics.indices) {
            val ts = lyrics[at].timestamp
            if (ts > 0L) return ts
        }
        for (i in (at - 1) downTo 0) {
            val ts = lyrics[i].timestamp
            if (ts > 0L) return ts
        }
        for (i in at until lyrics.size) {
            val ts = lyrics[i].timestamp
            if (ts > 0L) return ts
        }
        return 0L
    }

    fun loadSong(songId: String) {
        val song = songRepository.getById(songId) ?: return
        undoStack.clear()
        redoStack.clear()
        nextUid = 0
        val lyrics = if (song.wordSyncEnabled) {
            song.lyrics.map { syncUseCase.splitLineIntoWords(it) }
        } else {
            song.lyrics
        }.map { it.copy(uid = nextUid++) }
        val firstLineWithWords = lyrics.indexOfFirst { it.words.isNotEmpty() }
        val firstWordIdx = if (firstLineWithWords >= 0 && song.wordSyncEnabled)
            skipPunctuationForward(lyrics[firstLineWithWords].words, 0).coerceAtLeast(0)
        else -1
        _state.value = _state.value.copy(
            song = song,
            lyrics = lyrics,
            wordSyncMode = song.wordSyncEnabled,
            wordCursorIndex = firstWordIdx,
            selectedLineIndex = firstLineWithWords.coerceAtLeast(0),
            canUndo = false,
            canRedo = false
        )
        _playsVocalStem.value = false
        _vocalStem.value = autoSyncRunner?.vocalStem(song.audioPath)
        if (song.audioPath.isNotEmpty()) {
            val playerState = audioPlayer.state.value
            if (playerState.audioPath != song.audioPath || playerState.state == PlaybackState.IDLE) {
                scope.launch(Dispatchers.Main) {
                    audioPlayer.load(song.audioPath)
                }
            }
        }
        startPositionUpdates()
    }

    private fun startPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = scope.launch {
            while (isActive) {
                delay(10)
                val playerState = audioPlayer.state.value
                val s = _state.value
                val index = syncUseCase.getCurrentLineIndex(
                    s.lyrics,
                    playerState.currentPosition
                )
                var wordIndex = -1
                if (index >= 0) {
                    val line = s.lyrics.getOrNull(index)
                    if (line != null) {
                        wordIndex = syncUseCase.getCurrentWordIndex(line, playerState.currentPosition)
                    }
                }
                val skipUntimed = s.wordSyncMode && index >= 0 && s.lyrics.getOrNull(index)
                    ?.let { it.words.isNotEmpty() && it.words.none { w -> w.startTime > 0L } } == true
                if (!skipUntimed && index != s.currentLineIndex) {
                    _state.value = _state.value.copy(
                        currentLineIndex = index,
                        currentWordIndex = wordIndex
                    )
                } else if (!skipUntimed && wordIndex != s.currentWordIndex) {
                    _state.value = _state.value.copy(currentWordIndex = wordIndex)
                }
            }
        }
    }

    fun selectLine(index: Int) {
        val lyrics = _state.value.lyrics
        if (index !in lyrics.indices) return
        val line = lyrics[index]
        // Land on the first real word, so the capture pill opens in its split state.
        val wordCursor = if (line.words.isNotEmpty()) {
            skipPunctuationForward(line.words, 0).coerceAtLeast(0)
        } else {
            -1
        }
        _state.value = _state.value.copy(
            selectedLineIndex = index,
            wordCursorIndex = wordCursor
        )
        val wordSyncMode = _state.value.wordSyncMode
        val ts = line.timestamp
        if (ts > 0L) {
            val hasWordTimestamps = line.words.any { it.startTime > 0L }
            if (!wordSyncMode || hasWordTimestamps) {
                audioPlayer.seekTo(ts)
            }
        }
    }

    fun playPause() {
        val playerState = audioPlayer.state.value
        when (playerState.state) {
            PlaybackState.PLAYING -> audioPlayer.pause()
            PlaybackState.FINISHED -> {
                audioPlayer.seekTo(0)
                audioPlayer.play()
            }
            PlaybackState.PAUSED, PlaybackState.IDLE -> audioPlayer.play()
        }
    }

    fun seekTo(positionMs: Long) {
        audioPlayer.seekTo(positionMs)
    }

    /**
     * Swaps playback between the full mix and the separated vocal of the open
     * song, keeping the position and the play/pause state. The stem only exists
     * when auto-sync separated this track before.
     */
    fun toggleVocalStem() {
        val song = _state.value.song ?: return
        val stem = _vocalStem.value ?: return
        if (song.audioPath.isEmpty()) return
        val playerState = audioPlayer.state.value
        val wasPlaying = playerState.state == PlaybackState.PLAYING
        val position = playerState.currentPosition
        val useStem = !_playsVocalStem.value
        _playsVocalStem.value = useStem
        audioPlayer.load(if (useStem) stem else song.audioPath)
        if (position > 0L) audioPlayer.seekTo(position)
        if (wasPlaying) audioPlayer.play()
    }

    fun toggleRecording() {
        _state.value = _state.value.copy(
            isRecording = !_state.value.isRecording
        )
    }

    fun captureTimestamp() {
        if (!_state.value.isRecording) return
        val text = _state.value.newLyricText
        if (text.isBlank()) return
        pushUndo()
        val position = audioPlayer.state.value.currentPosition
        val newLyrics = syncUseCase.addTimestamp(
            _state.value.lyrics, position, text
        )
        _state.value = _state.value.copy(
            lyrics = newLyrics, newLyricText = ""
        )
        saveLyrics(newLyrics)
    }

    fun addLineAtPosition(text: String) {
        if (text.isBlank()) return
        pushUndo()
        val position = audioPlayer.state.value.currentPosition
        val newLyrics = syncUseCase.addTimestamp(
            _state.value.lyrics, position, text
        )
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun updateNewLyricText(text: String) {
        _state.value = _state.value.copy(newLyricText = text)
    }

    fun startEditing(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        _state.value = _state.value.copy(
            editingLineIndex = lineIndex,
            editingText = lyrics[lineIndex].text
        )
    }

    fun updateEditingText(text: String) {
        _state.value = _state.value.copy(editingText = text)
    }

    /**
     * Removes the captured end of the line (the closing bracket) while every
     * word keeps its start, so it no longer needs a full line reset.
     */
    fun clearLineEnd(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        if (line.words.none { it.endTime > 0L }) return
        pushUndo()
        val words = line.words.map { if (it.endTime > 0L) it.copy(endTime = 0L) else it }
        val newLyrics = lyrics.toMutableList().apply {
            set(lineIndex, line.copy(words = words))
        }
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    /**
     * [lineIndex] is the card the text field belongs to; passing it keeps a stale
     * shared editing index from applying the text to the wrong line.
     */
    fun finishEditing(lineIndex: Int = -1) {
        val state = _state.value
        val idx = if (lineIndex in state.lyrics.indices) lineIndex else state.editingLineIndex
        val text = state.editingText.trim()
        val line = state.lyrics.getOrNull(idx)
        if (idx < 0 || line == null || text.isBlank() || text == line.text) {
            _state.value = _state.value.copy(editingLineIndex = -1, editingText = "")
            return
        }
        pushUndo()
        // A word-timed line keeps its timings: the old word times move onto the new
        // words in order and words that are new simply start untimed. Clearing the
        // line stays a deliberate gesture (swipe / the clear button). While the
        // line has no word markup the text is taken as is.
        val newLyrics = syncUseCase.retextLine(
            state.lyrics,
            idx,
            text,
            keepTiming = line.words.isNotEmpty()
        )
        _state.value = _state.value.copy(
            lyrics = newLyrics,
            editingLineIndex = -1,
            editingText = ""
        )
        saveLyrics(newLyrics)
    }

    fun deleteLine(lineIndex: Int) {
        pushUndo()
        val newLyrics = syncUseCase.removeLine(_state.value.lyrics, lineIndex)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun updateTimestamp(lineIndex: Int, newTimestamp: Long) {
        val newLyrics = syncUseCase.updateTimestamp(_state.value.lyrics, lineIndex, newTimestamp)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun shiftAllTimestamps(offsetMs: Long) {
        pushUndo()
        val newLyrics = syncUseCase.shiftAllTimestamps(_state.value.lyrics, offsetMs)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun clearAllTimestamps() {
        pushUndo()
        val newLyrics = syncUseCase.clearAllTimestamps(_state.value.lyrics)
        _state.value = _state.value.copy(lyrics = newLyrics, selectedLineIndex = 0)
        saveLyrics(newLyrics)
        audioPlayer.seekTo(0)
    }

    fun clearWordTimestamps(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        pushUndo()
        val newLyrics = lyrics.toMutableList()
        val cleared = syncUseCase.clearAllWordTimestamps(line)
        newLyrics[lineIndex] = syncUseCase.splitLineIntoWords(cleared)
        _state.value = _state.value.copy(lyrics = newLyrics, selectedLineIndex = lineIndex)
        saveLyrics(newLyrics)
        val ts = newLyrics.getOrNull(lineIndex)?.timestamp ?: 0L
        audioPlayer.seekTo(ts)
    }

    fun clearAllWordTimestamps() {
        pushUndo()
        val newLyrics = _state.value.lyrics.map { syncUseCase.splitLineIntoWords(syncUseCase.clearAllWordTimestamps(it)) }
        _state.value = _state.value.copy(lyrics = newLyrics, selectedLineIndex = 0)
        saveLyrics(newLyrics)
        audioPlayer.seekTo(0)
    }

    fun togglePlaybackOptions() {
        _state.value = _state.value.copy(
            showPlaybackOptions = !_state.value.showPlaybackOptions
        )
    }

    fun snapToCurrentPosition(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        pushUndo()
        val pos = audioPlayer.state.value.currentPosition
        updateTimestamp(lineIndex, pos)
        audioPlayer.seekTo(pos)
    }

    fun shiftSingleTimestamp(lineIndex: Int, offsetMs: Long) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        pushUndo()
        val old = lyrics[lineIndex].timestamp
        val newTs = (old + offsetMs).coerceAtLeast(0)
        updateTimestamp(lineIndex, newTs)
        audioPlayer.seekTo(newTs)
    }

    fun insertLineBefore(index: Int, text: String = "") {
        pushUndo()
        val uid = nextUid++
        val newLine = LrcLine(text = text, uid = uid)
        val newLyrics = (_state.value.lyrics.take(index) + newLine + _state.value.lyrics.drop(index))
            .mapIndexed { i, line -> line.copy(index = i) }
        _state.value = _state.value.copy(
            lyrics = newLyrics,
            editingLineIndex = index,
            editingText = text
        )
        saveLyrics(newLyrics)
    }

    fun insertLineAfter(index: Int, text: String = "") {
        pushUndo()
        val uid = nextUid++
        val insertAt = (index + 1).coerceAtMost(_state.value.lyrics.size)
        val newLine = LrcLine(text = text, uid = uid)
        val newLyrics = (_state.value.lyrics.take(insertAt) + newLine + _state.value.lyrics.drop(insertAt))
            .mapIndexed { i, line -> line.copy(index = i) }
        _state.value = _state.value.copy(
            lyrics = newLyrics,
            editingLineIndex = insertAt,
            editingText = text
        )
        saveLyrics(newLyrics)
    }

    fun setTimestamp(lineIndex: Int, timestampMs: Long) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        pushUndo()
        updateTimestamp(lineIndex, timestampMs)
    }

    fun clearTimestamp(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        pushUndo()
        updateTimestamp(lineIndex, 0L)
        _state.value = _state.value.copy(selectedLineIndex = lineIndex)
        audioPlayer.seekTo(0)
    }

    fun captureCurrentLineTimestamp() {
        pushUndo()
        val state = _state.value
        val pos = audioPlayer.state.value.currentPosition
        val lyrics = state.lyrics
        val idx = state.selectedLineIndex
        if (lyrics.isEmpty() || idx !in lyrics.indices) return
        val newLyrics = syncUseCase.updateTimestamp(lyrics, idx, pos)
        val next = (idx + 1).coerceAtMost(lyrics.size - 1)
        _state.value = _state.value.copy(
            lyrics = newLyrics,
            selectedLineIndex = next
        )
        saveLyrics(newLyrics)
    }

    /**
     * [title] and [artist] come from a source the file itself does not describe
     * (a YouTube video); they win over the tags found in the file.
     */
    fun importAudio(audioPath: String, title: String? = null, artist: String? = null) {
        val song = _state.value.song ?: return
        scope.launch(Dispatchers.IO) {
            val meta = extractAudioMetadata(audioPath)
            val updated = song.copy(
                audioPath = audioPath,
                title = title?.takeIf { it.isNotBlank() }
                    ?: meta.title.takeIf { it.isNotBlank() }
                    ?: song.title,
                artist = artist?.takeIf { it.isNotBlank() }
                    ?: meta.artist.takeIf { it.isNotBlank() }
                    ?: song.artist,
                album = if (meta.album.isNotBlank()) meta.album else song.album,
                composer = if (meta.composer.isNotBlank()) meta.composer else song.composer
            )
            songRepository.update(updated)
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(song = updated)
                audioPlayer.load(audioPath)
            }
        }
    }

    fun toggleWordSyncMode(skipPunctuation: Boolean = true) {
        val turningOn = !_state.value.wordSyncMode
        if (turningOn) {
            val lyrics = _state.value.lyrics
            val newLyrics = lyrics.map { syncUseCase.splitLineIntoWords(it, skipPunctuation) }
            val firstLineWithWords = newLyrics.indexOfFirst { it.words.isNotEmpty() }
            val firstWordIdx = if (firstLineWithWords >= 0)
                skipPunctuationForward(newLyrics[firstLineWithWords].words, 0).coerceAtLeast(0)
            else 0
            _state.value = _state.value.copy(
                lyrics = newLyrics,
                wordSyncMode = true,
                selectedLineIndex = firstLineWithWords.coerceAtLeast(0),
                wordCursorIndex = firstWordIdx
            )
            saveLyrics(newLyrics)
            saveWordSyncMode(true)
        } else {
            _state.value = _state.value.copy(
                wordSyncMode = false,
                wordCursorIndex = -1
            )
            saveWordSyncMode(false)
        }
    }

    /** Assigns the vocal agent of a single line (1, 2, 1000 for group); 0 clears it. */
    fun setLineAgent(lineIndex: Int, agent: Int) {
        val lyrics = _state.value.lyrics
        if (lineIndex !in lyrics.indices) return
        val normalized = agent.coerceAtLeast(0)
        if (lyrics[lineIndex].agent == normalized) return
        pushUndo()
        val newLyrics = lyrics.toMutableList()
        newLyrics[lineIndex] = newLyrics[lineIndex].copy(agent = normalized)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    private inline fun updateLine(index: Int, transform: (LrcLine) -> LrcLine) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(index) ?: return
        val updated = transform(line)
        if (updated == line) return
        pushUndo()
        val next = lyrics.toMutableList().apply { set(index, updated) }
        _state.value = _state.value.copy(lyrics = next)
        saveLyrics(next)
    }

    /**
     * The single BG action, with its scope taken from the word cursor: on the
     * first word (or on a line without words) the whole line is marked, from the
     * second word on only the words from the cursor to the end of the line.
     *
     * The whole-line form keeps word roles in sync with the line flag, because
     * `[bg: …]` ignores per-word roles and a line turned back into a normal one
     * would otherwise stay lit as background.
     */
    fun toggleBackgroundAtCursor(lineIndex: Int, wordIndex: Int) {
        val line = _state.value.lyrics.getOrNull(lineIndex) ?: return
        if (line.words.isEmpty() || wordIndex <= 0) {
            updateLine(lineIndex) { current ->
                val isBackground = !current.isBackground
                val role = if (isBackground) VocalRole.BACKGROUND else VocalRole.MAIN
                current.copy(
                    isBackground = isBackground,
                    words = current.words.map { word ->
                        if (word.role == role) word else word.copy(role = role)
                    }
                )
            }
            return
        }
        toggleWordsBackgroundFrom(lineIndex, wordIndex)
    }

    /**
     * Marks every word from [wordIndex] to the end of the line as a background
     * vocal, so that tail leaves the lead line and is drawn as the smaller
     * [bg: ...] block underneath with its own timing. When they are all already
     * background the range goes back to the lead.
     *
     * A whole-line `[bg: …]` line is turned back into a normal line first: that
     * form ignores per-word roles, so the range would otherwise be invisible.
     */
    private fun toggleWordsBackgroundFrom(lineIndex: Int, wordIndex: Int) {
        val line = _state.value.lyrics.getOrNull(lineIndex) ?: return
        if (wordIndex !in line.words.indices) return
        val tailIsBackground = line.words.drop(wordIndex).all { it.role != VocalRole.MAIN }
        val makeBackground = line.isBackground || !tailIsBackground
        updateLine(lineIndex) { current ->
            val words = current.words.mapIndexed { index, word ->
                val role = when {
                    index >= wordIndex && makeBackground -> VocalRole.BACKGROUND
                    index >= wordIndex -> VocalRole.MAIN
                    // The line flag is cleared below, so the words in front of the
                    // cursor need an explicit lead role instead of the implicit one.
                    current.isBackground -> VocalRole.MAIN
                    else -> word.role
                }
                if (role == word.role) word else word.copy(role = role)
            }
            current.copy(words = words, isBackground = false)
        }
    }

    /**
     * Syllable pieces are glued together, so "melt"+"ing" reads as "melting".
     * A chip the user is still typing in can be empty: it never adds a space.
     */
    private fun joinWordText(words: List<WordTimestamp>): String = buildString {
        var written = false
        words.forEach { word ->
            if (word.text.isEmpty()) return@forEach
            if (written && !word.joinsPrevious) append(' ')
            append(word.text)
            written = true
        }
    }

    private fun syllablePieces(word: WordTimestamp, limit: Long): List<WordTimestamp> {
        val pieces = Syllabifier.split(word.text)
        if (pieces.size < 2) return listOf(word)
        val start = word.startTime
        // An explicit end wins; otherwise spread up to the next timed word so the
        // syllables keep the original timing shape instead of losing it.
        val end = when {
            word.endTime > start -> word.endTime
            limit > start -> limit
            else -> 0L
        }
        val span = if (end > start) end - start else 0L
        // Punctuation is not sung, so it stays untimed: the word cursor skips it
        // and the export leaves it interpolated into the word in front of it.
        val spokenCount = pieces.count { !Punctuation.isStandalone(it) }
        var spokenIndex = 0
        return pieces.mapIndexed { index, text ->
            val joinsPrevious = index > 0 || word.joinsPrevious
            if (Punctuation.isStandalone(text)) {
                word.copy(
                    text = text,
                    startTime = 0L,
                    endTime = 0L,
                    joinsPrevious = joinsPrevious
                )
            } else {
                val position = spokenIndex++
                val pieceStart = when {
                    position == 0 -> start
                    span > 0L && spokenCount > 1 -> start + span * position / spokenCount
                    else -> 0L
                }
                val pieceEnd = if (position == spokenCount - 1 && span > 0L) end else 0L
                word.copy(
                    text = text,
                    startTime = pieceStart,
                    endTime = pieceEnd,
                    joinsPrevious = joinsPrevious
                )
            }
        }
    }

    /** Splits every word of every line into syllables. */
    fun splitAllWordsIntoSyllables() {
        if (_state.value.lyrics.none { it.words.isNotEmpty() }) return
        pushUndo()
        val lyrics = _state.value.lyrics
        val updated = lyrics.map { line ->
            if (line.words.isEmpty()) {
                line
            } else {
                val words = mutableListOf<WordTimestamp>()
                line.words.forEachIndexed { index, word ->
                    val nextStart = line.words.drop(index + 1)
                        .firstOrNull { it.startTime > word.startTime }?.startTime ?: 0L
                    words.addAll(syllablePieces(word, nextStart))
                }
                line.copy(words = words, text = joinWordText(words))
            }
        }
        _state.value = _state.value.copy(lyrics = updated)
        saveLyrics(updated)
    }

    /** Glues syllable pieces back into whole words, keeping the outer timing. */
    fun mergeSyllables() {
        if (_state.value.lyrics.none { line -> line.words.any { it.joinsPrevious } }) return
        pushUndo()
        val lyrics = _state.value.lyrics
        val updated = lyrics.map { line ->
            if (line.words.isEmpty()) {
                line
            } else {
                val merged = mutableListOf<WordTimestamp>()
                for (word in line.words) {
                    val last = merged.lastOrNull()
                    if (word.joinsPrevious && last != null) {
                        merged[merged.lastIndex] = last.copy(
                            text = last.text + word.text,
                            startTime = if (last.startTime > 0L) last.startTime else word.startTime,
                            endTime = maxOf(last.endTime, word.endTime)
                        )
                    } else {
                        merged.add(word)
                    }
                }
                line.copy(words = merged, text = joinWordText(merged))
            }
        }
        _state.value = _state.value.copy(lyrics = updated)
        saveLyrics(updated)
    }

    /** Splits a single word into syllables (long-press on it). */
    fun splitWordIntoSyllables(lineIndex: Int, wordIndex: Int) {
        val line = _state.value.lyrics.getOrNull(lineIndex) ?: return
        if (wordIndex !in line.words.indices) return
        val word = line.words[wordIndex]
        val nextStart = line.words.drop(wordIndex + 1)
            .firstOrNull { it.startTime > word.startTime }?.startTime ?: 0L
        val pieces = syllablePieces(word, nextStart)
        if (pieces.size < 2) return
        pushUndo()
        val current = _state.value
        val words = line.words.toMutableList().apply {
            removeAt(wordIndex)
            addAll(wordIndex, pieces)
        }
        val updated = current.lyrics.toMutableList().apply {
            set(lineIndex, line.copy(words = words, text = joinWordText(words)))
        }
        _state.value = current.copy(lyrics = updated, wordCursorIndex = wordIndex)
        saveLyrics(updated)
    }

    /**
     * Closes the last already-started word before the cursor at the playback
     * position. Used while sitting on the start of a new line, so the tail of the
     * previous line is trimmed live instead of after the fact.
     */
    fun endPreviousWordAtPosition() {
        val s = _state.value
        if (!s.wordSyncMode) return
        val position = audioPlayer.state.value.currentPosition
        if (position <= 0L) return

        var lineIdx = s.selectedLineIndex
        while (lineIdx >= 0) {
            val line = s.lyrics.getOrNull(lineIdx) ?: return
            var wordIdx = if (lineIdx == s.selectedLineIndex) {
                minOf(s.wordCursorIndex, line.words.size) - 1
            } else {
                line.words.lastIndex
            }
            while (wordIdx >= 0) {
                val word = line.words[wordIdx]
                if (word.startTime > 0L) {
                    if (position <= word.startTime) return
                    pushUndo()
                    val words = line.words.toMutableList().apply {
                        set(wordIdx, word.copy(endTime = position))
                    }
                    val newLyrics = s.lyrics.toMutableList().apply {
                        set(lineIdx, line.copy(words = words))
                    }
                    _state.value = _state.value.copy(lyrics = newLyrics)
                    saveLyrics(newLyrics)
                    return
                }
                wordIdx--
            }
            lineIdx--
        }
    }

    /**
     * Closes the last started word of [lineIndex] at the playback position. The
     * last line of a song has no following line to sit on, so it is closed from
     * its own first word instead.
     */
    fun endLineAtPosition(lineIndex: Int) {
        val s = _state.value
        val line = s.lyrics.getOrNull(lineIndex) ?: return
        val position = audioPlayer.state.value.currentPosition
        if (position <= 0L) return
        val wordIdx = line.words.indexOfLast { it.startTime > 0L }
        if (wordIdx < 0) return
        val word = line.words[wordIdx]
        if (position <= word.startTime) return
        pushUndo()
        val words = line.words.toMutableList().apply {
            set(wordIdx, word.copy(endTime = position))
        }
        val newLyrics = s.lyrics.toMutableList().apply {
            set(lineIndex, line.copy(words = words))
        }
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun captureWordTimestamp() {
        val s = _state.value
        if (!s.wordSyncMode) return
        val lineIdx = s.selectedLineIndex
        val line = s.lyrics.getOrNull(lineIdx) ?: return
        var cursorIdx = s.wordCursorIndex
        if (cursorIdx < 0 || cursorIdx >= line.words.size) return

        cursorIdx = skipPunctuationForward(line.words, cursorIdx)
        if (cursorIdx < 0) return

        pushUndo()
        val position = audioPlayer.state.value.currentPosition
        val currentWord = line.words[cursorIdx]
        val newWord = currentWord.copy(startTime = position)
        val newWords = line.words.toMutableList().apply { set(cursorIdx, newWord) }
        val newLineTimestamp = if (cursorIdx == 0) position else line.timestamp
        val newLyrics = s.lyrics.toMutableList()
        newLyrics[lineIdx] = line.copy(words = newWords, timestamp = newLineTimestamp)

        val nextIdx = skipPunctuationForward(newWords, cursorIdx + 1)
        if (nextIdx < 0) {
            val nextLineIdx = findNextLineWithWords(newLyrics, lineIdx)
            if (nextLineIdx >= 0) {
                val nextLine = newLyrics[nextLineIdx]
                val nextWordIdx = skipPunctuationForward(nextLine.words, 0)
                _state.value = _state.value.copy(
                    lyrics = newLyrics,
                    selectedLineIndex = nextLineIdx,
                    wordCursorIndex = nextWordIdx.coerceAtLeast(0)
                )
            } else {
                _state.value = _state.value.copy(
                    lyrics = newLyrics,
                    wordCursorIndex = cursorIdx
                )
            }
        } else {
            _state.value = _state.value.copy(
                lyrics = newLyrics,
                wordCursorIndex = nextIdx
            )
        }
        saveLyrics(newLyrics)
    }

    private fun skipPunctuationForward(words: List<WordTimestamp>, from: Int): Int {
        var i = from
        while (i < words.size) {
            if (!Punctuation.isStandalone(words[i].text)) return i
            i++
        }
        return -1
    }

    private fun findNextLineWithWords(lyrics: List<LrcLine>, fromIndex: Int): Int {
        for (i in (fromIndex + 1) until lyrics.size) {
            if (lyrics[i].words.isNotEmpty()) return i
        }
        return -1
    }

    fun seekToWord(lineIndex: Int, wordIndex: Int, beforeMs: Long = 1500L) {
        val line = _state.value.lyrics.getOrNull(lineIndex) ?: return
        val word = line.words.getOrNull(wordIndex) ?: return
        if (word.startTime > 0L) {
            val seekPos = (word.startTime - beforeMs).coerceAtLeast(0L)
            audioPlayer.seekTo(seekPos)
        }
    }

    fun setWordCursor(lineIndex: Int, wordIndex: Int) {
        val line = _state.value.lyrics.getOrNull(lineIndex) ?: return
        val idx = if (wordIndex in line.words.indices && !Punctuation.isStandalone(line.words[wordIndex].text))
            wordIndex
        else
            skipPunctuationForward(line.words, wordIndex).coerceAtLeast(0)
        _state.value = _state.value.copy(
            selectedLineIndex = lineIndex,
            wordCursorIndex = idx
        )
    }

    fun clearWordTimestamp(lineIndex: Int, wordIndex: Int) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        val word = line.words.getOrNull(wordIndex) ?: return
        pushUndo()
        val newWords = line.words.toMutableList()
        // The word's end belongs to the same mark: leaving it behind would keep
        // the line's closing bracket on a word that is no longer timed.
        newWords[wordIndex] = word.copy(startTime = 0L, endTime = 0L)
        val newLyrics = lyrics.toMutableList()
        newLyrics[lineIndex] = line.copy(words = newWords)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    /** Drops the timings of several words of one line as a single undo step. */
    fun clearWordTimings(lineIndex: Int, wordIndices: Set<Int>) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        val targets = wordIndices.filter { index ->
            val word = line.words.getOrNull(index)
            word != null && (word.startTime > 0L || word.endTime > 0L)
        }
        if (targets.isEmpty()) return
        pushUndo()
        val newWords = line.words.toMutableList()
        targets.forEach { index ->
            newWords[index] = newWords[index].copy(startTime = 0L, endTime = 0L)
        }
        val newLyrics = lyrics.toMutableList()
        newLyrics[lineIndex] = line.copy(words = newWords)
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun splitLineIntoWords(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        if (line.words.isNotEmpty()) return
        pushUndo()
        val updated = syncUseCase.splitLineIntoWords(line)
        val newLyrics = lyrics.toMutableList()
        newLyrics[lineIndex] = updated
        _state.value = _state.value.copy(
            lyrics = newLyrics,
            wordCursorIndex = 0,
            wordSyncMode = true
        )
        saveLyrics(newLyrics)
    }

    fun mergeWordsIntoLine(lineIndex: Int) {
        val lyrics = _state.value.lyrics
        val line = lyrics.getOrNull(lineIndex) ?: return
        pushUndo()
        val updated = syncUseCase.clearAllWordTimestamps(line)
        val newLyrics = lyrics.toMutableList()
        newLyrics[lineIndex] = updated
        _state.value = _state.value.copy(lyrics = newLyrics)
        saveLyrics(newLyrics)
    }

    fun release() {
        if (_state.value.autoSync.busy) autoSyncNotifier?.cancel()
        positionUpdateJob?.cancel()
        scope.cancel()
        audioPlayer.pause()
        // Never leave the rest of the app playing the cached vocal stem.
        if (_playsVocalStem.value) {
            _state.value.song?.let { song ->
                if (song.audioPath.isNotEmpty()) {
                    val position = audioPlayer.state.value.currentPosition
                    _playsVocalStem.value = false
                    audioPlayer.load(song.audioPath)
                    if (position > 0L) audioPlayer.seekTo(position)
                }
            }
        }
        val s = _state.value
        s.song?.let { song ->
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                songRepository.update(
                    song.copy(lyrics = s.lyrics)
                )
            }
        }
    }

    companion object {
        private const val MAX_UNDO = 100
    }

    private fun saveLyrics(lyrics: List<LrcLine>) {
        _state.value.song?.let { song ->
            val updated = song.copy(lyrics = lyrics)
            scope.launch(Dispatchers.IO) {
                songRepository.update(updated)
            }
            _state.value = _state.value.copy(song = updated)
        }
    }

    // ---- Auto-sync ---------------------------------------------------------

    private var autoSyncJob: Job? = null

    fun openAutoSync() {
        val runner = autoSyncRunner ?: return
        val settings = settingsRepository?.settings?.value
        _state.value = _state.value.copy(
            autoSync = _state.value.autoSync.copy(
                open = true,
                error = null,
                result = null,
                models = runner.modelStatus.value,
                alignmentModel = preferredAlignmentModel(),
                separateVocals = settings?.autoSyncSeparateVocals ?: true,
                splitSyllables = settings?.autoSyncSyllables ?: true
            )
        )
    }

    /**
     * The saved checkpoint when it is installed, otherwise any installed one so
     * an update that defaults to the English post-train never blocks a user who
     * only has the multilingual model downloaded.
     */
    private fun preferredAlignmentModel(): AutoSyncModel {
        val saved = AutoSyncModel.byId(settingsRepository?.settings?.value?.autoSyncAlignmentModel)
            ?: AutoSyncModel.defaultAlignment
        val statuses = autoSyncRunner?.modelStatus?.value.orEmpty()
        if (statuses[saved] is ModelStatus.Ready) return saved
        return AutoSyncModel.alignmentModels.firstOrNull { statuses[it] is ModelStatus.Ready } ?: saved
    }

    fun setAutoSyncAlignmentModel(model: AutoSyncModel) {
        if (model.role != AutoSyncModelRole.ALIGNMENT) return
        settingsRepository?.setAutoSyncAlignmentModel(model.id)
        _state.value = _state.value.copy(
            autoSync = _state.value.autoSync.copy(alignmentModel = model, error = null)
        )
    }

    fun closeAutoSync() {
        _state.value = _state.value.copy(autoSync = _state.value.autoSync.copy(open = false))
    }

    fun setAutoSyncSeparateVocals(enabled: Boolean) {
        settingsRepository?.setAutoSyncSeparateVocals(enabled)
        _state.value = _state.value.copy(autoSync = _state.value.autoSync.copy(separateVocals = enabled))
    }

    fun setAutoSyncSyllables(enabled: Boolean) {
        settingsRepository?.setAutoSyncSyllables(enabled)
        _state.value = _state.value.copy(autoSync = _state.value.autoSync.copy(splitSyllables = enabled))
    }

    fun downloadAutoSyncModel(model: AutoSyncModel) {
        val runner = autoSyncRunner ?: return
        // Runs in the runner's own scope, so it survives leaving the editor.
        runner.startDownload(model)
    }

    fun deleteAutoSyncModel(model: AutoSyncModel) {
        val runner = autoSyncRunner ?: return
        runner.delete(model)
        updateModelStatus(model, runner.status(model))
    }

    private fun updateModelStatus(model: AutoSyncModel, status: ModelStatus) {
        _state.value = _state.value.copy(
            autoSync = _state.value.autoSync.copy(
                models = _state.value.autoSync.models + (model to status)
            )
        )
    }

    /** Starts the default workflow: decode, separate the vocals, align, apply. */
    fun startAutoSync() {
        val runner = autoSyncRunner ?: return
        val state = _state.value
        val song = state.song ?: return
        if (state.autoSync.busy) return
        if (song.audioPath.isEmpty()) {
            _state.value = _state.value.copy(
                autoSync = state.autoSync.copy(error = "Add audio to this song first")
            )
            return
        }
        if (runner.status(state.autoSync.alignmentModel) !is ModelStatus.Ready) {
            _state.value = _state.value.copy(
                autoSync = state.autoSync.copy(
                    error = "Download the \"${state.autoSync.alignmentModel.title}\" model first"
                )
            )
            return
        }
        val separate = state.autoSync.separateVocals &&
            runner.status(AutoSyncModel.SEPARATION) is ModelStatus.Ready
        val request = AutoSyncRequest(
            audioPath = song.audioPath,
            lines = state.lyrics,
            separateVocals = separate,
            splitSyllables = state.autoSync.splitSyllables,
            alignmentModel = state.autoSync.alignmentModel
        )
        val before = state.lyrics
        _state.value = _state.value.copy(
            autoSync = state.autoSync.copy(
                busy = true,
                stage = AutoSyncStage.Preparing,
                result = null,
                error = null
            )
        )
        autoSyncNotifier?.start("Preparing the audio…")
        autoSyncJob = scope.launch {
            val outcome = try {
                withContext(Dispatchers.Default) {
                    runner.run(request) { stage ->
                        _state.value = _state.value.copy(
                            autoSync = _state.value.autoSync.copy(stage = stage)
                        )
                        notifyStage(stage)
                    }
                }
            } catch (cancel: CancellationException) {
                autoSyncNotifier?.cancel()
                _state.value = _state.value.copy(
                    autoSync = _state.value.autoSync.copy(
                        busy = false,
                        stage = null,
                        error = "Cancelled"
                    )
                )
                return@launch
            } catch (error: Throwable) {
                // OutOfMemoryError is an Error, not an Exception: without this the
                // process dies instead of showing the sheet's error row.
                AutoSyncOutcome(
                    lyrics = emptyList(),
                    alignedLines = 0,
                    skippedLines = 0,
                    missingWords = 0,
                    seconds = 0.0,
                    separatedVocals = false,
                    error = error.message ?: "Auto-sync failed"
                )
            }
            if (outcome.error != null) {
                autoSyncNotifier?.finish("Auto-sync failed", outcome.error)
                _state.value = _state.value.copy(
                    autoSync = _state.value.autoSync.copy(
                        busy = false,
                        stage = null,
                        error = outcome.error
                    )
                )
                return@launch
            }
            if (outcome.lyrics.isEmpty()) {
                autoSyncNotifier?.cancel()
                _state.value = _state.value.copy(
                    autoSync = _state.value.autoSync.copy(
                        busy = false,
                        stage = null,
                        error = "Nothing to apply"
                    )
                )
                return@launch
            }
            autoSyncNotifier?.finish(
                "Auto-sync finished",
                "${outcome.alignedLines} lines placed · ${outcome.seconds.toInt()} s"
            )
            pushUndoSnapshot(before)
            _vocalStem.value = autoSyncRunner?.vocalStem(song.audioPath)
            _state.value = _state.value.copy(
                lyrics = outcome.lyrics,
                wordSyncMode = true,
                autoSync = _state.value.autoSync.copy(
                    busy = false,
                    stage = null,
                    result = outcome
                )
            )
            saveLyrics(outcome.lyrics)
            saveWordSyncMode(true)
        }
    }

    /** Mirrors the pipeline stage into the ongoing notification. */
    private fun notifyStage(stage: AutoSyncStage) {
        val notifier = autoSyncNotifier ?: return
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

    fun cancelAutoSync() {
        autoSyncNotifier?.cancel()
        autoSyncJob?.cancel()
        autoSyncJob = null
        _state.value = _state.value.copy(
            autoSync = _state.value.autoSync.copy(busy = false, stage = null, error = "Cancelled")
        )
    }

    /** Reverts the run as one step and closes the sheet. */
    fun revertAutoSync() {
        undo()
        _state.value = _state.value.copy(autoSync = AutoSyncUiState())
    }

    fun dismissAutoSyncResult() {
        _state.value = _state.value.copy(
            autoSync = _state.value.autoSync.copy(result = null, open = false)
        )
    }

    fun dismissAutoSyncError() {
        _state.value = _state.value.copy(autoSync = _state.value.autoSync.copy(error = null))
    }

    private fun saveWordSyncMode(enabled: Boolean) {
        _state.value.song?.let { song ->
            val updated = song.copy(wordSyncEnabled = enabled)
            scope.launch(Dispatchers.IO) {
                songRepository.update(updated)
            }
            _state.value = _state.value.copy(song = updated)
        }
    }
}
