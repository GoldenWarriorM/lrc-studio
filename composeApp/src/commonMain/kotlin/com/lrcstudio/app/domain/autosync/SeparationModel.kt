package com.lrcstudio.app.domain.autosync

/**
 * The MDX-Net vocal-separation graph.
 *
 * Input and output are the same tensor: `[batch, 4, 3072, 256]`, four planes of
 * `[real_L, imag_L, real_R, imag_R]` for 256 frames of 3072 low frequency bins.
 * The graph returns the vocal spectrogram for that chunk; the STFT, chunk
 * overlap and inverse STFT live in `MdxVocalSeparator`.
 */
expect class SeparationOnnxSession(modelPath: String) {
    /** Runs [batch] spectrogram chunks of `4 * dimF * dimT` floats each. */
    fun run(input: FloatArray, batch: Int, dimF: Int, dimT: Int): FloatArray

    fun close()
}
