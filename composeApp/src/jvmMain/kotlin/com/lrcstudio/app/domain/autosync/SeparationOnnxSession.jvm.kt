package com.lrcstudio.app.domain.autosync

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.FloatBuffer

actual class SeparationOnnxSession actual constructor(modelPath: String) {
    private val environment: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = environment.createSession(
        modelPath,
        OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(4)
        }
    )

    actual fun run(input: FloatArray, batch: Int, dimF: Int, dimT: Int): FloatArray {
        OnnxTensor.createTensor(
            environment,
            FloatBuffer.wrap(input),
            longArrayOf(batch.toLong(), 4, dimF.toLong(), dimT.toLong())
        ).use { tensor ->
            session.run(mapOf(INPUT_NAME to tensor)).use { result ->
                val output = result.get(OUTPUT_NAME).orElseThrow() as OnnxTensor
                val values = FloatArray(batch * 4 * dimF * dimT)
                output.floatBuffer.get(values)
                return values
            }
        }
    }

    actual fun close() {
        session.close()
        environment.close()
    }

    private companion object {
        const val INPUT_NAME = "input"
        const val OUTPUT_NAME = "output"
    }
}
