package com.lrcstudio.app.domain.autosync

/**
 * Decodes [path] to 44.1 kHz stereo floats. Returns null when the platform
 * cannot decode the file (or there is no audio track), which the UI reports as a
 * decoding error instead of starting a run on silence.
 */
expect fun decodeAudioFile(path: String): StereoPcm?

/** True when [decodeAudioFile] is expected to handle this file's container. */
expect fun isAudioPathSupported(path: String): Boolean
