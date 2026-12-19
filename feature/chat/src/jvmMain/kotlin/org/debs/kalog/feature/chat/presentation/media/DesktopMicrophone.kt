package org.debs.kalog.feature.chat.presentation.media

import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

private const val estimatedAudioDelayMs = 50

internal class DesktopProcessedInput(
    private val input: MicrophoneInput,
    private val processing: AudioProcessing,
    private val filters: MicrophoneFilters,
    private val audioRevision: () -> Long,
) : MicrophoneInput by input {
    private val format = AudioProcessingStreamConfig(microphoneRate, 1)
    private var configured = -1L
    private val config = AudioProcessingConfig().apply {
        echoCanceller.enabled = filters.echoCancellation
        noiseSuppression.enabled = filters.noise == NoiseMode.SIMPLE
        noiseSuppression.level = AudioProcessingConfig.NoiseSuppression.Level.MODERATE
    }

    override fun processFrame(frame: ByteArray) {
        val revision = audioRevision()
        if (configured != revision) {
            processing.applyConfig(config)
            configured = revision
        }
        if (filters.echoCancellation) processing.setStreamDelayMs(estimatedAudioDelayMs)
        check(processing.processStream(frame, format, format, frame) == 0)
    }

    private fun reset() {
        if (configured >= 0) processing.applyConfig(AudioProcessingConfig())
        configured = -1L
    }

    override fun discardQueued() {
        reset()
        input.discardQueued()
    }

    override fun close() {
        try { reset() } finally { input.close() }
    }
}

internal object DesktopMicrophone {
    private val format = AudioFormat(microphoneRate.toFloat(), 16, 1, true, false)
    private val lineInfo = DataLine.Info(TargetDataLine::class.java, format)
    private val Mixer.Info.id get() = listOf(name, vendor, description, version).joinToString("\u001f")

    private fun mixers() = AudioSystem.getMixerInfo().filter { AudioSystem.getMixer(it).isLineSupported(lineInfo) }

    fun devices() = mixers().map { RoomDevice(it.id, it.name) }

    fun open(id: String): MicrophoneInput {
        val line = if (id.isEmpty()) AudioSystem.getTargetDataLine(format)
        else AudioSystem.getTargetDataLine(format, mixers().single { it.id == id })
        try {
            line.open(format)
            line.start()
        } catch (e: Throwable) { line.close(); throw e }
        return object : MicrophoneInput {
            override fun read(frame: ByteArray, offset: Int): Int {
                val count = minOf(frame.size - offset, line.available()) and -2
                return if (count == 0) 0 else line.read(frame, offset, count)
            }
            override fun discardQueued() = line.flush()
            override fun close() = line.close()
        }
    }
}
