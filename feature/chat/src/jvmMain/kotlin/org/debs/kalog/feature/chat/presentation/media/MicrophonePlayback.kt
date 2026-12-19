package org.debs.kalog.feature.chat.presentation.media

import dev.onvoid.webrtc.media.audio.AudioConverter
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig

internal class MicrophonePlayback(device: AudioDevice, private val echo: AudioProcessing?) : MicrophoneOutput {
    private val format = AudioProcessingStreamConfig(microphoneRate, 1)
    private val module = AudioDeviceModule()
    private val buffers = Array(4) { ByteArray(microphoneBytes) }
    private var head = 0
    private var count = 0
    private var converter: AudioConverter? = null
    private var rate = 0
    private var channels = 0
    private var initialized = false

    init {
        try {
            module.setPlayoutDevice(device)
            module.setAudioSource { out, frames, _, channels, rate -> play(out, frames, channels, rate) }
            module.initPlayout()
            initialized = true
            module.startPlayout()
        } catch (e: Throwable) { close(); throw e }
    }

    @Synchronized override fun write(frame: ByteArray) {
        if (count == buffers.size) {
            head = (head + 1) % buffers.size
            count--
        }
        frame.copyInto(buffers[(head + count) % buffers.size])
        count++
    }

    @Synchronized private fun play(out: ByteArray, frames: Int, channels: Int, rate: Int): Int {
        out.fill(0)
        if (count == 0 || frames != rate / 100 || out.size < frames * channels * 2) return frames
        val frame = buffers[head]
        if (echo != null && echo.processReverseStream(frame, format, format, frame) != 0) frame.fill(0)
        if (rate == microphoneRate && channels == 1) frame.copyInto(out)
        else {
            if (rate != this.rate || channels != this.channels) {
                converter?.dispose()
                converter = AudioConverter(microphoneRate, 1, rate, channels)
                this.rate = rate
                this.channels = channels
            }
            checkNotNull(converter).convert(frame, out)
        }
        frame.fill(0)
        head = (head + 1) % buffers.size
        count--
        return frames
    }

    override fun close() {
        try { if (initialized) module.stopPlayout() }
        finally {
            try { module.dispose() } finally {
                converter?.dispose()
                buffers.forEach { it.fill(0) }
            }
        }
    }
}
