package com.lrcstudio.app.domain.youtube

import kotlinx.coroutines.flow.StateFlow

/** A YouTube track that has been downloaded to (or found in) the audio cache. */
data class YouTubeTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    /** Local file the player and auto-sync read. */
    val path: String,
    /** True when the file was already cached and nothing was downloaded. */
    val fromCache: Boolean = false
)

sealed interface YouTubeAudioState {
    data object Idle : YouTubeAudioState
    data object Resolving : YouTubeAudioState
    data class Downloading(val title: String?, val fraction: Float) : YouTubeAudioState
    data class Ready(val track: YouTubeTrack) : YouTubeAudioState
    data class Failed(val message: String) : YouTubeAudioState
}

/**
 * Turns a YouTube link into a local audio file the editor can play and auto-sync
 * can align against. Files are cached by video id, so asking for the same video
 * again costs no network at all.
 */
interface YouTubeAudioSource {
    val state: StateFlow<YouTubeAudioState>

    /** Starts resolving and downloading [url]; a previous request is cancelled. */
    fun download(url: String)

    fun cancel()

    fun reset()

    fun cachedTracks(): List<YouTubeTrack>

    fun cachedBytes(): Long

    /** Deletes every cached download and returns the bytes it freed. */
    fun clearCache(): Long

    fun close()
}

expect fun createYouTubeAudioSource(storageDir: String): YouTubeAudioSource

private val YOUTUBE_URL = Regex(
    "(?:youtube\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|embed/|live/|v/)|" +
        "music\\.youtube\\.com/watch\\?(?:[^#]*&)?v=|youtu\\.be/)([A-Za-z0-9_-]{11})",
    RegexOption.IGNORE_CASE
)
private val BARE_VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")

/** The 11-character video id of a YouTube link (or of a bare id), else null. */
fun youtubeVideoId(url: String): String? {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return null
    if (BARE_VIDEO_ID.matches(trimmed)) return trimmed
    return YOUTUBE_URL.find(trimmed)?.groupValues?.getOrNull(1)
}
