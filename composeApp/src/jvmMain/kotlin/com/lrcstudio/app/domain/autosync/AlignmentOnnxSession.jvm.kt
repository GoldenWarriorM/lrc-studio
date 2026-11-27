package com.lrcstudio.app.domain.autosync

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

/**
 * Desktop implementation: onnxruntime loads the graph straight from the model
 * file, so the ~400 MiB checkpoint never sits in the JVM heap as a byte array.
 */
actual class AlignmentOnnxSession actual constructor(modelPath: String) {
    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = environment.createSession(
        modelPath,
        OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(4)
        }
    )

    actual fun run(waveform: FloatArray): AlignmentLogits {
        OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(waveform),
            longArrayOf(1, waveform.size.toLong())
        ).use { input ->
            session.run(mapOf(INPUT_NAME to input)).use { result ->
                val frameLogits = result.get(FRAME_OUTPUT).orElseThrow() as OnnxTensor
                val edgeLogits = result.get(EDGE_OUTPUT).orElseThrow() as OnnxTensor
                val frameShape = frameLogits.info.shape
                val edgeShape = edgeLogits.info.shape
                require(frameShape.size == 3 && edgeShape.size == 2) {
                    "unexpected HubertFA output shapes: ${frameShape.toList()} / ${edgeShape.toList()}"
                }
                val vocabSize = frameShape[1].toInt()
                val frames = frameShape[2].toInt()
                require(edgeShape[1].toInt() == frames) { "frame and edge outputs disagree on frame count" }

                val frameValues = FloatArray(vocabSize * frames)
                frameLogits.floatBuffer.get(frameValues)
                val edgeValues = FloatArray(frames)
                edgeLogits.floatBuffer.get(edgeValues)
                return AlignmentLogits(vocabSize, frames, frameValues, edgeValues)
            }
        }
    }

    actual fun close() {
        session.close()
        environment.close()
    }

    private companion object {
        const val INPUT_NAME = "waveform"
        const val FRAME_OUTPUT = "ph_frame_logits"
        const val EDGE_OUTPUT = "ph_edge_logits"
    }
}
