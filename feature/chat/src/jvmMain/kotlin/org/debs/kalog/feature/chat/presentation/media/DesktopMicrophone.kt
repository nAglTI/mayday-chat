package org.debs.kalog.feature.chat.presentation.media

import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

internal class DesktopNoiseSuppressor(private val input: MicrophoneInput) : MicrophoneInput by input {
    private val format = AudioProcessingStreamConfig(microphoneRate, 1)
    private var processor: AudioProcessing? = null

    override fun processFrame(frame: ByteArray) {
        val active = processor ?: AudioProcessing().also {
            processor = it
            it.applyConfig(AudioProcessingConfig().apply {
                noiseSuppression.enabled = true
                noiseSuppression.level = AudioProcessingConfig.NoiseSuppression.Level.MODERATE
            })
        }
        check(active.processStream(frame, format, format, frame) == 0)
    }

    private fun reset() {
        processor?.dispose()
        processor = null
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
