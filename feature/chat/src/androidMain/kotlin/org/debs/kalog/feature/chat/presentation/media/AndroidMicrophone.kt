package org.debs.kalog.feature.chat.presentation.media

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.debs.kalog.feature.chat.localization.chatLocalized
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

private val AudioDeviceInfo.portAddress: String
    get() = try { if (Build.VERSION.SDK_INT >= 28) address else "" } catch (_: SecurityException) { "" }

private fun AudioDeviceInfo.endpointId(): String =
    listOf(type.toString(), portAddress, productName.toString()).joinToString("\u001f")

internal fun AudioDeviceInfo.microphoneName(): String? = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> when (portAddress) {
        "back" -> chatLocalized("Rear phone microphone", "Задний микрофон телефона")
        "bottom" -> chatLocalized("Bottom phone microphone", "Нижний микрофон телефона")
        "top" -> chatLocalized("Top phone microphone", "Верхний микрофон телефона")
        else -> chatLocalized("Built-in microphone", "Встроенный микрофон телефона")
    }
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> chatLocalized("Wired headset microphone", "Микрофон проводной гарнитуры")
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET ->
        productName.toString().ifBlank { chatLocalized("Bluetooth microphone", "Микрофон Bluetooth") }
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY ->
        productName.toString().ifBlank { chatLocalized("USB microphone", "Микрофон USB") }
    AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE ->
        chatLocalized("Line input", "Линейный вход")
    else -> null
}

internal fun AudioDeviceInfo.roomDevice(devices: List<AudioDeviceInfo>, label: String): RoomDevice {
    val endpoint = endpointId()
    val key = if (devices.count { it.endpointId() == endpoint } > 1) endpoint + "\u001f" + id else endpoint
    return RoomDevice(key, label)
}

internal class AndroidMicrophone(private val device: AudioDeviceInfo?, suppressNoise: Boolean) : MicrophoneInput {
    val noiseSuppressed: Boolean
    private val record: AudioRecord
    private val effects = mutableListOf<AudioEffect>()
    init {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val channels = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(microphoneRate, channels, encoding)
        check(minimum > 0)
        record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(microphoneRate).setChannelMask(channels).setEncoding(encoding).build())
            .setBufferSizeInBytes(maxOf(minimum, 4 * microphoneBytes)).build()
        try {
            if (device != null) check(record.setPreferredDevice(device))
            if (Build.VERSION.SDK_INT >= 29 && (device == null || device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)) {
                val direction = if (device?.portAddress == "back") MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER
                    else MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER
                record.setPreferredMicrophoneDirection(direction)
            }
            if (AcousticEchoCanceler.isAvailable()) enableEffect { AcousticEchoCanceler.create(record.audioSessionId) }
            noiseSuppressed = try {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId)?.let { effect ->
                    effects += effect
                    effect.setEnabled(suppressNoise)
                    effect.enabled
                } == true else false
            } catch (_: RuntimeException) { false }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: Throwable) { release(); throw e }
    }

    private fun enableEffect(create: () -> AudioEffect?) {
        try {
            create()?.let { effect ->
                effects += effect
                effect.setEnabled(true)
            }
        } catch (_: RuntimeException) { }
    }

    private fun release() {
        try { effects.forEach { it.release() } } finally { record.release() }
    }

    override fun discardQueued() {
        record.stop()
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    override fun read(frame: ByteArray, offset: Int): Int {
        val count = record.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
        if (count > 0 && device != null && record.routedDevice?.id != device.id) {
            frame.fill(0, offset, offset + count)
            return 0
        }
        return count
    }
    override fun close() { try { record.stop() } finally { release() } }
}

internal class AndroidMicrophonePlayback(private val device: AudioDeviceInfo?) : MicrophoneOutput {
    private val track: AudioTrack
    private var lastRouted = System.nanoTime()
    private val silence = ByteArray(microphoneBytes)
    init {
        val channels = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioTrack.getMinBufferSize(microphoneRate, channels, encoding)
        check(minimum > 0)
        track = AudioTrack.Builder().setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(microphoneRate).setChannelMask(channels).setEncoding(encoding).build())
            .setBufferSizeInBytes(maxOf(minimum, 4 * microphoneBytes)).build()
        try {
            if (device != null) check(track.setPreferredDevice(device))
            track.play()
        } catch (e: Throwable) { track.release(); throw e }
    }
    override fun write(frame: ByteArray) {
        val now = System.nanoTime()
        if (device != null && track.routedDevice?.id != device.id) {
            check(now - lastRouted < 2_000_000_000L)
            check(track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING) >= 0)
            return
        }
        lastRouted = now
        check(track.write(frame, 0, frame.size, AudioTrack.WRITE_NON_BLOCKING) >= 0)
    }
    override fun close() { try { track.pause(); track.flush() } finally { track.release() } }
}

internal class AndroidRoomMicrophoneFrames {
    private val lock = Object()
    private val frames = Array(4) { ByteArray(microphoneBytes) }
    private val framePeriod = TimeUnit.SECONDS.toNanos(1) * microphoneFrames / microphoneRate
    private var nextRead: Long? = null
    private var head = 0
    private var count = 0
    private var primed = false
    private var sender: FrameRoute? = null
    private var generation = -1L

    private fun dropFirst() {
        frames[head].fill(0)
        head = (head + 1) % frames.size
        count--
    }

    private fun discard() {
        while (count > 0) dropFirst()
        primed = false
    }

    fun publish(route: FrameRoute, enabled: Boolean) = synchronized(lock) {
        if (enabled) {
            if (sender !== route || generation != route.generation) discard()
            sender = route
            generation = route.generation
        } else if (sender === route) clear()
    }

    fun clear() = synchronized(lock) {
        sender = null
        discard()
    }

    private fun canSend() = sender?.let { it.live && it.generation == generation && it.canSend(0) } == true

    fun offer(frame: ByteArray) = synchronized(lock) {
        if (!canSend()) return@synchronized
        if (count == frames.size) dropFirst()
        frame.copyInto(frames[(head + count) % frames.size])
        count++
    }

    fun supply(buffer: ByteBuffer, encoding: Int, channels: Int, rate: Int, permitted: () -> Boolean): Long = synchronized(lock) {
        val deadline = nextRead ?: System.nanoTime()
        var left = deadline - System.nanoTime()
        while (left > 0) {
            try { TimeUnit.NANOSECONDS.timedWait(lock, left) } catch (_: InterruptedException) { break }
            left = deadline - System.nanoTime()
        }
        val now = System.nanoTime()
        nextRead = if (now - deadline >= framePeriod) now + framePeriod else deadline + framePeriod
        buffer.clear()
        if (!canSend() || !permitted() || channels != 1 || rate != microphoneRate ||
            encoding != AudioFormat.ENCODING_PCM_16BIT || buffer.remaining() != microphoneBytes) discard()
        if (count == 0) primed = false
        if (count >= 2) primed = true
        if (primed) {
            buffer.put(frames[head])
            dropFirst()
        } else while (buffer.hasRemaining()) buffer.put(0.toByte())
        buffer.rewind()
        now
    }
}
