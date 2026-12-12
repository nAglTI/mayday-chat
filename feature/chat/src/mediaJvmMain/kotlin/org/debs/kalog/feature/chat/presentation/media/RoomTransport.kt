package org.debs.kalog.feature.chat.presentation.media

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.debs.kalog.feature.chat.data.media.*
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException

internal class RoomTransport(private val rtc: NativeRtc, val frames: RoomFrames, private val controller: NativeRoomCall,
                             private val volumes: ParticipantVolumes) {
    private var publisher: NativePeer? = null
    private var relayCameraActive = false
    private var subscriber: NativePeer? = null
    private var direct: NativePeer? = null
    private var directRevocation: DisposableHandle? = null
    private var downId = ""
    private var bindings = emptyMap<String,String>()
    private var lastOffer = ""
    private var lastScreen = ""
    private var announcedScreens = false
    private var lastTracks = ""
    @Volatile var retryingRelay = false
        private set
    private var retryRelayAfter = 0L
    private var publisherWaitingSince: Long? = null
    private var lastGeneration = -1L
    private var directRound = -1L
    private var usingDirect = false
    private var directSince = 0L
    private var remoteLines = emptyMap<String,String>()
    var playbackEnabled = true
    var checkingMicrophone = false
    var remoteVideo = emptyMap<MediaSource,RoomVideo>()
        private set

    private fun stop(peer: NativePeer?) { peer?.let { it.route.live = false; it.close() } }
    private fun stopDirect() {
        directRevocation?.dispose()
        directRevocation = null
        stop(direct)
        direct = null
        lastOffer = ""
        remoteLines = emptyMap()
    }

    private fun pauseRelay() {
        publisher?.let { it.route.send = emptySet(); it.publish(emptySet()) }
        subscriber?.bind(emptyMap(), playback = false)
        remoteVideo = emptyMap()
        lastTracks = ""
        lastScreen = ""
    }
    private fun stopRelay() {
        stop(publisher); publisher = null
        stop(subscriber); subscriber = null
        publisherWaitingSince = null
        downId = ""; lastTracks = ""; bindings = emptyMap()
        remoteVideo = emptyMap()
        retryingRelay = false
    }

    fun close() {
        stopDirect()
        stopRelay()
    }

    fun detach(slot: Int) {
        for (peer in listOfNotNull(publisher,direct)) {
            val slots = peer.route.send - slot
            peer.route.send = slots
            if (peer.route.live) peer.publish(slots)
        }
    }

    private fun hasAudience(s: JsonObject) = s.rows("members").any { it.str("session") != s.str("session") }

    private fun sendSlots(s: JsonObject, screen: String?): Set<Int> {
        if (!hasAudience(s)) return emptySet()
        val owner = s.rows("members").firstOrNull { it.str("session") == s.str("session") }
        val wanted = screen != null && owner?.str("screen") == screen &&
            (if (s.on("direct")) s.str("peerWatch") == screen else s.on("screenRequested"))
        return (0..2).filter { rtc.capturing(it) && (it != 0 || !checkingMicrophone) && (it != 2 || wanted) && frames.active() }.toSet()
    }

    private fun needsSubscriber(s: JsonObject) = s.rows("tracks").any {
        it.str("session_id") != s.str("session") && (it.num("source_mline") != 2L || it.str("session_id") in frames.watches)
    }

    fun connected(s: JsonObject, screen: String?, states: Pair<String,String>): Boolean {
        if (s.on("direct")) return states.first == "CONNECTED"
        if (!hasAudience(s)) return true
        val send = sendSlots(s,screen).isNotEmpty()
        val receive = needsSubscriber(s)
        return (!send && !receive) || (!retryingRelay && (!send || states.first == "CONNECTED") &&
            (!receive || states.second == "CONNECTED"))
    }

    fun attachLocal(s: JsonObject, screen: String?) {
        val peer = (if (s.on("direct")) direct else publisher) ?: return
        val slots = sendSlots(s,screen)
        peer.route.generation = s.num("generation")
        peer.route.screen = screen
        peer.route.send = slots
        peer.publish(slots)
    }

    private fun sources(s: JsonObject): Map<String,MediaSource> {
        val members = s.rows("members").associate { it.str("session") to it }
        fun source(id: String, slot: Int): MediaSource? {
            val person = members[id] ?: return null
            if (id == s.str("session") || slot !in 0..2) return null
            if (slot == 1 && s.on("direct") && !s.on("peerCamera")) return null
            val screen = person.str("screen").ifEmpty { null }
            if (slot == 2 && (screen == null || frames.watches[id] != screen)) return null
            return MediaSource(id,slot,if (slot == 2) screen else null)
        }
        if (s.on("direct")) return remoteLines.keys.mapIndexedNotNull { slot, mid -> source(s.str("peer"),slot)?.let { mid to it } }.toMap()
        val tracks = s.rows("tracks").associateBy { it.str("track_id") }
        return bindings.mapNotNull { (mid,id) ->
            val t = tracks[id] ?: return@mapNotNull null
            val slot = t["source_mline"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            if (t.str("kind") != (if (slot == 0) "audio" else "video")) return@mapNotNull null
            source(t.str("session_id"),slot)?.let { mid to it }
        }.toMap()
    }

    private suspend fun call(op: String, s: JsonObject, more: JsonObjectBuilder.() -> Unit = {}) =
        controller.request(op,buildJsonObject { put("revision",s.number("revision")); more() })

    suspend fun update(s: JsonObject, screen: String?, onBindingsChanged: () -> Unit) {
        val gen = s.number("generation")
        val directMode = s.on("direct")
        val round = s.num("round")
        if (gen != lastGeneration || directMode != usingDirect || round != directRound) {
            stopDirect()
            pauseRelay()
            lastGeneration = gen
            directRound = round
            usingDirect = directMode
            retryingRelay = false
        }
        if (!s.on("ready") || !frames.active(gen)) { stopDirect(); pauseRelay(); return }
        refreshBindings(s)
        onBindingsChanged()
        if (announcedScreens || screen != null || frames.watches.isNotEmpty() || directMode) {
            val announcement = buildJsonObject {
                put("revision",s.number("revision")); put("round",s.number("round")); put("direct",directMode)
                if (directMode) put("camera", rtc.capturing(1))
                screen?.let { put("screen", it) }
                put("watching",buildJsonObject { frames.watches.forEach { (id,v) -> put(id,v) } })
            }
            if (lastScreen != announcement.toString()) {
                announcedScreens = true
                controller.request("screens",announcement)
                lastScreen = announcement.toString()
            }
        }
        if (!hasAudience(s)) {
            if (publisher != null || subscriber != null) stopRelay()
            retryingRelay = false
            return
        }
        if (!frames.active(gen)) return
        if (directMode) {
            updateDirect(s)
            attachLocal(s,screen)
            refreshBindings(s)
            return
        }
        if (retryingRelay && System.nanoTime() - retryRelayAfter < 0) return
        try {
            withTimeout(25_000) { updateRelay(s,screen) }
            attachLocal(s,screen)
            refreshBindings(s)
            retryingRelay = false
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is MediaHttpException && e.status in listOf(401,403,404,410)) throw e
            retryingRelay = true
            retryRelayAfter = System.nanoTime() + 2_000_000_000L
        }
    }

    fun pauseOutput() { (direct ?: subscriber)?.bind(emptyMap(), playback = false) }

    private fun sessionVolumes(s: JsonObject): Map<String, Int> {
        val levels = volumes.levels.value
        if (levels.isEmpty()) return emptyMap()
        return s.rows("members").mapNotNull { member ->
            levels[member.str("user")]?.let { member.str("session") to it }
        }.toMap()
    }

    fun refreshVolumes(s: JsonObject) {
        (if (s.on("direct")) direct else subscriber)?.setVolumes(sessionVolumes(s))
    }

    fun refreshBindings(s: JsonObject) {
        val peer = if (s.on("direct")) direct else subscriber
        peer?.route?.generation = s.num("generation")
        remoteVideo = peer?.bind(sources(s), playbackEnabled && !checkingMicrophone, sessionVolumes(s)).orEmpty()
    }

    private suspend fun updateRelay(s: JsonObject, screen: String?) {
        val slots = sendSlots(s,screen)
        val sending = slots.isNotEmpty()
        val camera = 1 in slots
        val state = publisher?.state
        val now = System.nanoTime()
        if (!sending || state == "CONNECTED") publisherWaitingSince = null
        else if (publisherWaitingSince == null) publisherWaitingSince = now
        val stalled = publisherWaitingSince?.let { now - it >= 20_000_000_000L } == true
        val newPublisher = sending && (publisher == null || state == "FAILED" || state == "CLOSED" || stalled)
        if (newPublisher) {
            stop(publisher)
            publisher = null
            publisher = rtc.peer(FrameRoute(frames) { it == controller.requestedRelayScreen },null)
        }
        val upstream = publisher
        if (upstream != null && (newPublisher || camera != relayCameraActive)) {
            try {
                if (newPublisher) upstream.addSenders(false)
                upstream.setRelayCamera(camera)
                attachLocal(s,screen)
                val offer = upstream.description(true)
                val answer = call("publish",s) { put("sdp",offer) }
                upstream.remote(false,answer.str("sdp"),false)
                relayCameraActive = camera
                if (newPublisher) publisherWaitingSince = System.nanoTime()
            } catch (e: Exception) { stop(upstream); publisher = null; throw e }
        }
        if (!camera) {
            val track = s.rows("tracks").firstOrNull {
                it.str("session_id") == s.str("session") && it.str("kind") == "video" && it.num("source_mline") == 1L
            }
            if (track != null) call("unpublish",s) { put("track_id",track.str("track_id")) }
        }
        if (subscriber == null && !needsSubscriber(s)) return
        val stamp = "${s["version"]}:${s["tracks"]}:${frames.watches}"
        if (stamp == lastTracks && subscriber?.state !in setOf("FAILED","CLOSED")) return
        repeat(3) {
            val answer = call("subscribe",s)
            val offer = answer.str("sdp")
            if (offer.isEmpty()) { lastTracks = stamp; return }
            if (downId != answer.str("connection_id") || subscriber == null) {
                stop(subscriber)
                subscriber = rtc.peer(FrameRoute(frames),null)
                downId = answer.str("connection_id")
            }
            val conn = checkNotNull(subscriber)
            bindings = (answer["bindings"] as? JsonObject).orEmpty().mapValues { it.value.jsonPrimitive.content }
            conn.remote(true,offer,false)
            refreshBindings(s)
            val sdp = conn.description(false)
            call("answer",s) { put("negotiation_id",answer.str("negotiation_id")); put("sdp",sdp) }
        }
        lastTracks = ""
    }

    private suspend fun updateDirect(s: JsonObject) {
        val grant = controller.directConsent(s.str("peer"), s.num("revision"), s.num("round")) ?: return
        val signals = s.rows("signals")
        if (direct != null && signals.isEmpty()) return
        try {
            coroutineScope {
                val negotiation = coroutineContext.job
                val cancel = grant.lifetime.invokeOnCompletion { negotiation.cancel() }
                try {
                    ensureActive()
                    negotiateDirect(s, grant, signals)
                } finally { cancel.dispose() }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (grant.lifetime.isActive) throw e
        }
    }

    private suspend fun negotiateDirect(s: JsonObject, grant: DirectConsent, signals: List<JsonObject>) {
        val generation = s.num("generation")
        fun allowed() = grant.lifetime.isActive && frames.active(generation)
        suspend fun signal(type: String, data: String) {
            if (allowed()) call("signal",s) { put("round",grant.round); put("type",type); put("sdp",data) }
        }
        if (!allowed()) return
        if (direct == null) {
            val route = FrameRoute(frames,grant.lifetime) { grant.watchedScreen == it }
            val conn = rtc.peer(route, s.str("stun").ifEmpty { null })
            directRevocation = grant.lifetime.invokeOnCompletion {
                route.live = false
                conn.interrupt()
            }
            direct = conn
            if (!allowed()) { stopDirect(); return }
            directSince = System.nanoTime()
            if (s.on("offerer")) {
                conn.addSenders(true)
                signal("offer",conn.description(true))
            }
        }
        val conn = checkNotNull(direct)
        for (msg in signals) {
            val offer = msg.str("type") == "offer"
            val sdp = msg.str("sdp")
            if (!allowed()) return
            if (offer == s.on("offerer") || sdp == lastOffer) continue
            remoteLines = roomMediaLines(sdp)
            require(remoteLines.values.toList() == listOf("audio","video","video"))
            conn.remote(offer,sdp,true)
            if (offer && allowed()) signal("answer",conn.description(false))
            lastOffer = sdp
        }
    }

    fun directFailed(): Boolean {
        val conn = direct ?: return false
        if (conn.state == "CONNECTED") directSince = System.nanoTime()
        return !conn.route.live || conn.state == "FAILED" ||
            (conn.state != "CONNECTED" && System.nanoTime() - directSince > 20_000_000_000L)
    }

    fun states(): Pair<String,String> = (direct ?: publisher)?.state.orEmpty() to (direct ?: subscriber)?.state.orEmpty()

    suspend fun reports() = listOfNotNull(direct ?: publisher, if (direct == null) subscriber else null)
        .flatMap { it.statistics() }
}

internal fun JsonObject.str(name: String) = this[name]?.jsonPrimitive?.contentOrNull.orEmpty()
internal fun JsonObject.on(name: String) = this[name]?.jsonPrimitive?.booleanOrNull == true
internal fun JsonObject.rows(name: String) = (this[name] as? JsonArray).orEmpty().map { it.jsonObject }
