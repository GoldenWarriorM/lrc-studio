package com.lrcstudio.app.domain.autosync

import com.lrcstudio.app.data.model.LrcLine
import kotlinx.coroutines.flow.StateFlow

/** Which part of the pipeline a downloadable model serves. */
enum class AutoSyncModelRole { ALIGNMENT, SEPARATION }

/**
 * A downloadable checkpoint. Alignment checkpoints can be installed side by side
 * and the user picks one per app (see `AppSettings.autoSyncAlignmentModel`);
 * there is a single separation model.
 */
enum class AutoSyncModel(
    val role: AutoSyncModelRole,
    val title: String,
    val subtitle: String,
    val approxBytes: Long,
    /** Stable key: storage folder name and the value saved in settings. */
    val id: String,
    val languages: List<String> = emptyList(),
    val recommended: Boolean = false
) {
    /**
     * Composer's recommended checkpoint: the v0.0.7 graph post-trained on ~9,400
     * English songs, which gives noticeably tighter word boundaries than the
     * multilingual release on English lyrics.
     */
    ALIGNMENT_EN(
        role = AutoSyncModelRole.ALIGNMENT,
        title = "HubertFA v0.0.7 · English post-train",
        subtitle = "Fine-tuned on ~9,400 songs — tighter word boundaries",
        approxBytes = 396L * 1024 * 1024,
        id = "hubertfa-pt-fullh-s12000",
        languages = listOf("EN"),
        recommended = true
    ),
    ALIGNMENT_MULTILINGUAL(
        role = AutoSyncModelRole.ALIGNMENT,
        title = "HubertFA v0.0.7 · Multilingual",
        subtitle = "One checkpoint for English, Chinese and Japanese",
        approxBytes = 402L * 1024 * 1024,
        id = "hubertfa-v007",
        languages = listOf("EN", "中文", "日本語")
    ),
    SEPARATION(
        role = AutoSyncModelRole.SEPARATION,
        title = "MDX-Net · Kim Vocal 2",
        subtitle = "Isolates the vocal before alignment",
        approxBytes = 64L * 1024 * 1024,
        id = "mdx-kim-vocal-2"
    );

    companion object {
        val alignmentModels: List<AutoSyncModel> = entries.filter { it.role == AutoSyncModelRole.ALIGNMENT }
        val defaultAlignment: AutoSyncModel get() = ALIGNMENT_EN
        fun byId(id: String?): AutoSyncModel? =
            entries.firstOrNull { it.id == id && it.role == AutoSyncModelRole.ALIGNMENT }
    }
}

sealed interface ModelStatus {
    data object Missing : ModelStatus
    data class Downloading(val fraction: Float) : ModelStatus
    data class Ready(val bytes: Long) : ModelStatus
    data class Failed(val message: String) : ModelStatus
}

/** What the progress sheet shows while a run is in flight. */
sealed interface AutoSyncStage {
    data object Preparing : AutoSyncStage
    data class Decoding(val fraction: Float) : AutoSyncStage
    data class Separating(val fraction: Float) : AutoSyncStage
    data class Aligning(val done: Int, val total: Int) : AutoSyncStage
}

data class AutoSyncRequest(
    val audioPath: String,
    val lines: List<LrcLine>,
    val separateVocals: Boolean,
    /** Splits every aligned word into syllables and spreads its timing over them. */
    val splitSyllables: Boolean,
    /** Which alignment checkpoint to run. */
    val alignmentModel: AutoSyncModel = AutoSyncModel.defaultAlignment
)

data class AutoSyncOutcome(
    val lyrics: List<LrcLine>,
    val alignedLines: Int,
    val skippedLines: Int,
    val missingWords: Int,
    val seconds: Double,
    val separatedVocals: Boolean,
    val error: String? = null
)

/**
 * Native side of auto-sync: model storage, audio decoding, the separation model
 * and the aligner. The UI only sees this interface, so the editor and settings
 * screens stay platform-free.
 */
interface AutoSyncRunner {
    /**
     * Status of every model, with download progress. Downloads belong to the
     * runner, not to a screen, so leaving the editor or the settings page does
     * not cancel them.
     */
    val modelStatus: StateFlow<Map<AutoSyncModel, ModelStatus>>

    fun status(model: AutoSyncModel): ModelStatus

    /** Starts (or resumes observing) a download; it keeps going in the background. */
    fun startDownload(model: AutoSyncModel)

    fun delete(model: AutoSyncModel)

    /** Whether the platform can decode this audio file to 44.1 kHz stereo. */
    fun isAudioSupported(path: String): Boolean

    /**
     * The vocal stem a previous separation cached for [audioPath], or null when
     * that track has not been separated yet. Separation is by far the slowest
     * stage of a run, so its result is reused (and can be played back).
     */
    fun vocalStem(audioPath: String): String?

    /** Bytes the cached vocal stems take up. */
    fun vocalCacheBytes(): Long

    /** Deletes every cached stem and returns the bytes it freed. */
    fun clearVocalCache(): Long

    suspend fun run(
        request: AutoSyncRequest,
        onStage: (AutoSyncStage) -> Unit
    ): AutoSyncOutcome

    fun close()
}

/** Reads [storageDir] for downloaded models; both JVM targets share one implementation. */
expect fun createAutoSyncRunner(storageDir: String): AutoSyncRunner

/** 44.1 kHz stereo samples in `[-1, 1]`, the only format the models accept. */
class StereoPcm(val left: FloatArray, val right: FloatArray)
