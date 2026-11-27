package com.lrcstudio.app.domain.autosync

/**
 * The phoneme frame logits a HubertFA-family model returns for one audio window.
 *
 * The model is fed a raw 44.1 kHz mono waveform and answers with a class score
 * per 10 ms frame:
 *
 * - [phFrameLogits] is `[vocabSize, frames]`, laid out class-major;
 * - [phEdgeLogits] holds one boundary score per frame.
 *
 * Everything the decoder needs is here, so the platform layer only has to run
 * the graph and copy the two tensors out.
 */
data class AlignmentLogits(
    val vocabSize: Int,
    val frames: Int,
    val phFrameLogits: FloatArray,
    val phEdgeLogits: FloatArray
)

/**
 * A loaded HubertFA ONNX graph. Platform actual implementations wrap onnxruntime
 * (desktop) and onnxruntime-android; the model is loaded from a file because it
 * is ~400 MiB and must not be copied into the heap as a byte array.
 */
expect class AlignmentOnnxSession(modelPath: String) {
    /** Runs the graph on mono 44.1 kHz samples and returns the frame/edge logits. */
    fun run(waveform: FloatArray): AlignmentLogits

    fun close()
}
