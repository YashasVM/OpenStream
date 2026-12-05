package dev.openstream.studio.stream

import dev.openstream.studio.encoder.EncodedAccessUnit

/** Encoders deliver codec config and media through the same output boundary. */
interface EncodedMediaSink {
    fun sendVideoAccessUnit(accessUnit: EncodedAccessUnit): SrtSendResult
    fun sendAudioAccessUnit(accessUnit: EncodedAccessUnit): SrtSendResult
}
