package com.lrcstudio.app.domain.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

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

    /** Streams [url] to `<cache>/<video>/audio.<ext>.part` and returns the file. */
    private fun downloadStream(url: String, onProgress: (Float) -> Unit): File {
        val temporary = File(cacheDir, "download.part")
        temporary.parentFile?.mkdirs()
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("YouTube stream returned HTTP $code")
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
                        if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 0.99f))
                    }
                }
            }
            return temporary
        } finally {
            connection.disconnect()
        }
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
