@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.feature.chat.data.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.bouncycastle.mls.codec.KeyPackage
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.SessionCrypto
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.remote.api.ChatApiService
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException
import java.io.IOException
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

private const val SIGNAL_RETRY_NANOS = 8_000_000_000L

internal class DirectConsent(val peer: String, val revision: Long, val round: Long) {
    val lifetime = Job()
    @Volatile var watchedScreen: String? = null
    var cameraEnabled = false
}

internal enum class RoomJoinStep { ADMISSION, CHAT_KEYS, GROUP_KEYS, CONNECTED }

internal class NativeRoomCall(
    private val chat: String,
    private val room: String,
    private val api: ChatApiService,
    private val keys: ChatKeyStore,
    private val cipher: EncryptionService,
    private val vault: SecureKeyValueStorage,
) {
    private data class Contact(val rsa: String, val fingerprint: String, val label: String, val savedFingerprint: String?)
    private data class Proof(val keyPackage: ByteArray, val epoch: Long)
    private data class Invitation(val epoch: Long, val body: String)
    private val lock = Mutex()
    private val signing = MediaSigningKey()
    @Volatile var joinStep = RoomJoinStep.ADMISSION
        private set
    private var session = ""
    private var account = ""
    private var control = ""
    private var conversation = ""
    private var revision = 0L
    private var version = 0L
    private var mediaGeneration = 0L
    private var retiredRevision = 0L
    private var accepted = 0L
    private var readySent = false
    private var ready = false
    private var round = 0L
    @Volatile private var localConsent: DirectConsent? = null
    private val consent get() = localConsent?.lifetime?.isActive == true
    private val withdrawingConsent get() = localConsent?.lifetime?.isCancelled == true
    private var sequence = 0L
    private var direct = false
    private var screenSequence = 0L
    private var peerWatchSequence = 0L
    @Volatile var requestedRelayScreen: String? = null
        private set
    private var state = JsonObject(emptyMap())
    private var members = emptyList<MlsMember>()
    private var contacts = emptyMap<String, Contact>()
    private var pendingTrust = emptyMap<String, Contact>()
    private var mls: RoomMls? = null
    private var envelopes: RoomEnvelopes? = null
    private val challenges = mutableMapOf<String, String>()
    private val lastChallenge = mutableMapOf<String, Long>()
    private val verified = mutableMapOf<String, Proof>()
    private val commits = linkedMapOf<Long,String>()
    private val invitations = mutableMapOf<String,Invitation>()
    private val lastTransitionSent = mutableMapOf<String, Long>()
    private var lastSyncRequest: Long? = null
    private val seen = mutableSetOf<String>()
    private var transition = emptyMap<String, OutgoingMlsSync?>()
    private var incoming = IncomingMlsSync()
    private val directSignals = mutableListOf<JsonObject>()
    @Volatile private var closed = false
    @Volatile var onMediaInvalidated: ((Long, Long) -> Unit)? = null

    val canRequestDirect get() = localConsent == null

    fun directConsent(peer: String, revision: Long, round: Long) = localConsent?.takeIf {
        it.peer == peer && it.revision == revision && it.round == round && it.lifetime.isActive
    }

    fun interruptDirect() { localConsent?.lifetime?.cancel() }

    private fun invalidateMedia(nextRevision: Long) {
        mediaGeneration++
        ready = false
        direct = false
        directSignals.clear()
        requestedRelayScreen = null
        onMediaInvalidated?.invoke(mediaGeneration, nextRevision)
        interruptDirect()
    }

    private fun base() = buildJsonObject { put("room_id", room); put("session_id", session) }
    private fun revisionBody() = buildJsonObject {
        base().forEach { (k, v) -> put(k, v) }
        put("conversation_id", conversation); put("revision", revision)
    }
    private suspend fun call(path: String, body: JsonObject): JsonObject {
        val raw = api.mediaPost("/api/v1/" + path, body.toString(), true)
        return if (raw.isEmpty()) JsonObject(emptyMap()) else Json.parseToJsonElement(raw).jsonObject
    }

    private suspend fun pinKey(user: String) = mediaPinKey(account,chat,user)
    private val group: RoomMls get() = checkNotNull(mls)
    private fun leader() = members.minWith(compareBy<MlsMember> { it.joined }.thenBy { it.session })
    private fun me() = members.single { it.session == session }
    private fun peer() = members.single { it.session != session }
    private fun sig(vararg parts: Any) = Base64.encode(signing.sign(mediaText(*parts)))

    suspend fun installFrameKeys(frames: RoomFrames, generation: Long, expectedRevision: Long) = lock.withLock {
        if (closed || !ready || accepted != revision || expectedRevision != revision || generation != mediaGeneration)
            throw MediaHttpException(409)
        val roster = group.roster()
        frames.install(mediaGeneration, group.epoch, session, group.senderBits(), roster, group.frameBase())
    }

    suspend fun request(op: String, args: JsonObject): JsonObject {
        if (op == "poll") return poll(args)
        return lock.withLock {
            check(!closed)
            when (op) {
                "open" -> {
                    check(session.isEmpty())
                    account = checkNotNull(keys.currentUserId())
                    conversation = admit().uuid("conversation_id")
                    JsonObject(emptyMap())
                }
                "trust" -> {
                    val candidate = pendingTrust.getValue(args.uuid("user"))
                    check(candidate.fingerprint == args.string("fingerprint") && revision == args.number("revision"))
                    pendingTrust = pendingTrust - args.uuid("user")
                    drive()
                    view(args)
                }
                "consent" -> {
                    if (members.size != 2 || revision != args.number("revision") || round != args.number("round") ||
                        peer().session != args.uuid("peer")) {
                        throw MediaHttpException(409)
                    }
                    if (args.flag("allow")) {
                        if (!ready || localConsent != null) throw MediaHttpException(409)
                        val grant = DirectConsent(peer().session, revision, round)
                        localConsent = grant
                        try { sendConsent(true) } catch (e: Exception) {
                            grant.lifetime.cancel()
                            throw e
                        }
                    } else if (localConsent != null) {
                        val wasReady = ready
                        invalidateMedia(revision)
                        if (wasReady) sendConsent(false)
                    }
                    view(args)
                }
                "rekey" -> {
                    if (!ready || accepted != revision || args.number("revision") != revision) throw MediaHttpException(409)
                    call("media/room/rekey", revisionBody())
                    retiredRevision = revision
                    invalidateMedia(revision + 1)
                    JsonObject(emptyMap())
                }
                "screens" -> {
                    if (!ready || revision != args.number("revision") || direct != args.flag("direct") ||
                        round != args.number("round")) throw MediaHttpException(409)
                    val screen = args["screen"]?.jsonPrimitive?.contentOrNull?.let { Uuid.parse(it).toString() }
                    val selected = args.getValue("watching").jsonObject
                    require(selected.size < 32)
                    val watches = buildJsonObject {
                        for ((id, value) in selected) {
                            if (members.any { it.session == id && id != session }) put(id, Uuid.parse(value.jsonPrimitive.content).toString())
                        }
                    }
                    screenSequence++
                    call("media/room/screens", buildJsonObject {
                        revisionBody().forEach { (k,v) -> put(k,v) }
                        put("sequence",screenSequence)
                        if (screen != null) put("screen_id",screen)
                        put("watching", if (direct) JsonObject(emptyMap()) else watches)
                    })
                    if (direct) send(peer(),"watch", buildJsonObject {
                        put("sequence",screenSequence)
                        put("camera", args.flag("camera"))
                        watches[peer().session]?.let { put("screen", it) }
                    }, round)
                    JsonObject(emptyMap())
                }
                "publish", "subscribe", "answer", "unpublish" -> {
                    if (!ready || revision != args.number("revision") || direct) throw MediaHttpException(409)
                    call("media/rtc/" + op, buildJsonObject {
                        base().forEach { (k,v) -> put(k,v) }
                        if (op == "publish" || op == "answer") put("sdp", args.string("sdp").also { require(it.length in 1..65536) })
                        if (op == "unpublish") put("track_id", args.uuid("track_id"))
                        if (op == "answer") put("negotiation_id", args.uuid("negotiation_id"))
                    })
                }
                "signal" -> {
                    if (!ready || !direct || !consent || members.size != 2 ||
                        args.number("round") != round || args.number("revision") != revision) throw MediaHttpException(409)
                    val type = args.string("type")
                    require(type == "offer" || type == "answer")
                    send(peer(), "direct", buildJsonObject { put("type", type); put("sdp", args.string("sdp").also { require(it.length in 1..24000) }) }, round)
                    JsonObject(emptyMap())
                }
                else -> error("Unsupported room operation")
            }
        }
    }

    private suspend fun admit(): JsonObject {
        var renewed = false
        while (true) {
            control = api.sessions.mediaSessionId()
            try {
                val ticket = call("media/room/join-ticket", buildJsonObject {
                    put("room_id",room); put("sframe",true); put("public_key",Base64.encode(signing.publicBytes))
                })
                check(ticket.uuid("chat_id") == chat && ticket.uuid("room_id") == room && ticket.uuid("user_id") == account)
                val candidate = ticket.uuid("session_id")
                val token = ticket.string("ticket")
                val joined = try {
                    call("media/room/join", buildJsonObject {
                        put("room_id",room); put("session_id",candidate); put("ticket",token)
                        put("signature",sig("aboba/media/join/v1",room,candidate,token))
                    })
                } catch (e: MediaHttpException) {
                    if (e.status != 208 && e.status != 425) throw e
                    null
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                session = candidate
                return joined ?: pollDelivery(candidate, 0).getValue("state").jsonObject
            } catch (e: MediaHttpException) {
                if (e.status != 401 || renewed || session.isNotEmpty()) throw e
                renewed = true
            }
        }
    }

    private suspend fun pollDelivery(mediaSession: String, since: Long): JsonObject {
        suspend fun fetch(version: Long) = call("service/transient/poll", buildJsonObject {
            put("room_id", room)
            put("session_id", mediaSession)
            put("since_version", version)
        })
        return try {
            fetch(since)
        } catch (e: MediaHttpException) {
            if (e.status != 208) throw e
            fetch(0)
        }
    }

    private suspend fun poll(args: JsonObject): JsonObject {
        val (pollSession, since) = lock.withLock {
            check(!closed && session.isNotEmpty())
            val current = api.sessions.mediaSessionId()
            if (current != control) {
                call("media/room/renew", buildJsonObject {
                    base().forEach { (k,v) -> put(k,v) }
                    put("signature", sig("aboba/media/renew/v1",room,conversation,session,current))
                })
                control = current
            }
            val wait = ready && args["wait"]?.jsonPrimitive?.booleanOrNull == true
            session to if (wait) version else 0L
        }
        val delivery = pollDelivery(pollSession, since)
        return lock.withLock {
            check(!closed && keys.currentUserId() == account)
            update(delivery.getValue("state").jsonObject)
            if (withdrawingConsent && ready) {
                invalidateMedia(revision)
                sendConsent(false)
            }
            if (pendingTrust.isEmpty()) {
                val ack = mutableListOf<String>()
                for (e in delivery.array("envelopes")) {
                    val item = e.jsonObject
                    val id = item.uuid("envelope_id")
                    if (id !in seen) {
                        if (seen.size >= 4096) throw MediaResyncRequired()
                        receive(item)
                        seen.add(id)
                    }
                    ack.add(id)
                }
                if (ack.isNotEmpty()) call("service/transient/ack", buildJsonObject {
                    base().forEach { (k,v) -> put(k,v) }
                    put("envelope_ids", JsonArray(ack.map(::JsonPrimitive)))
                })
            }
            drive()
            view(args)
        }
    }

    private suspend fun update(next: JsonObject) {
        val previousWatchRound = round
        val previousWatchRevision = revision
        val conv = next.uuid("conversation_id")
        val rev = next.number("revision")
        val nextVersion = next.number("version")
        val nextRound = next.number("direct_round")
        if (rev <= retiredRevision) throw MediaHttpException(409)
        check((conversation.isEmpty() || conversation == conv) && rev >= revision && nextVersion >= version)
        check(nextRound > 0 && (rev != revision || nextRound >= round))
        if (rev != revision || (ready && !next.flag("media_ready")) ||
            (direct && (nextRound != round || !next.flag("direct_allowed")))) {
            invalidateMedia(rev)
        }
        val rows = next.array("members")
        val roster = rows.map { el -> el.jsonObject.let {
            MlsMember(it.uuid("user_id"), it.uuid("session_id"), it.string("public_key"), it.number("joined_revision"))
        } }
        check(roster.size in 1..32 && roster.all { it.joined in 1..rev && Base64.decode(it.key).size == 32 })
        check(roster.distinctBy { it.user }.size == roster.size && roster.distinctBy { it.session }.size == roster.size)
        val self = roster.single { it.session == session }
        check(self.user == account && self.key == Base64.encode(signing.publicBytes))
        conversation = conv
        if (rev != revision) {
            joinStep = RoomJoinStep.CHAT_KEYS
            val chatInfo = api.getChatInfo(chat)
            check(chatInfo.id == chat && chatInfo.users.single { it.userId == account }.publicKey == keys.chatPublicKey(chat))
            val known = keys.participantsFor(chat).associateBy { it.userId }
            contacts = roster.associate { peer ->
                val rsa = chatInfo.users.single { it.userId == peer.user }.publicKey
                require(rsa.isNotBlank())
                val fp = MessageDigest.getInstance("SHA-256").digest(Base64.decode(rsa)).toHexString()
                val saved = if (peer.user == account) null else vault.getStringOrNull(pinKey(peer.user))
                peer.user to Contact(rsa, fp, known[peer.user]?.displayName.orEmpty(), saved)
            }
            pendingTrust = contacts.filter { (user, contact) ->
                val cached = known[user]?.publicKey
                when {
                    user == account -> false
                    contact.savedFingerprint != null -> contact.savedFingerprint != contact.fingerprint
                    else -> !cached.isNullOrBlank() && cached != contact.rsa
                }
            }
            revision = rev
            members = roster
            invitations.keys.retainAll(roster.map { it.session }.toSet())
            joinStep = RoomJoinStep.GROUP_KEYS
            if (mls == null) {
                mls = RoomMls(chat, room, conv, self, signing)
                envelopes = RoomEnvelopes(cipher, checkNotNull(keys.chatPrivateKeyRef(chat)), signing, chat, room, conv, self)
            }
            ready = false; readySent = false; direct = false; directSignals.clear()
            challenges.clear(); lastChallenge.clear(); verified.clear(); seen.clear(); transition = emptyMap()
            lastTransitionSent.clear(); lastSyncRequest = null; incoming = IncomingMlsSync()
        } else check(roster.toSet() == members.toSet())
        state = next; version = nextVersion
        ready = accepted == rev && readySent && pendingTrust.isEmpty() && next.flag("media_ready")
        if (ready) joinStep = RoomJoinStep.CONNECTED
        if (rev != previousWatchRevision || nextRound != round) {
            interruptDirect()
            localConsent = null
            sequence = 0
            directSignals.clear()
        }
        round = nextRound
        val verifiedDirect = ready && consent && members.size == 2 && next.flag("direct_allowed") && rows.all { row ->
            val data = row.jsonObject
            val signed = data["consent"] as? JsonObject ?: return@all false
            val signer = members.single { it.session == data.uuid("session_id") }
            val other = members.single { it != signer }
            signed.flag("allow") && signed.number("direct_round") == round && signed.number("sequence") > 0 &&
                MediaSigningKey.verify(Base64.decode(signer.key), consentInput(signer, other, signed.number("sequence"), true),
                    Base64.decode(signed.string("signature")))
        }
        if (direct && !verifiedDirect) invalidateMedia(rev)
        direct = verifiedDirect
        requestedRelayScreen = if (ready && !direct && next["screen_requested"]?.jsonPrimitive?.booleanOrNull == true)
            rows.single { it.jsonObject.uuid("session_id") == session }.jsonObject["screen_id"]?.jsonPrimitive?.contentOrNull
        else null
        if (!direct || nextRound != previousWatchRound || revision != previousWatchRevision) {
            localConsent?.watchedScreen = null
            localConsent?.cameraEnabled = false
            peerWatchSequence = 0
        }
        if (!direct) directSignals.clear()
    }

    private suspend fun sendConsent(allow: Boolean) {
        sequence++
        val proof = signing.sign(consentInput(me(), peer(), sequence, allow))
        call("media/room/consent", buildJsonObject {
            revisionBody().forEach { (k,v) -> put(k,v) }; put("other_session", peer().session)
            put("direct_round", round); put("sequence", sequence); put("allow", allow); put("signature", Base64.encode(proof))
        })
    }

    private fun consentInput(from: MlsMember, to: MlsMember, seq: Long, allow: Boolean) = mediaText("aboba/media/consent/v2",
        room, conversation, revision, group.epoch, Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(group.transcript()),
        from.session, to.session, round, seq, allow)

    private suspend fun send(to: MlsMember, type: String, data: JsonObject, directRound: Long = 0L) {
        val grant = if (directRound == 0L) null else {
            directConsent(to.session, revision, directRound) ?: throw MediaHttpException(409)
        }
        val id = Uuid.random().toString()
        val sealed = checkNotNull(envelopes).seal(revision,id,to,contacts.getValue(to.user).rsa,type,data,directRound)
        if (grant != null && !grant.lifetime.isActive) throw MediaHttpException(409)
        call("service/transient/send", buildJsonObject {
            revisionBody().forEach { (k,v) -> put(k,v) }
            put("envelope_id",id); put("to",to.user); put("to_session",to.session); put("data",sealed)
            if (directRound != 0L) { put("direct",true); put("direct_round",directRound) }
        })
    }

    private suspend fun receive(item: JsonObject) {
        val from = members.singleOrNull { it.session == item.uuid("from_session") && it.user == item.uuid("from") }
            ?: return
        if (from.session == session) return
        val wireRound = item["direct_round"]?.jsonPrimitive?.longOrNull ?: 0L
        if (wireRound != 0L && (!direct || round != wireRound)) return
        val (kind, data) = try { checkNotNull(envelopes).open(revision, item.uuid("envelope_id"), from, item.string("data"),wireRound) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { return }
        when (kind) {
            "challenge" -> {
                val nonce = data.string("nonce")
                require(nonce.length == 43 && wireRound == 0L)
                send(from, "proof", buildJsonObject {
                    put("nonce",nonce); put("kp",Base64.encode(group.keyPackage()))
                    put("epoch",if (group.hasGroup) group.epoch else 0L)
                })
            }
            "proof" -> if (wireRound == 0L && data.string("nonce") == challenges[from.session]) {
                val kp = Base64.decode(data.string("kp"))
                require(kp.size in 1..8192)
                val epoch = data.number("epoch")
                require(epoch in 0..revision)
                verified[from.session] = Proof(kp,epoch)
            }
            "rejoin" -> if (from == leader() && wireRound == 0L && from.session in verified) throw MediaResyncRequired()
            "sync-request" -> if (wireRound == 0L && from.session in transition) {
                val transfer = transition[from.session]
                val part = data["part"]?.jsonPrimitive?.intOrNull ?: 0
                val last = lastTransitionSent[from.session]
                if (transfer?.advance(part) == true ||
                    (part == (transfer?.part ?: 0) && last != null && System.nanoTime() - last >= SIGNAL_RETRY_NANOS)) {
                    lastTransitionSent.remove(from.session)
                }
            }
            "sync", "sync-part" -> {
                if (from != leader() || accepted == revision || wireRound != 0L) return
                if (verified.size != members.size - 1) return
                if (kind == "sync-part") {
                    val previous = incoming.nextPart
                    val complete = incoming.append(data) { welcome, body ->
                        if (welcome) {
                            if (group.hasGroup) throw MediaResyncRequired()
                            group.welcome(Base64.decode(body))
                        } else {
                            if (!group.hasGroup || group.epoch >= revision) throw MediaResyncRequired()
                            applyCommit(body)
                        }
                    }
                    if (incoming.nextPart != previous) lastSyncRequest = null
                    if (!complete) return
                } else {
                    if (incoming.nextPart != 0) return
                    val welcome = data["welcome"]?.jsonPrimitive?.content
                    if (!group.hasGroup && welcome != null) group.welcome(Base64.decode(welcome))
                    val chain = data.array("commits")
                    if (!group.hasGroup || chain.size > 64 || group.epoch + chain.size != revision) throw MediaResyncRequired()
                    for (entry in chain) applyCommit(entry.jsonPrimitive.content)
                }
                group.verifyRoster(members)
                check(group.epoch == revision)
                accepted = revision
            }
            "watch" -> if (direct && wireRound == round && from == peer()) {
                val order = data.number("sequence")
                if (order > peerWatchSequence) {
                    peerWatchSequence = order
                    localConsent?.cameraEnabled = data["camera"] == JsonPrimitive(true)
                    localConsent?.watchedScreen = data["screen"]?.jsonPrimitive?.contentOrNull?.let { Uuid.parse(it).toString() }
                }
            }
            "direct" -> if (direct && wireRound == round && from == peer() && directSignals.size < 8) directSignals.add(data)
        }
    }

    private suspend fun drive() {
        if (pendingTrust.isNotEmpty() || closed) return
        val others = members.filter { it.session != session }
        for (peer in others) {
            if (peer.session in verified) continue
            val now = System.nanoTime()
            val last = lastChallenge[peer.session]
            if (last == null || now - last >= SIGNAL_RETRY_NANOS) {
                val nonce = challenges.getOrPut(peer.session) { SessionCrypto.nonce(32) }
                send(peer,"challenge",buildJsonObject { put("nonce",nonce) })
                lastChallenge[peer.session] = now
            }
        }
        if (verified.size != others.size) return
        val coordinator = leader()
        if (accepted != revision && coordinator.session != session) {
            val last = lastSyncRequest
            if (last == null || System.nanoTime() - last >= SIGNAL_RETRY_NANOS) {
                send(coordinator, "sync-request", buildJsonObject { put("part", incoming.nextPart) })
                lastSyncRequest = System.nanoTime()
            }
        }
        if (coordinator.session == session && accepted != revision) {
            if (!group.hasGroup) group.create()
            val existing = group.roster().keys
            val add = mutableMapOf<String, KeyPackage>()
            for (peer in others) {
                if (peer.session in existing) continue
                val proof = verified.getValue(peer.session)
                val kp = if (proof.epoch == 0L) group.readPackage(proof.keyPackage, peer) else null
                if (kp == null) {
                    val last = lastTransitionSent[peer.session]
                    if (last == null || System.nanoTime() - last >= SIGNAL_RETRY_NANOS) {
                        send(peer, "rejoin", JsonObject(emptyMap()))
                        lastTransitionSent[peer.session] = System.nanoTime()
                    }
                    return
                }
                add[peer.session] = kp
            }
            if (revision - group.epoch !in 1..64) throw MediaResyncRequired()
            while (group.epoch < revision - 1) rememberCommit(Base64.encode(group.advance()))
            val (commit, welcome) = group.commit(members,add)
            rememberCommit(Base64.encode(commit))
            if (welcome != null) {
                val invite = Invitation(group.epoch,Base64.encode(welcome))
                add.keys.forEach { invitations[it] = invite }
            }
            transition = others.associate { peer ->
                val have = verified.getValue(peer.session).epoch
                val invite = if (have == 0L) invitations[peer.session] else null
                val start = invite?.epoch ?: have
                val chain = start + 1..revision
                val transfer = if (start == 0L || start > revision || chain.any { it !in commits }) null
                    else OutgoingMlsSync(invite?.body, chain.map(commits::getValue))
                peer.session to transfer
            }
            accepted = revision
        }
        for (peer in others) {
            if (peer.session in transition && peer.session !in lastTransitionSent) {
                val message = transition[peer.session]?.message() ?: ("rejoin" to JsonObject(emptyMap()))
                send(peer, message.first, message.second)
                lastTransitionSent[peer.session] = System.nanoTime()
            }
        }
        if (accepted == revision && !readySent) {
            group.verifyRoster(members)
            rememberVerifiedKeys()
            call("media/room/ready", buildJsonObject {
                revisionBody().forEach { (k,v) -> put(k,v) }
                put("epoch",group.epoch); put("transcript",Base64.encode(group.transcript()))
            })
            readySent = true
        }
    }

    private suspend fun rememberVerifiedKeys() {
        for ((user, contact) in contacts) {
            if (user == account || contact.savedFingerprint == contact.fingerprint) continue
            val key = pinKey(user)
            val current = vault.getStringOrNull(key)
            if (current == contact.fingerprint) continue
            check(current == contact.savedFingerprint)
            vault.putString(key, contact.fingerprint)
        }
    }

    private fun applyCommit(body: String) {
        group.applyCommit(Base64.decode(body))
        rememberCommit(body)
    }

    private fun rememberCommit(body: String) {
        commits[group.epoch] = body
        if (commits.size > 64) commits.remove(commits.keys.first())
    }

    private fun view(args: JsonObject) = buildJsonObject {
        put("session",session); put("revision",revision); put("version",version); put("round",round)
        put("generation", mediaGeneration)
        put("ready",ready); put("direct",direct); put("consent",consent); put("pair",members.size == 2)
        put("screenRequested",state["screen_requested"]?.jsonPrimitive?.booleanOrNull == true)
        if (direct) api.directStunUrl(state["direct_stun_port"]?.jsonPrimitive?.intOrNull ?: 0)?.let { put("stun",it) }
        localConsent?.watchedScreen?.let { put("peerWatch",it) }
        if (direct) put("peerCamera", localConsent?.cameraEnabled == true)
        put("selfFingerprint",contacts.getValue(account).fingerprint)
        if (members.size == 2) { put("peer",peer().session); put("offerer",leader().session == session) }
        val screens = state.array("members").associate { it.jsonObject.uuid("session_id") to it.jsonObject["screen_id"] }
        put("members",JsonArray(members.map { buildJsonObject {
            put("user",it.user); put("session",it.session); put("name",contacts.getValue(it.user).label.ifBlank { it.user.take(8) })
            screens[it.session]?.let { id -> put("screen",id) }
        } }))
        put("trust",JsonArray(pendingTrust.map { (id, info) -> buildJsonObject {
            put("user",id); put("name",info.label.ifBlank { id.take(8) }); put("fingerprint",info.fingerprint)
        } }))
        put("tracks",state.array("tracks"))
        if (args["drain"]?.jsonPrimitive?.booleanOrNull == true) {
            put("signals",JsonArray(directSignals.toList())); directSignals.clear()
        }
    }

    suspend fun close() {
        closed = true
        interruptDirect()
        val leave = lock.withLock {
            val body = if (session.isEmpty() || conversation.isEmpty()) null else buildJsonObject {
                base().forEach { (k,v) -> put(k,v) }
                put("conversation_id",conversation)
                put("signature",sig("aboba/media/leave/v1",room,conversation,session))
            }
            interruptDirect()
            ready = false; direct = false; localConsent = null; requestedRelayScreen = null
            mls?.close(); mls = null; envelopes = null; signing.close()
            verified.values.forEach { it.keyPackage.fill(0) }; verified.clear(); challenges.clear(); directSignals.clear()
            invitations.clear(); commits.clear()
            transition = emptyMap(); incoming = IncomingMlsSync(); state = JsonObject(emptyMap()); session = ""
            body
        }
        onMediaInvalidated = null
        if (leave != null) try { withTimeoutOrNull(9000) { call("media/room/leave", leave) } }
        catch (e: CancellationException) { throw e } catch (_: MediaHttpException) { }
    }
}

internal class MediaResyncRequired : Exception()

