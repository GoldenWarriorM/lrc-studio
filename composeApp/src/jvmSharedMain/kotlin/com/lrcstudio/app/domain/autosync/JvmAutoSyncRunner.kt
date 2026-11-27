package com.lrcstudio.app.domain.autosync

import com.lrcstudio.app.data.model.LrcLine
import com.lrcstudio.app.data.model.WordTimestamp
import com.lrcstudio.app.domain.usecase.Punctuation
import com.lrcstudio.app.domain.usecase.Syllabifier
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
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

actual fun createAutoSyncRunner(storageDir: String): AutoSyncRunner = JvmAutoSyncRunner(storageDir)

/**
 * Auto-sync on the JVM (Android and desktop): downloads the models into
 * `models/` under the app storage, decodes the track, separates the vocals and
 * runs the aligner line by line.
 *
 * Alignment checkpoints live in `models/alignment/<model id>/` so the English
 * post-train and the multilingual one can be installed side by side and chosen
 * per song; separation has a single model.
 */
private class JvmAutoSyncRunner(private val storageDir: String) : AutoSyncRunner {

    private val modelsDir = File(storageDir, "models")
    private val alignmentsDir = File(modelsDir, "alignment")
    private val separatorFile = File(File(modelsDir, "separator"), "Kim_Vocal_2.onnx")

    // Separated vocals are kept by track, not by model: a second run on the same
    // file (or a re-run after an edit to the base timing) reuses the stem instead
    // of spending minutes in the separator again.
    private val vocalCacheDir = File(File(storageDir, "cache"), "vocals")
    private val failures = mutableMapOf<AutoSyncModel, String>()

    // Downloads outlive the screen that started them: the runner is created once
    // in App and keeps its own scope, so switching to the library no longer
    // cancels a model that is still downloading.
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadJobs = mutableMapOf<AutoSyncModel, Job>()
    private val lock = Any()
    private val _modelStatus = MutableStateFlow(
        AutoSyncModel.entries.associateWith { computeStatus(it) }
    )
    override val modelStatus: StateFlow<Map<AutoSyncModel, ModelStatus>> = _modelStatus.asStateFlow()

    init {
        migrateLegacyAlignment()
        _modelStatus.value = AutoSyncModel.entries.associateWith { computeStatus(it) }
    }

    private fun alignmentDir(model: AutoSyncModel) = File(alignmentsDir, model.id)
    private fun alignmentGraph(model: AutoSyncModel) = File(alignmentDir(model), "model.onnx")
    private fun alignmentDict(model: AutoSyncModel) = File(alignmentDir(model), "dict.txt")

    /**
     * Before checkpoints were selectable the multilingual model lived directly in
     * `models/alignment/`; move those files into their per-model folder so an
     * already-downloaded model keeps working after the update.
     */
    private fun migrateLegacyAlignment() {
        val legacyGraph = File(alignmentsDir, "model.onnx")
        if (!legacyGraph.isFile) return
        val target = AutoSyncModel.ALIGNMENT_MULTILINGUAL
        val destination = alignmentDir(target)
        if (alignmentGraph(target).isFile) return
        destination.mkdirs()
        listOf("model.onnx" to alignmentGraph(target), "ds_cmudict-07b.txt" to alignmentDict(target))
            .forEach { (name, to) ->
                val from = File(alignmentsDir, name)
                if (from.isFile) {
                    if (!from.renameTo(to)) from.copyTo(to, overwrite = true)
                }
            }
        legacyGraph.delete()
        File(alignmentsDir, "ds_cmudict-07b.txt").delete()
        File(alignmentsDir, "vocab.json").delete()
        File(alignmentsDir, "config.json").delete()
    }

    override fun status(model: AutoSyncModel): ModelStatus = computeStatus(model)

    private fun computeStatus(model: AutoSyncModel): ModelStatus {
        failures[model]?.let { return ModelStatus.Failed(it) }
        return when (model.role) {
            AutoSyncModelRole.ALIGNMENT -> {
                val graph = alignmentGraph(model)
                val dictionary = alignmentDict(model)
                if (graph.isFile && graph.length() > 0 && dictionary.isFile && dictionary.length() > 0) {
                    ModelStatus.Ready(graph.length() + dictionary.length())
                } else {
                    ModelStatus.Missing
                }
            }

            AutoSyncModelRole.SEPARATION -> {
                if (separatorFile.isFile && separatorFile.length() > 0) {
                    ModelStatus.Ready(separatorFile.length())
                } else {
                    ModelStatus.Missing
                }
            }
        }
    }

    override fun startDownload(model: AutoSyncModel) {
        synchronized(lock) {
            if (downloadJobs[model]?.isActive == true) return
            failures.remove(model)
            publish(model, ModelStatus.Downloading(0f))
            downloadJobs[model] = downloadScope.launch {
                try {
                    downloadNow(model) { fraction -> publish(model, ModelStatus.Downloading(fraction)) }
                    publish(model, computeStatus(model))
                } catch (cancelled: CancellationException) {
                    publish(model, computeStatus(model))
                    throw cancelled
                } catch (error: Exception) {
                    failures[model] = error.message ?: "download failed"
                    publish(model, ModelStatus.Failed(failures.getValue(model)))
                } finally {
                    synchronized(lock) { downloadJobs.remove(model) }
                }
            }
        }
    }

    private suspend fun downloadNow(model: AutoSyncModel, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        when (model) {
            AutoSyncModel.ALIGNMENT_EN -> downloadEnglishAlignment(model, onProgress)
            AutoSyncModel.ALIGNMENT_MULTILINGUAL -> downloadMultilingualAlignment(model, onProgress)
            AutoSyncModel.SEPARATION -> {
                separatorFile.parentFile?.mkdirs()
                downloadToFile(SEPARATOR_URL, separatorFile, onProgress)
            }
        }
    }

    private fun publish(model: AutoSyncModel, status: ModelStatus) {
        _modelStatus.update { it + (model to status) }
    }

    override fun delete(model: AutoSyncModel) {
        synchronized(lock) {
            downloadJobs.remove(model)?.cancel()
            failures.remove(model)
        }
        when (model.role) {
            AutoSyncModelRole.ALIGNMENT -> {
                alignmentDir(model).deleteRecursively()
                File(modelsDir, "hubertfa.zip.part").delete()
            }

            AutoSyncModelRole.SEPARATION -> {
                separatorFile.delete()
                File(separatorFile.parentFile, "${separatorFile.name}.part").delete()
                separatorFile.parentFile?.delete()
            }
        }
        publish(model, computeStatus(model))
    }

    override fun isAudioSupported(path: String): Boolean = isAudioPathSupported(path)

    override fun vocalStem(audioPath: String): String? {
        val stem = File(vocalCacheDir, "${vocalCacheKey(audioPath)}.wav")
        return if (stem.isFile && stem.length() > WAV_HEADER_BYTES) stem.absolutePath else null
    }

    override fun vocalCacheBytes(): Long =
        vocalCacheDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    override fun clearVocalCache(): Long {
        val freed = vocalCacheBytes()
        vocalCacheDir.listFiles()?.forEach { it.delete() }
        vocalCacheDir.delete()
        return freed
    }

    /**
     * One stem per track *version*: the audio path, size and modification time
     * are hashed, so replacing a file with another one of the same name never
     * serves the old vocal. The version prefix invalidates stems if the cached
     * format ever changes.
     */
    private fun vocalCacheKey(audioPath: String): String {
        val file = File(audioPath.removePrefix("file://"))
        val identity = "$VOCAL_CACHE_VERSION|${file.absolutePath}|${file.length()}|${file.lastModified()}"
        val digest = MessageDigest.getInstance("SHA-1").digest(identity.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    /** Writes the stem next to the other cached ones; a failure just means no cache. */
    private fun cacheVocalStem(audioPath: String, stem: FloatArray) {
        val target = File(vocalCacheDir, "${vocalCacheKey(audioPath)}.wav")
        val temporary = File(vocalCacheDir, "${target.name}.part")
        try {
            vocalCacheDir.mkdirs()
            FileOutputStream(temporary).use { output -> writeMonoWav(output, stem) }
            moveIntoPlace(temporary, target)
        } catch (_: Exception) {
            temporary.delete()
            target.delete()
        }
    }

    /** 16-bit mono WAV at 44.1 kHz: what the separator produced, readable by both players. */
    private fun writeMonoWav(output: OutputStream, samples: FloatArray) {
        val dataBytes = samples.size * 2
        val header = ByteBuffer.allocate(WAV_HEADER_BYTES.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(PhonemeDecoder.SAMPLE_RATE)
        header.putInt(PhonemeDecoder.SAMPLE_RATE * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes)
        output.write(header.array())

        val buffer = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) {
            if (buffer.remaining() < 2) {
                output.write(buffer.array(), 0, buffer.position())
                buffer.clear()
            }
            buffer.putShort((sample.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        if (buffer.position() > 0) output.write(buffer.array(), 0, buffer.position())
    }

    override suspend fun run(request: AutoSyncRequest, onStage: (AutoSyncStage) -> Unit): AutoSyncOutcome =
        withContext(Dispatchers.Default) {
            val started = System.currentTimeMillis()
            val alignment = request.alignmentModel
            if (alignment.role != AutoSyncModelRole.ALIGNMENT) {
                return@withContext emptyOutcome("That is not an alignment model")
            }
            if (status(alignment) !is ModelStatus.Ready) {
                return@withContext emptyOutcome("Download the \"${alignment.title}\" model first")
            }
            onStage(AutoSyncStage.Decoding(0f))
            val separated = request.separateVocals && status(AutoSyncModel.SEPARATION) is ModelStatus.Ready
            // Both helpers keep the decoded stereo track local: a four-minute
            // track is ~85 MB of floats, and it has to be collectable before the
            // aligner starts on a phone-sized heap.
            val source = try {
                if (separated) {
                    onStage(AutoSyncStage.Separating(0f))
                    buildSeparatedSource(request.audioPath) { fraction ->
                        onStage(AutoSyncStage.Separating(fraction))
                    }
                } else {
                    buildMixSource(request.audioPath)
                }
            } catch (outOfMemory: OutOfMemoryError) {
                return@withContext emptyOutcome(
                    "Not enough memory to process this track. Try a shorter file, or close other apps and run it again"
                )
            } ?: return@withContext emptyOutcome("Could not decode the audio in this file")
            onStage(AutoSyncStage.Decoding(1f))

            // Every checkpoint shares the same 144-class phone vocabulary, so it is
            // part of the app instead of the (graph + dictionary) download.
            val vocab = HubertVocab.phones
            val dictionary = runCatching {
                Cmudict.parse(alignmentDict(alignment).readText(Charsets.UTF_8))
            }.getOrElse { error -> return@withContext emptyOutcome("dictionary: ${error.message}") }

            val durationMs = source.size.toLong() * 1000L / PhonemeDecoder.SAMPLE_RATE
            val alignLines = request.lines
                .filter { it.timestamp > 0L && it.text.isNotBlank() }
                .map { AutoSyncLine(it.timestamp, it.text) }
            if (alignLines.isEmpty()) {
                return@withContext emptyOutcome("This project has no timed lines")
            }
            onStage(AutoSyncStage.Aligning(0, alignLines.size))

            val session = AlignmentOnnxSession(alignmentGraph(alignment).absolutePath)
            val results = try {
                AutoSyncEngine(session, dictionary, vocab).align(alignLines, durationMs, onLine = { done, total ->
                    onStage(AutoSyncStage.Aligning(done, total))
                }) { startMs, endMs ->
                    val from = (startMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(0, source.size)
                    val to = (endMs / 1000.0 * PhonemeDecoder.SAMPLE_RATE).toInt().coerceIn(from, source.size)
                    source.copyOfRange(from, to)
                }
            } finally {
                session.close()
            }

            val byStart = results.associateBy { it.line.startMs }
            var aligned = 0
            var skipped = 0
            var missingWords = 0
            val lyrics = request.lines.map { line ->
                val result = byStart[line.timestamp]
                if (result == null || !result.aligned) {
                    if (line.timestamp > 0L) skipped++
                    return@map line
                }
                aligned++
                missingWords += result.missing.size
                val words = wordsFor(line, result, request.splitSyllables)
                line.copy(words = words, text = joinWordText(words))
            }

            onStage(AutoSyncStage.Aligning(alignLines.size, alignLines.size))
            AutoSyncOutcome(
                lyrics = lyrics,
                alignedLines = aligned,
                skippedLines = skipped,
                missingWords = missingWords,
                seconds = (System.currentTimeMillis() - started) / 1000.0,
                separatedVocals = separated
            )
        }

    override fun close() {
        downloadScope.cancel()
    }

    private fun buildSeparatedSource(path: String, onProgress: (Float) -> Unit): FloatArray? {
        vocalStem(path)?.let { cached ->
            val pcm = decodeAudioFile(cached)
            if (pcm != null) {
                onProgress(1f)
                return pcm.left
            }
            // A truncated stem is worse than none: drop it and separate again.
            File(cached).delete()
        }
        val pcm = decodeAudioFile(path) ?: return null
        val separator = MdxVocalSeparator(separatorFile.absolutePath)
        val stem = try {
            separator.separateMono(pcm.left, pcm.right, onProgress)
        } finally {
            separator.close()
        }
        cacheVocalStem(path, stem)
        return stem
    }

    private fun buildMixSource(path: String): FloatArray? {
        val pcm = decodeAudioFile(path) ?: return null
        return FloatArray(pcm.left.size) { (pcm.left[it] + pcm.right[it]) * 0.5f }
    }

    private fun wordsFor(
        line: LrcLine,
        result: AutoSyncLineResult,
        splitSyllables: Boolean
    ): List<WordTimestamp> {
        val tokens = line.text.split(WHITESPACE).filter { it.isNotEmpty() }
        val words = mutableListOf<WordTimestamp>()
        var cursor = 0
        for (token in tokens) {
            val timed = result.words.getOrNull(cursor)?.takeIf { it.text == token }
            if (timed != null) cursor++
            val word = if (timed == null) {
                WordTimestamp(startTime = 0L, text = token)
            } else {
                WordTimestamp(startTime = timed.startMs, endTime = timed.endMs, text = token)
            }
            if (splitSyllables) words += splitIntoSyllables(word) else words += word
        }
        return words
    }

    /** Distributes a word's span over its syllables; punctuation stays untimed. */
    private fun splitIntoSyllables(word: WordTimestamp): List<WordTimestamp> {
        val pieces = Syllabifier.split(word.text)
        if (pieces.size < 2) return listOf(word)
        val spoken = pieces.count { !Punctuation.isStandalone(it) }
        val span = if (word.endTime > word.startTime) word.endTime - word.startTime else 0L
        var spokenIndex = 0
        return pieces.mapIndexed { index, text ->
            val joinsPrevious = index > 0
            if (Punctuation.isStandalone(text)) {
                WordTimestamp(text = text, joinsPrevious = joinsPrevious)
            } else {
                val position = spokenIndex++
                val start = when {
                    word.startTime <= 0L -> 0L
                    span <= 0L || spoken <= 1 -> word.startTime
                    else -> word.startTime + span * position / spoken
                }
                val end = if (position == spoken - 1) word.endTime else 0L
                WordTimestamp(startTime = start, endTime = if (end > start) end else 0L, text = text, joinsPrevious = joinsPrevious)
            }
        }
    }

    private fun joinWordText(words: List<WordTimestamp>): String = buildString {
        words.forEachIndexed { index, word ->
            if (index > 0 && !word.joinsPrevious) append(' ')
            append(word.text)
        }
    }

    private fun emptyOutcome(error: String?) = AutoSyncOutcome(
        lyrics = emptyList(),
        alignedLines = 0,
        skippedLines = 0,
        missingWords = 0,
        seconds = 0.0,
        separatedVocals = false,
        error = error
    )

    /** The English post-train is served as a bare graph plus the cmudict copy. */
    private fun downloadEnglishAlignment(model: AutoSyncModel, onProgress: (Float) -> Unit) {
        val dir = alignmentDir(model).apply { mkdirs() }
        val graphTemporary = File(dir, "model.onnx.part")
        downloadToFile(ENGLISH_GRAPH_URL, graphTemporary, { fraction -> onProgress(fraction * 0.97f) })
        val dictionary = File(dir, "dict.txt.part")
        downloadToFile(ENGLISH_DICTIONARY_URL, dictionary, { fraction -> onProgress(0.97f + fraction * 0.03f) })
        moveIntoPlace(graphTemporary, alignmentGraph(model))
        moveIntoPlace(dictionary, alignmentDict(model))
        onProgress(1f)
    }

    /** The multilingual checkpoint ships as a zip with the graph and the dictionary. */
    private fun downloadMultilingualAlignment(model: AutoSyncModel, onProgress: (Float) -> Unit) {
        val dir = alignmentDir(model).apply { mkdirs() }
        val zip = File(modelsDir, "hubertfa.zip.part")
        modelsDir.mkdirs()
        downloadToFile(MULTILINGUAL_ZIP_URL, zip, { fraction -> onProgress(fraction * 0.6f) })
        var written = 0L
        val total = zip.length().coerceAtLeast(1L)
        ZipInputStream(BufferedInputStream(zip.inputStream())).use { stream ->
            var entry = stream.nextEntry
            while (entry != null) {
                val name = entry.name.substringAfterLast('/')
                val target = when (name) {
                    "model.onnx" -> alignmentGraph(model)
                    "ds_cmudict-07b.txt" -> alignmentDict(model)
                    else -> null
                }
                if (target != null && !entry.isDirectory) {
                    val temporary = File(target.parentFile, "${target.name}.part")
                    FileOutputStream(temporary).use { output ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            written += read
                            onProgress(0.6f + 0.4f * (written.toFloat() / (total * 2)).coerceIn(0f, 1f))
                        }
                    }
                    moveIntoPlace(temporary, target)
                }
                stream.closeEntry()
                entry = stream.nextEntry
            }
        }
        zip.delete()
        if (!alignmentGraph(model).isFile || !alignmentDict(model).isFile) {
            throw IllegalStateException("The model archive does not contain the expected files")
        }
        onProgress(1f)
    }

    private fun moveIntoPlace(from: File, to: File) {
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }

    private fun downloadToFile(url: String, target: File, onProgress: (Float) -> Unit) {
        target.parentFile?.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.part")
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LRC-Studio")
        }
        try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode}")
            }
            val total = connection.contentLengthLong
            var copied = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            if (temporary.length() == 0L) throw IllegalStateException("Empty response")
            moveIntoPlace(temporary, target)
            onProgress(1f)
        } finally {
            connection.disconnect()
            if (temporary.exists()) temporary.delete()
        }
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        const val VOCAL_CACHE_VERSION = "v1"
        const val WAV_HEADER_BYTES = 44L
        const val MULTILINGUAL_ZIP_URL =
            "https://github.com/wolfgitpr/HubertFA/releases/download/v0.0.7/1218_hfa_model_new_dict.zip"
        const val ENGLISH_GRAPH_URL =
            "https://models.composer.dacubeking.com/hubertfa_pt_fullh_s12000_fp32_webgpu_v2.onnx"
        const val ENGLISH_DICTIONARY_URL =
            "https://models.composer.dacubeking.com/hubertfa_v007_cmudict.txt"
        const val SEPARATOR_URL =
            "https://huggingface.co/aaatmy/uvr-mdx-net-onnx/resolve/main/Kim_Vocal_2.onnx"
    }
}
