package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.debs.kalog.feature.chat.data.media.MediaSource

internal data class RoomDevice(val id: String, val name: String)
internal data class CaptureChoice(val id: Long, val label: String, val isWindow: Boolean)
internal data class CaptureSelection(val previousShare: String?, val sources: List<CaptureChoice>)
internal interface RoomVideo {
    @Composable fun Draw(modifier: Modifier, mirror: Boolean)
}
internal interface NativeRtc : AutoCloseable {
    fun devices(): List<List<RoomDevice>>
    val outputPreferenceKey: String? get() = null
    val microphonePreferenceKey: String
    val microphone: LocalMicrophone
    val noiseSuppressionOnSend: Boolean get() = false
    suspend fun startMicrophoneCheck(input: Int, output: Int)
    val hasSourceList: Boolean get() = false
    fun screens(): List<CaptureChoice>
    suspend fun sourceThumbnail(choice: CaptureChoice, size: IntSize): ImageBitmap? = null
    suspend fun authorize(slot: Int) {}
    fun clearAuthorization() {}
    suspend fun start(slot: Int, device: Int, source: CaptureChoice?, previewEnabled: Boolean)
    fun stop(slot: Int)
    fun capturing(slot: Int): Boolean
    fun preview(slot: Int): RoomVideo?
    fun peer(route: FrameRoute, stun: String?): NativePeer
    suspend fun output(index: Int)
    var onCaptureEnded: (Int) -> Unit
}

internal interface NativePeer : AutoCloseable {
    val route: FrameRoute
    val state: String
    fun interrupt()
    fun addSenders(direct: Boolean)
    fun setRelayCamera(enabled: Boolean)
    suspend fun description(offer: Boolean): String
    suspend fun remote(offer: Boolean, sdp: String, direct: Boolean)
    fun bind(sources: Map<String, MediaSource>, playback: Boolean, volumes: Map<String, Int> = emptyMap()): Map<MediaSource, RoomVideo>
    fun setVolumes(volumes: Map<String, Int>)
    fun publish(slots: Set<Int>)
    suspend fun statistics(): List<Map<String, Any?>> = emptyList()
}

internal inline fun <T> NativePeer.withOpenConnection(block: () -> T): T = synchronized(this) {
    check(route.live)
    block()
}

internal suspend fun awaitGathering(complete: () -> Boolean) {
    withTimeout(12_000) { while (!complete()) delay(40) }
}

internal fun roomMediaLines(sdp: String): Map<String, String> {
    require(sdp.length in 1..65536)
    val result = linkedMapOf<String,String>()
    var kind: String? = null
    var mid: String? = null
    fun finish() {
        val media = kind ?: return
        val id = requireNotNull(mid)
        require(result.put(id, media) == null)
    }
    for (line in sdp.lineSequence()) when {
        line.startsWith("m=") -> {
            finish()
            kind = line.substring(2).substringBefore(' ').also { require(it == "audio" || it == "video") }
            mid = null
        }
        line.startsWith("a=mid:") -> {
            require(kind != null && mid == null)
            mid = line.substring(6).also { require(it.isNotBlank() && it.length <= 32) }
        }
    }
    finish()
    require(result.size in 1..192)
    return result
}
