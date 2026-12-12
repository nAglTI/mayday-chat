package org.debs.kalog.feature.chat.presentation.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.debs.kalog.feature.chat.data.media.MediaSource
import org.webrtc.*
import org.webrtc.MediaStreamTrack.MediaType
import org.webrtc.RtpTransceiver.RtpTransceiverDirection as Direction
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidPeer(private val rtc: AndroidRtc, override val route: FrameRoute, stun: String?): NativePeer {
    private data class Line(val ref: RtpTransceiver, val slot: Int?, val key: String, var video: AndroidVideo? = null,
                            var sending: MediaStreamTrack? = null)
    private var lines = mutableListOf<Line>()
    private val closed = AtomicBoolean()
    private val pc = requireNotNull(rtc.factory.createPeerConnection(
        PeerConnection.RTCConfiguration(stun?.let { listOf(PeerConnection.IceServer.builder(it).createIceServer()) }.orEmpty()).apply {
            iceCandidatePoolSize = 0
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            cryptoOptions = CryptoOptions.builder().setRequireFrameEncryption(true).createCryptoOptions()
        },object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(value: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(candidate: IceCandidate) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
        }))
    init { pc.setAudioRecording(false); pc.setAudioPlayout(false) }
    @get:Synchronized override val state get() = if (!route.live || closed.get()) "CLOSED" else pc.connectionState().name

    private fun configure(t: RtpTransceiver, slot: Int?) {
        val recv = t.receiver
        val id = recv.id()
        recv.track()?.setEnabled(false)
        AndroidFrameTransform(route,null,id).attach(recv)
        if (slot != null) AndroidFrameTransform(route,slot,null).attach(t.sender)
        val type = t.mediaType
        val codec = if (type == MediaType.MEDIA_TYPE_AUDIO) "opus" else "VP8"
        val caps = rtc.factory.getRtpReceiverCapabilities(type).codecs.filter { it.name.equals(codec,true) }
        require(caps.isNotEmpty())
        t.setCodecPreferences(caps).throwError()
        lines += Line(t,slot,id)
    }

    override fun addSenders(direct: Boolean) = withOpenConnection {
        val direction = if (direct) Direction.SEND_RECV else Direction.SEND_ONLY
        for (slot in 0..2) configure(pc.addTransceiver(if (slot == 0) MediaType.MEDIA_TYPE_AUDIO else MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(direction)),slot)
    }
    override fun setRelayCamera(enabled: Boolean) = withOpenConnection {
        val camera = lines.single { it.slot == 1 }.ref
        check(camera.setDirection(if (enabled) Direction.SEND_ONLY else Direction.INACTIVE))
    }

    private class Observer : SdpObserver {
        val created = CompletableDeferred<SessionDescription>()
        val set = CompletableDeferred<Unit>()
        override fun onCreateSuccess(desc: SessionDescription) { created.complete(desc) }
        override fun onSetSuccess() { set.complete(Unit) }
        override fun onCreateFailure(error: String) { created.completeExceptionally(IllegalStateException("Media negotiation failed")) }
        override fun onSetFailure(error: String) { set.completeExceptionally(IllegalStateException("Media description rejected")) }
    }
    override suspend fun description(offer: Boolean): String {
        val observer = Observer()
        withOpenConnection {
            if (offer) pc.createOffer(observer,MediaConstraints()) else pc.createAnswer(observer,MediaConstraints())
        }
        val description = withTimeout(12_000) { observer.created.await() }
        withOpenConnection { pc.setLocalDescription(observer,description) }
        withTimeout(12_000) { observer.set.await() }
        awaitGathering { withOpenConnection { pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE } }
        return withOpenConnection { pc.localDescription.description }
    }
    override suspend fun remote(offer: Boolean, sdp: String, direct: Boolean) {
        val mids = roomMediaLines(sdp).keys.toList()
        val observer = Observer()
        withOpenConnection {
            pc.setAudioPlayout(false)
            pc.setRemoteDescription(observer,SessionDescription(if (offer) SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER,sdp))
        }
        withTimeout(12_000) { observer.set.await() }
        withOpenConnection {
            lines.forEach { it.video?.close() }
            lines.clear()
            for (t in pc.transceivers) {
                val slot = mids.indexOf(t.mid)
                if (direct && offer) check(t.setDirection(Direction.SEND_RECV))
                configure(t, if ((direct || !offer) && slot in 0..2) slot else null)
            }
        }
    }
    @Synchronized override fun setVolumes(volumes: Map<String, Int>) {
        if (!route.live) return
        val sources = route.receive
        for (line in lines) {
            val source = sources[line.key] ?: continue
            if (source.slot != 0) continue
            val track = line.ref.receiver.track() as? AudioTrack ?: continue
            track.setVolume((volumes[source.session] ?: defaultParticipantVolume) / 100.0)
        }
    }

    @Synchronized override fun bind(sources: Map<String,MediaSource>, playback: Boolean, volumes: Map<String, Int>): Map<MediaSource,RoomVideo> {
        if (!route.live) return emptyMap()
        val mapped = lines.mapNotNull { line ->
            val src = sources[line.ref.mid] ?: return@mapNotNull null
            if ((src.slot == 0) != (line.ref.mediaType == MediaType.MEDIA_TYPE_AUDIO)) null else line.key to src
        }.toMap()
        route.receive = mapped
        setVolumes(volumes)
        val result = mutableMapOf<MediaSource,RoomVideo>()
        for (line in lines) {
            val source = mapped[line.key]
            val track = line.ref.receiver.track()
            track?.setEnabled(source != null)
            if (source != null && track is VideoTrack) {
                val feed = line.video ?: AndroidVideo(track,rtc.egl.eglBaseContext).also { line.video = it }
                result[source] = feed
            } else { line.video?.close(); line.video = null }
        }
        pc.setAudioPlayout(playback && mapped.values.any { it.slot == 0 })
        return result
    }

    @Synchronized override fun publish(slots: Set<Int>) {
        if (!route.live) return
        rtc.publishingMicrophone(route, 0 in slots)
        pc.setAudioRecording(0 in slots)
        for (line in lines) {
            val slot = line.slot ?: continue
            val next = rtc.track(slot).takeIf { slot in slots }
            if (line.sending !== next) {
                check(line.ref.sender.setTrack(next,false))
                line.sending = next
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
            val byTrack = audio.mapNotNull { (line,id) -> line.ref.receiver.track()?.id()?.let { it to id } }.toMap()
            pc.getStats { report -> done.complete(report.statsMap.values.mapNotNull { stat ->
                val type = stat.type
                if (type != "inbound-rtp" && type != "candidate-pair") return@mapNotNull null
                val fields = stat.members
                val track = fields["trackIdentifier"] as? String
                fields + mapOf("type" to type, "statId" to stat.id,
                    "maydaySession" to (byMid[fields["mid"]] ?: byTrack[track]))
            }) }
        }
        return done.await()
    }
    @Synchronized override fun interrupt() { if (closed.compareAndSet(false,true)) pc.close() }
    @Synchronized override fun close() {
        route.live = false
        interrupt()
        lines.forEach { it.video?.close() }
        lines.clear()
        pc.dispose()
    }
}
