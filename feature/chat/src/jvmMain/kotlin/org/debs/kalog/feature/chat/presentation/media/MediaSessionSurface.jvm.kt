package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.PointerMatcher
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import org.debs.kalog.feature.chat.data.media.VoiceRoom
import org.debs.kalog.feature.chat.localization.chatLocalized
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.MediaStreamTrack
import dev.onvoid.webrtc.media.audio.*
import dev.onvoid.webrtc.media.video.*
import dev.onvoid.webrtc.media.video.desktop.*
import dev.onvoid.webrtc.media.MediaSource
import java.net.URI
import java.util.UUID
import org.debs.kalog.core.network.config.NetworkEnvironment
import org.koin.compose.koinInject
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@OptIn(ExperimentalFoundationApi::class)
internal actual suspend fun PointerInputScope.detectParticipantMenuGesture(onOpen: (Offset) -> Unit) {
    detectTapGestures(matcher = PointerMatcher.mouse(PointerButton.Secondary), onTap = onOpen)
}

@Composable
internal actual fun PlatformMediaSession(chatId: String, room: VoiceRoom, onLeave: () -> Unit,
    onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit, reconnect: (Boolean) -> Unit) {
    val display = chatLocalized("Display", "Экран")
    val window = chatLocalized("Window", "Окно")
    val defaultDevice = chatLocalized("System default", "Системное устройство")
    val environment = koinInject<NetworkEnvironment>()
    val rtc = remember(chatId, room.id, environment.baseUrl) { runCatching {
        val host = URI(environment.baseUrl).host?.lowercase()
        DesktopRtc(display, window, defaultDevice, host in setOf("localhost", "127.0.0.1", "[::1]"))
    }.getOrNull() }
    if (rtc != null) NativeRoomPanel(chatId,room,rtc,onLeave,onRoster,onExpand,reconnect)
    else VoiceRoomContent { compact -> if (!compact) TextButton(onClick = onLeave) { Text(chatLocalized("Native media engine unavailable · Leave", "Нативная медиасвязь недоступна · Выйти")) } }
}

internal class DesktopRtc(private val displayLabel: String, private val windowLabel: String,
                          defaultDevice: String, val localServer: Boolean) : NativeRtc {
    private val audio = DesktopRoomAudio(defaultDevice)
    val factory = audio.factory
    private val tracks = arrayOfNulls<MediaStreamTrack>(3)
    private val sources = arrayOfNulls<MediaSource>(3)
    private val previews = arrayOfNulls<DesktopVideo>(3)
    override var onCaptureEnded: (Int) -> Unit = {}
    private var cameras = emptyList<VideoDevice>()
    override val outputPreferenceKey = "media.desktop.audio.output"
    override val microphonePreferenceKey = "media.desktop.audio.input"
    override val microphone = LocalMicrophone(DesktopTalkInput())
    @Volatile private var microphoneRoute: org.debs.kalog.feature.chat.data.media.FrameRoute? = null

    fun publishingMicrophone(route: org.debs.kalog.feature.chat.data.media.FrameRoute, enabled: Boolean) {
        if (enabled && microphone.capturingForRoom) {
            if (tracks[0] == null) {
                val source = CustomAudioSource()
                val track = try { factory.createAudioTrack(UUID.randomUUID().toString(), source) }
                catch (e: Throwable) { source.dispose(); throw e }
                sources[0] = source
                tracks[0] = track
                track.addTrackEndedListener { if (tracks[0] === track) onCaptureEnded(0) }
            }
            if (microphoneRoute !== route) audio.refreshProcessing()
            microphoneRoute = route
        } else if (microphoneRoute === route) microphoneRoute = null
    }

    override suspend fun startMicrophoneCheck(input: Int, output: Int) {
        microphone.start(audio.input(input, microphone.filters), audio.monitor(output, microphone.filters.echoCancellation), null) { onCaptureEnded(0) }
    }

    override fun devices(): List<List<RoomDevice>> {
        audio.refreshDevices()
        cameras = runCatching { MediaDevices.getVideoCaptureDevices().toList() }.getOrDefault(emptyList())
        return listOf(audio.inputs, cameras.map { RoomDevice(it.descriptor.ifBlank { it.name }, it.name) }, audio.outputs)
    }

    override suspend fun output(index: Int) = audio.selectOutput(index)

    override val hasSourceList = !VideoDesktopSource.isSystemPickerAvailable()
    private val thumbnails = Semaphore(2)
    override suspend fun sourceThumbnail(choice: CaptureChoice, size: IntSize) = thumbnails.withPermit {
        captureSourceThumbnail(choice, size)
    }

    override fun screens(): List<CaptureChoice> {
        fun choices(capturer: DesktopCapturer, isWindow: Boolean): List<CaptureChoice> = try {
            capturer.desktopSources.mapIndexed { index, source ->
                val label = source.title.orEmpty().ifBlank { (if (isWindow) windowLabel else displayLabel) + " " + (index + 1) }
                CaptureChoice(source.id, label, isWindow)
            }
        } finally { capturer.dispose() }
        return choices(WindowCapturer(), true) + choices(ScreenCapturer(), false)
    }

    override suspend fun start(slot: Int, device: Int, source: CaptureChoice?, previewEnabled: Boolean) {
        check(tracks[slot] == null)
        val label = UUID.randomUUID().toString()
        try {
            when (slot) {
                0 -> {
                    microphone.start(audio.input(device, microphone.filters), null, { frame ->
                        val route = microphoneRoute
                        if (route != null && route.live && route.canSend(0)) {
                            (sources[0] as? CustomAudioSource)?.pushAudio(frame, 16, microphoneRate, 1, microphoneFrames)
                        }
                    }) { onCaptureEnded(0) }
                    return
                }
                1 -> {
                    val camera = cameras.getOrNull(device) ?: error("No camera")
                    val input = VideoDeviceSource()
                    sources[slot] = input
                    input.setVideoCaptureDevice(camera)
                    MediaDevices.getVideoCaptureCapabilities(camera).filter { it.width > 0 && it.height > 0 && it.frameRate > 0 }
                        .minByOrNull { kotlin.math.abs(1280-it.width) + kotlin.math.abs(720-it.height) + kotlin.math.abs(30-it.frameRate)*5 }
                        ?.let(input::setVideoCaptureCapability)
                    tracks[slot] = factory.createVideoTrack(label,input)
                }
                2 -> {
                    val input = VideoDesktopSource()
                    sources[slot] = input
                    if (source == null) {
                        check(VideoDesktopSource.isSystemPickerAvailable())
                        input.setUseSystemPicker(true)
                    } else input.setSourceId(source.id, source.isWindow)
                    input.setFrameRate(24)
                    input.setMaxFrameSize(1920,1080)
                    tracks[slot] = factory.createVideoTrack(label,input)
                }
            }
            val captured = requireNotNull(tracks[slot])
            captured.addTrackEndedListener { if (tracks[slot] === captured) onCaptureEnded(slot) }
            if (captured is VideoTrack) {
                val preview = DesktopVideo(captured)
                previews[slot] = preview
                if (previewEnabled) preview.captureFirstFrame()
                when (val input = sources[slot]) {
                    is VideoDeviceSource -> input.start()
                    is VideoDesktopSource -> input.start()
                }
            }
        } catch (e: Throwable) { stop(slot); throw e }
    }

    override fun stop(slot: Int) {
        if (slot == 0) {
            microphoneRoute = null
            microphone.close()
        }
        val track = tracks[slot]
        tracks[slot] = null
        track?.setEnabled(false)
        previews[slot]?.close()
        previews[slot] = null
        val source = sources[slot]
        when (source) { is VideoDeviceSource -> source.stop(); is VideoDesktopSource -> source.stop() }
        track?.dispose()
        when (source) { is AudioTrackSource -> source.dispose(); is VideoDeviceSource -> source.dispose(); is VideoDesktopSource -> source.dispose() }
        sources[slot] = null
    }
    fun track(slot: Int) = tracks[slot]
    override fun capturing(slot: Int) = if (slot == 0) microphone.capturingForRoom else tracks[slot] != null
    override fun preview(slot: Int) = previews[slot]
    override fun peer(route: org.debs.kalog.feature.chat.data.media.FrameRoute, stun: String?) = DesktopPeer(this,route,stun)
    override fun close() { try { (0..2).forEach(::stop) } finally { audio.close() } }
}
