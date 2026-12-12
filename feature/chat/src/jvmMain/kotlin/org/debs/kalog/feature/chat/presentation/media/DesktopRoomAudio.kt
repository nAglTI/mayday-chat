package org.debs.kalog.feature.chat.presentation.media

import com.sun.jna.Platform
import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.logging.Logging
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

internal class DesktopRoomAudio(defaultLabel: String) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "Mayday room audio").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val defaultDevice = RoomDevice("", defaultLabel)
    private val module: AudioDeviceModule
    val factory: PeerConnectionFactory
    private var speakers = emptyList<AudioDevice>()
    private var boundSpeaker: String? = null
    var inputs = listOf(defaultDevice)
        private set

    val outputs get() = listOf(defaultDevice) + speakers.map { RoomDevice(it.endpointId, it.name) }
    private val AudioDevice.endpointId: String get() = descriptor.ifBlank { name }

    init {
        try {
            module = onAudioThread { AudioDeviceModule() }
            factory = try {
                onAudioThread {
                    Logging.logToDebug(Logging.Severity.NONE)
                    PeerConnectionFactory(module)
                }
            } catch (e: Throwable) {
                onAudioThread { module.dispose() }
                throw e
            }
        } catch (e: Throwable) {
            worker.close()
            throw e
        }
    }

    private fun <T> onAudioThread(block: () -> T): T = runBlocking(worker) {
        try { block() }
        catch (e: Error) {
            if (e.javaClass != Error::class.java) throw e
            throw IllegalStateException(e.message, e)
        }
    }

    fun refreshDevices() {
        inputs = listOf(defaultDevice) + try {
            if (Platform.isWindows()) onAudioThread { module.recordingDevices.map { RoomDevice(it.endpointId, it.name) } }
            else DesktopMicrophone.devices()
        } catch (_: Exception) { emptyList() }
        speakers = try { onAudioThread { module.playoutDevices.toList() } } catch (_: Exception) { emptyList() }
    }

    private fun switchDevice(select: () -> Unit, stop: () -> Unit) {
        try { select() }
        catch (e: Error) {
            if (e.javaClass != Error::class.java) throw e
            stop()
            select()
        }
    }

    fun input(index: Int, suppressNoise: Boolean): () -> MicrophoneInput {
        val id = inputs.getOrNull(index)?.id ?: throw NoSuchElementException()
        return {
            val input = if (Platform.isWindows()) WindowsMicrophone(id) else DesktopMicrophone.open(id)
            if (suppressNoise) DesktopNoiseSuppressor(input) else input
        }
    }

    private fun speaker(index: Int) =
        (if (index == 0) MediaDevices.getDefaultAudioRenderDevice() else speakers.getOrNull(index - 1))
            ?: throw NoSuchElementException()

    fun monitor(index: Int): () -> MicrophoneOutput {
        val target = onAudioThread { speaker(index) }
        return { MicrophonePlayback(target) }
    }

    fun selectOutput(index: Int) = onAudioThread {
        val target = speaker(index)
        if (target.endpointId != boundSpeaker) {
            switchDevice({ module.setPlayoutDevice(target) }, module::stopPlayout)
            boundSpeaker = target.endpointId
        }
    }

    override fun close() {
        try { onAudioThread { try { factory.dispose() } finally { module.dispose() } } }
        finally { worker.close() }
    }
}
