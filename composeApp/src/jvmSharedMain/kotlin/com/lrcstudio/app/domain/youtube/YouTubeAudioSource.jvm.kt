package com.lrcstudio.app.domain.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeService
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.utils.JavaScript
import org.schabi.newpipe.extractor.utils.JavaScriptInterpreter
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

actual fun createYouTubeAudioSource(storageDir: String): YouTubeAudioSource =
    NewPipeYouTubeSource(storageDir)

/**
 * YouTube audio on the JVM (Android and desktop).
 *
 * NewPipeExtractor resolves the stream URL; Rhino runs the player script YouTube
 * uses to sign it. Both are pure JVM libraries, so the phone and the desktop
 * share this one implementation. A downloaded track is cached per video id and
 * reused forever, which also means auto-sync runs on a plain local file.
 */
private class NewPipeYouTubeSource(private val storageDir: String) : YouTubeAudioSource {

    private val cacheDir = File(File(storageDir, "cache"), "youtube")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _state = MutableStateFlow<YouTubeAudioState>(YouTubeAudioState.Idle)
    override val state: StateFlow<YouTubeAudioState> = _state.asStateFlow()

    init {
        // Both calls are process-wide and idempotent, so creating the source
        // twice (Android activity recreation) is harmless.
        runCatching {
            JavaScript.setExternalJavaScriptInterpreter(RhinoInterpreter)
            NewPipe.init(HttpDownloader(), Localization("en", "GB"))
        }
    }

    override fun download(url: String) {
        val videoId = youtubeVideoId(url)
        if (videoId == null) {
            _state.value = YouTubeAudioState.Failed("That does not look like a YouTube link")
            return
        }
        job?.cancel()
        job = scope.launch {
            try {
                val cached = cachedTrack(videoId)
                if (cached != null) {
                    _state.value = YouTubeAudioState.Ready(cached)
                    return@launch
                }
                _state.value = YouTubeAudioState.Resolving
                val resolved = resolve(videoId)
                _state.value = YouTubeAudioState.Downloading(resolved.title, 0f)
                val directory = File(cacheDir, videoId).apply { mkdirs() }
                val audioFile = File(directory, "audio.${resolved.extension}")
                val temporary = downloadStream(resolved.streamUrl) { fraction ->
                    _state.value = YouTubeAudioState.Downloading(resolved.title, fraction)
                }
                if (temporary.length() == 0L) throw IllegalStateException("Empty audio stream")
                if (!temporary.renameTo(audioFile)) {
                    temporary.copyTo(audioFile, overwrite = true)
                    temporary.delete()
                }
                val track = YouTubeTrack(
                    videoId = videoId,
                    title = resolved.title,
                    artist = resolved.artist,
                    durationMs = resolved.durationMs,
                    path = audioFile.absolutePath
                )
                writeMeta(directory, track, resolved.extension)
                _state.value = YouTubeAudioState.Ready(track)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _state.value = YouTubeAudioState.Failed(
                    error.message?.takeIf { it.isNotBlank() } ?: "Could not download this video"
                )
            }
        }
    }

    override fun cancel() {
        job?.cancel()
        job = null
        _state.value = YouTubeAudioState.Idle
    }

    override fun reset() {
        _state.value = YouTubeAudioState.Idle
    }

    override fun cachedTracks(): List<YouTubeTrack> = cacheDir.listFiles()
        ?.filter { it.isDirectory }
        ?.mapNotNull { cachedTrack(it.name) }
        ?.sortedBy { it.title.lowercase() }
        ?: emptyList()

    override fun cachedBytes(): Long = cacheDir.walkTopDown()
        .filter { it.isFile }
        .sumOf { it.length() }

    override fun clearCache(): Long {
        val freed = cachedBytes()
        cacheDir.deleteRecursively()
        return freed
    }

    override fun close() {
        scope.cancel()
    }

    private fun cachedTrack(videoId: String): YouTubeTrack? {
        val directory = File(cacheDir, videoId)
        val metaFile = File(directory, META_FILE)
        if (!metaFile.isFile) return null
        val meta = runCatching { json.decodeFromString<CachedMeta>(metaFile.readText()) }.getOrNull()
            ?: return null
        val audio = File(directory, meta.file)
        if (!audio.isFile || audio.length() == 0L) return null
        return YouTubeTrack(
            videoId = meta.videoId,
            title = meta.title,
            artist = meta.artist,
            durationMs = meta.durationMs,
            path = audio.absolutePath,
            fromCache = true
        )
    }

    private fun writeMeta(directory: File, track: YouTubeTrack, extension: String) {
        val meta = CachedMeta(
            videoId = track.videoId,
            title = track.title,
            artist = track.artist,
            durationMs = track.durationMs,
            file = "audio.$extension"
        )
        File(directory, META_FILE).writeText(json.encodeToString(CachedMeta.serializer(), meta))
    }

    /** Extracts metadata and the best audio-only stream URL for [videoId]. */
    private fun resolve(videoId: String): Resolved {
        val extractor = YoutubeService(0)
            .getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
        val info = StreamInfo.getInfo(extractor)
        val streams = info.audioStreams.filter { it.content.isNotBlank() && it.isUrl }
        val chosen = streams
            .filter { it.format == MediaFormat.M4A }
            .maxByOrNull { it.averageBitrate }
            ?: streams.maxByOrNull { it.averageBitrate }
            ?: throw IllegalStateException("This video has no audio stream")
        val format = chosen.format
        val extension = when (format) {
            MediaFormat.M4A -> "m4a"
            MediaFormat.WEBMA_OPUS, MediaFormat.OPUS -> "opus"
            MediaFormat.WEBM, MediaFormat.WEBMA -> "webm"
            MediaFormat.MP3 -> "mp3"
            MediaFormat.OGG -> "ogg"
            else -> "m4a"
        }
        return Resolved(
            streamUrl = chosen.content,
            title = info.name?.takeIf { it.isNotBlank() } ?: "YouTube $videoId",
            artist = info.uploaderName.orEmpty(),
            durationMs = info.duration,
            extension = extension
        )
    }

    /**
     * Streams [url] to `<cache>/download.part` and returns the file.
     *
     * A single connection is the slow part: YouTube throttles one stream well
     * below the link's bandwidth, which is why yt-dlp downloads in several
     * pieces at once. The track is fetched as parallel byte ranges and written
     * into one file; servers that ignore `Range` (or return a short part) drop
     * back to the plain single-stream download.
     */
    private suspend fun downloadStream(url: String, onProgress: (Float) -> Unit): File {
        val temporary = File(cacheDir, "download.part")
        temporary.parentFile?.mkdirs()
        val total = probeContentLength(url)
        if (total >= PARALLEL_THRESHOLD_BYTES) {
            try {
                downloadRanged(url, temporary, total, onProgress)
                return temporary
            } catch (cancelled: CancellationException) {
                temporary.delete()
                throw cancelled
            } catch (_: Exception) {
                temporary.delete()
            }
            coroutineContext.ensureActive()
        }
        downloadSingle(url, temporary, onProgress)
        return temporary
    }

    /** Size of [url] from a one-byte range request; -1 when the server hides it. */
    private fun probeContentLength(url: String): Long {
        val connection = openStreamConnection(url).apply {
            setRequestProperty("Range", "bytes=0-0")
            setRequestProperty("Accept-Encoding", "identity")
        }
        return try {
            if (connection.responseCode == HTTP_PARTIAL_CONTENT) {
                connection.getHeaderField("Content-Range")
                    ?.substringAfterLast('/')
                    ?.trim()
                    ?.toLongOrNull()
                    ?: -1L
            } else {
                // No ranges: do not start a parallel run that cannot work.
                -1L
            }
        } catch (_: Exception) {
            -1L
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private suspend fun downloadRanged(
        url: String,
        target: File,
        total: Long,
        onProgress: (Float) -> Unit
    ) = coroutineScope {
        val parts = PARALLEL_CONNECTIONS
            .coerceAtMost((total / MIN_CHUNK_BYTES).toInt())
            .coerceAtLeast(2)
        val chunk = (total + parts - 1) / parts
        val written = AtomicLong(0L)
        val reportedAt = AtomicLong(0L)
        val connections = Collections.synchronizedList(mutableListOf<HttpURLConnection>())
        val watcher = coroutineContext[Job]?.invokeOnCompletion {
            synchronized(connections) { connections.forEach { runCatching { it.disconnect() } } }
        }
        try {
            RandomAccessFile(target, "rw").use { it.setLength(total) }
            try {
                (0 until parts).map { index ->
                    val start = index * chunk
                    val end = minOf(start + chunk, total) - 1
                    async(Dispatchers.IO) {
                        copyRange(url, target, start, end, total, written, reportedAt, connections, onProgress)
                    }
                }.awaitAll()
            } catch (error: Exception) {
                // Unblock the sibling reads so a failed part falls back quickly.
                synchronized(connections) { connections.forEach { runCatching { it.disconnect() } } }
                throw error
            }
            onProgress(1f)
        } finally {
            watcher?.dispose()
            synchronized(connections) {
                connections.forEach { runCatching { it.disconnect() } }
                connections.clear()
            }
        }
    }

    private fun copyRange(
        url: String,
        target: File,
        start: Long,
        end: Long,
        total: Long,
        written: AtomicLong,
        reportedAt: AtomicLong,
        connections: MutableList<HttpURLConnection>,
        onProgress: (Float) -> Unit
    ) {
        val connection = openStreamConnection(url).apply {
            setRequestProperty("Range", "bytes=$start-$end")
            setRequestProperty("Accept-Encoding", "identity")
            connections += this
        }
        try {
            val code = connection.responseCode
            if (code != HTTP_PARTIAL_CONTENT) {
                throw IllegalStateException("Range request returned HTTP $code")
            }
            val expected = end - start + 1
            var received = 0L
            RandomAccessFile(target, "rw").use { file ->
                file.seek(start)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (received < expected) {
                        val wanted = minOf(buffer.size.toLong(), expected - received).toInt()
                        val read = input.read(buffer, 0, wanted)
                        if (read < 0) break
                        file.write(buffer, 0, read)
                        received += read
                        reportProgress(written.addAndGet(read.toLong()), total, reportedAt, onProgress)
                    }
                }
            }
            if (received != expected) throw IllegalStateException("Short range read")
        } finally {
            connections.remove(connection)
            runCatching { connection.disconnect() }
        }
    }

    /** Throttles progress updates: several parts report concurrently. */
    private fun reportProgress(
        copied: Long,
        total: Long,
        reportedAt: AtomicLong,
        onProgress: (Float) -> Unit
    ) {
        val now = System.currentTimeMillis()
        val last = reportedAt.get()
        if (now - last < 100L) return
        if (!reportedAt.compareAndSet(last, now)) return
        onProgress((copied.toFloat() / total).coerceIn(0f, 0.99f))
    }

    /** Plain single-stream fallback, used when the server serves no ranges. */
    private fun downloadSingle(url: String, temporary: File, onProgress: (Float) -> Unit) {
        val connection = openStreamConnection(url).apply {
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("YouTube stream returned HTTP $code")
            val total = connection.contentLengthLong
            var copied = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 0.99f))
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openStreamConnection(url: String): HttpURLConnection =
        (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            setRequestProperty("Accept", "*/*")
        }

    @Serializable
    private data class CachedMeta(
        val videoId: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val file: String
    )

    private data class Resolved(
        val streamUrl: String,
        val title: String,
        val artist: String,
        val durationMs: Long,
        val extension: String
    )

    private companion object {
        const val META_FILE = "meta.json"
        const val HTTP_PARTIAL_CONTENT = 206
        const val PARALLEL_CONNECTIONS = 4
        const val MIN_CHUNK_BYTES = 1L shl 20
        const val PARALLEL_THRESHOLD_BYTES = 2L shl 20
        const val STREAM_BUFFER_BYTES = 1 shl 17
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    }
}

/**
 * NewPipeExtractor's [Downloader]: the extractor does its own parsing and cookie
 * handling, it only needs a plain HTTP fetch with headers and an optional body.
 */
private class HttpDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val connection = (URI(request.url()).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = request.httpMethod()
        }
        try {
            request.headers().forEach { (name, values) ->
                values.forEach { value -> connection.addRequestProperty(name, value) }
            }
            val body = request.dataToSend()
            if (body != null && body.isNotEmpty()) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
                .orEmpty()
            val headers = connection.headerFields
                .filterKeys { it != null }
                .mapValues { (_, values) -> values ?: emptyList() }
            return Response(code, connection.responseMessage.orEmpty(), headers, text, connection.url.toString())
        } finally {
            connection.disconnect()
        }
    }
}

/** Rhino-backed [JavaScriptInterpreter]; YouTube's player script signs stream URLs. */
private object RhinoInterpreter : JavaScriptInterpreter {
    override fun run(code: String, function: String, vararg args: String): String {
        val context = Context.enter()
        return try {
            context.optimizationLevel = -1
            val scope = context.initStandardObjects()
            context.evaluateString(scope, code, "youtube-player.js", 1, null)
            val callable = scope.get(function, scope)
            if (callable !is Function) throw IllegalStateException("$function is missing from the player script")
            Context.toString(callable.call(context, scope, scope, args))
        } finally {
            Context.exit()
        }
    }
}
