package org.debs.kalog.feature.chat.presentation.media

import dev.onvoid.webrtc.*
import dev.onvoid.webrtc.media.MediaStreamTrack
import dev.onvoid.webrtc.media.MediaStream
import dev.onvoid.webrtc.media.MediaType
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.video.VideoTrack
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.debs.kalog.feature.chat.data.media.MediaSource
import java.util.concurrent.atomic.AtomicBoolean

internal class DesktopPeer(private val rtc: DesktopRtc, override val route: FrameRoute, stun: String?): NativePeer {
    private class Line(val ref: RTCRtpTransceiver) {
        val sender = ref.sender
        val receiver = ref.receiver
        val track: MediaStreamTrack = receiver.track
        val key: String = receiver.id
        var sendSlot: Int? = null
        var sending: MediaStreamTrack? = null
        var video: DesktopVideo? = null
    }
    private val lines = mutableListOf<Line>()
    private val interrupted = AtomicBoolean()
    private val pc = rtc.factory.createPeerConnection(RTCConfiguration().apply {
        iceCandidatePoolSize = 0
        bundlePolicy = RTCBundlePolicy.MAX_BUNDLE
        if (rtc.localServer && !route.direct) portAllocatorConfig.setEnableAnyAddressPorts(true)
        if (stun != null) iceServers = listOf(RTCIceServer().apply { urls = listOf(stun) })
    },object : PeerConnectionObserver {
        override fun onIceCandidate(candidate: RTCIceCandidate) {}
        override fun onTrack(transceiver: RTCRtpTransceiver) {
            val receiver = transceiver.receiver
            val track = receiver.track
            val key = receiver.id
            try {
                track.setEnabled(false)
                receiver.setTransform(protector(null,key))
            } finally { track.dispose(); receiver.dispose(); transceiver.dispose() }
        }
        override fun onAddTrack(receiver: RTCRtpReceiver, streams: Array<out MediaStream>) {
            streams.forEach { it.dispose() }
            receiver.dispose()
        }
        override fun onRemoveTrack(receiver: RTCRtpReceiver) { receiver.dispose() }
    })
    init { pc.setAudioRecording(false); pc.setAudioPlayout(false) }
    @get:Synchronized override val state get() = if (!route.live || interrupted.get()) "CLOSED" else pc.connectionState.name

    private fun protector(slot: Int?, receiver: String?) = object : RTCEncodedFrameTransformer {
        override fun allowsPlaintextObservers() = false
        override fun transform(frame: RTCEncodedFrame) = protect(frame,slot,receiver)
    }

    private fun protect(frame: RTCEncodedFrame, slot: Int?, receiver: String?) {
        val source = if (slot != null && route.canSend(slot)) slot else if (slot == null) route.receive[receiver]?.slot else null
        if (!route.live || source == null || frame.size > 8_388_608) { frame.drop(); return }
        val expected = if (source == 0) "audio/opus" else "video/vp8"
        if (!expected.equals(frame.mimeType,true)) { frame.drop(); return }
        val data = frame.data
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        val result = try { route.transform(slot,receiver,bytes) } finally { bytes.fill(0) }
        if (result == null) frame.drop() else try { frame.setData(result) } finally { result.fill(0) }
    }

    private fun configure(ref: RTCRtpTransceiver, slot: Int?) {
        val line = lines.find { it.ref == ref } ?: Line(ref).also {
            lines += it
            it.track.setEnabled(false)
            it.receiver.setTransform(protector(null,it.key))
            val type = if (it.track.kind == "audio") MediaType.AUDIO else MediaType.VIDEO
            val codec = if (type == MediaType.AUDIO) "opus" else "VP8"
            val caps = rtc.factory.getRtpReceiverCapabilities(type).codecs.filter { cap -> cap.name.equals(codec,true) }
            require(caps.isNotEmpty())
            ref.setCodecPreferences(caps)
        }
        if (line.ref !== ref) ref.dispose()
        if (slot != null && line.sendSlot == null) {
            line.sender.setTransform(protector(slot,null))
            line.sendSlot = slot
        }
    }

    override fun addSenders(direct: Boolean) = withOpenConnection {
        for (slot in 0..2) {
            val init = RTCRtpTransceiverInit().apply {
                direction = if (direct) RTCRtpTransceiverDirection.SEND_RECV else RTCRtpTransceiverDirection.SEND_ONLY
            }
            configure(pc.addTransceiver(if (slot == 0) MediaType.AUDIO else MediaType.VIDEO,init),slot)
        }
    }

    override fun setRelayCamera(enabled: Boolean) = withOpenConnection {
        val camera = lines.single { it.sendSlot == 1 }.ref
        camera.direction = if (enabled) RTCRtpTransceiverDirection.SEND_ONLY else RTCRtpTransceiverDirection.INACTIVE
    }

    private suspend fun set(local: Boolean, desc: RTCSessionDescription) {
        val done = CompletableDeferred<Unit>()
        val observer = object : SetSessionDescriptionObserver {
            override fun onSuccess() { done.complete(Unit) }
            override fun onFailure(error: String) { done.completeExceptionally(IllegalStateException("Media description rejected")) }
        }
        withOpenConnection {
            if (local) pc.setLocalDescription(desc,observer) else pc.setRemoteDescription(desc,observer)
        }
        withTimeout(12_000) { done.await() }
    }
    override suspend fun description(offer: Boolean): String {
        val done = CompletableDeferred<RTCSessionDescription>()
        val observer = object : CreateSessionDescriptionObserver {
            override fun onSuccess(description: RTCSessionDescription) { done.complete(description) }
            override fun onFailure(error: String) { done.completeExceptionally(IllegalStateException("Media negotiation failed")) }
        }
        withOpenConnection {
            if (offer) pc.createOffer(RTCOfferOptions(),observer) else pc.createAnswer(RTCAnswerOptions(),observer)
        }
        set(true,withTimeout(12_000) { done.await() })
        awaitGathering { withOpenConnection { pc.iceGatheringState == RTCIceGatheringState.COMPLETE } }
        return withOpenConnection { pc.localDescription.sdp }
    }
    override suspend fun remote(offer: Boolean, sdp: String, direct: Boolean) {
        val mids = roomMediaLines(sdp).keys.toList()
        withOpenConnection { pc.setAudioPlayout(false) }
        set(false,RTCSessionDescription(if (offer) RTCSdpType.OFFER else RTCSdpType.ANSWER,sdp))
        withOpenConnection {
            for (ref in pc.transceivers) {
                val slot = mids.indexOf(ref.mid)
                if (direct && offer) ref.direction = RTCRtpTransceiverDirection.SEND_RECV
                configure(ref,if (direct && slot in 0..2) slot else null)
            }
        }
    }

    @Synchronized override fun setVolumes(volumes: Map<String, Int>) {
        if (!route.live) return
        val sources = route.receive
        for (line in lines) {
            val source = sources[line.key] ?: continue
            if (source.slot != 0) continue
            val track = line.track as? AudioTrack ?: continue
            track.setVolume((volumes[source.session] ?: defaultParticipantVolume) / 100.0)
        }
    }

    @Synchronized override fun bind(sources: Map<String,MediaSource>, playback: Boolean, volumes: Map<String, Int>): Map<MediaSource,RoomVideo> {
        if (!route.live) return emptyMap()
        val mapped = lines.mapNotNull { line ->
            val src = sources[line.ref.mid] ?: return@mapNotNull null
            if ((src.slot == 0) != (line.track.kind == "audio")) null else line.key to src
        }.toMap()
        route.receive = mapped
        setVolumes(volumes)
        val video = mutableMapOf<MediaSource,RoomVideo>()
        for (line in lines) {
            val src = mapped[line.key]
            line.track.setEnabled(src != null)
            if (src != null && line.track is VideoTrack) {
                val feed = line.video ?: DesktopVideo(line.track).also { line.video = it }
                video[src] = feed
            } else { line.video?.close(); line.video = null }
        }
        pc.setAudioPlayout(playback && mapped.values.any { it.slot == 0 })
        return video
    }

    @Synchronized override fun publish(slots: Set<Int>) {
        if (!route.live) return
        rtc.publishingMicrophone(route, 0 in slots)
        for (line in lines) {
            val slot = line.sendSlot ?: continue
            val next = rtc.track(slot).takeIf { slot in slots }
            if (next !== line.sending) {
                line.sender.replaceTrack(next)
                line.sending = next
                if (slot != 0 && next != null) line.sender.generateKeyFrame()
            }
        }
    }
    override suspend fun statistics(): List<Map<String,Any?>> {
        val done = CompletableDeferred<List<Map<String,Any?>>>()
        withOpenConnection {
            val audio = lines.mapNotNull { line ->
                route.receive[line.key]?.takeIf { it.slot == 0 }?.let { source -> line to source.session }
            }
            val byMid = audio.mapNotNull { (line,id) -> line.ref.mid?.let { it to id } }.toMap()
            val byTrack = audio.associate { (line,id) -> line.track.id to id }
            pc.getStats { report -> done.complete(report.stats.values.mapNotNull { stat ->
                val type = stat.type.name.lowercase().replace('_','-')
                if (type != "inbound-rtp" && type != "candidate-pair") return@mapNotNull null
                val fields = stat.attributes
                val track = fields["trackIdentifier"] as? String
                fields + mapOf("type" to type, "statId" to stat.id,
                    "maydaySession" to (byMid[fields["mid"]] ?: byTrack[track]))
            }) }
        }
        return done.await()
    }
    @Synchronized override fun interrupt() { if (interrupted.compareAndSet(false,true)) pc.close() }
    @Synchronized override fun close() {
        route.live = false
        if (!interrupted.get()) {
            for (line in lines) if (line.sending != null) line.sender.replaceTrack(null)
        }
        interrupt()
        for (line in lines) {
            line.video?.close()
            line.track.dispose(); line.receiver.dispose(); line.sender.dispose(); line.ref.dispose()
        }
        lines.clear()
    }
}
