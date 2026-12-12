package org.debs.kalog.feature.chat.data.profile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.debs.kalog.core.crypto.SessionCrypto
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.crypto.ChatParticipantKey
import org.debs.kalog.feature.chat.data.local.ChatLocalDataSource
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.debs.kalog.feature.chat.data.remote.ChatRemoteDataSource
import org.debs.kalog.feature.chat.data.remote.RemoteSendPayload
import org.debs.kalog.feature.chat.data.remote.RemoteMessage
import org.debs.kalog.feature.chat.data.remote.api.ChatHttpFailure
import org.debs.kalog.feature.chat.data.repository.toChatType
import org.debs.kalog.feature.chat.domain.model.ChatType
import kotlin.io.encoding.Base64

internal class ProfileExchange(
    private val store: ProfileStore,
    private val protocol: ProfileProtocol,
    private val keys: ChatKeyStore,
    private val local: ChatLocalDataSource,
    private val remote: ChatRemoteDataSource,
    private val preferences: ChatPreferencesDataSource,
    private val avatars: AvatarFiles,
    private val inbox: ProfileInbox,
) {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()

    private fun background(block: suspend () -> Unit) {
        work.launch {
            try { lock.withLock { block() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    suspend fun reset() {
        work.coroutineContext.cancelChildren()
        lock.withLock { store.reset() }
    }

    fun invitationAccepted(chat: String, peerId: String? = null) = background {
        if (threadType(chat) == ChatType.Personal) approve(chat, peerId) else requestProfiles(chat)
    }

    suspend fun approve(chat: String, peerId: String? = null) {
        if (!active(chat) || threadType(chat) != ChatType.Personal) return
        val peer = peerId ?: keys.participantsFor(chat).singleOrNull { !it.isCurrentUser }?.userId ?: return
        store.changeOwn {
            if (it.directChats[chat] == peer) it
            else it.copy(directChats = it.directChats + (chat to peer), settingsVersion = nextProfileVersion(it.settingsVersion))
        }
        enter(chat)
    }

    suspend fun forget(chat: String) {
        val own = store.own()
        if (chat in own.directChats) store.changeOwn {
            it.copy(directChats = it.directChats - chat, settingsVersion = nextProfileVersion(it.settingsVersion))
        }
    }

    private fun threadType(chat: String) = local.observeThreads().value.firstOrNull { it.id == chat }?.typeRaw?.toChatType()
    private fun active(chat: String) = local.observeThreads().value.any {
        it.id == chat && it.invitationStatus == "accepted" && it.typeRaw.toChatType() in setOf(ChatType.Personal, ChatType.Group)
    }

    fun enter(chat: String) = background {
        requestProfiles(chat)
    }

    fun memberKeysUpdated(chat: String, user: String?) = background {
        if (preferences.currentOpenedChatId() == chat || chat in store.own().directChats) {
            requestProfiles(chat, user)
        }
    }

    private suspend fun requestProfiles(chat: String, onlyUser: String? = null) {
        if (!active(chat)) return
        val own = store.own()
        val requests = mutableMapOf<String, MutableList<RemoteSendPayload>>()
        for (person in keys.participantsFor(chat)) {
            if (person.isCurrentUser || person.publicKey.isBlank() || onlyUser != null && person.userId != onlyUser) continue
            val peer = store.peer(person.userId)
            if (peer.deniedUntil > profileNow()) continue
            val direct = own.directChats.entries.firstOrNull { it.value == person.userId && active(it.key) &&
                peer.routes[it.key]?.accepted == true }
            val recipient = direct?.let { route -> member(route.key, person.userId) }
            val target = if (recipient == null) chat else direct.key
            val payload = prepareRequest(target, recipient ?: person) ?: continue
            requests.getOrPut(target) { mutableListOf() }.add(payload)
        }
        for ((target, batch) in requests) {
            for (packets in batch.chunked(32)) remote.sendServiceMessage(target, packets)
        }
    }

    private suspend fun member(chat: String, id: String) =
        keys.participantsFor(chat).firstOrNull { it.userId == id && !it.isCurrentUser && it.publicKey.isNotBlank() }

    private suspend fun tag(person: ChatParticipantKey) = Base64.encode(SessionCrypto.sha256(person.publicKey.encodeToByteArray()))

    private suspend fun send(chat: String, person: ChatParticipantKey, type: String, id: String, known: Long = 0,
        profile: SharedProfile? = null) {
        remote.sendServiceMessage(chat, listOf(packet(chat, person, type, id, known, profile)))
    }

    private suspend fun packet(chat: String, person: ChatParticipantKey, type: String, id: String, known: Long,
        profile: SharedProfile? = null): RemoteSendPayload {
        val own = store.own()
        val event = ProfileEvent(type, chat, checkNotNull(keys.currentUserId()), person.userId, id, known,
            direct = own.directChats[chat] == person.userId && threadType(chat) == ChatType.Personal, profile = profile)
        return protocol.seal(event, person.publicKey, own.signingSeed)
    }

    private suspend fun prepareRequest(chat: String, person: ChatParticipantKey, verifyOnly: Boolean = false): RemoteSendPayload? {
        val peer = store.peer(person.userId)
        val route = peer.routes[chat] ?: PeerRoute()
        val rsa = tag(person)
        if (route.rsa.isNotEmpty() && route.rsa != rsa) return null
        val old = route.outgoing
        val now = profileNow()
        val reuse = old?.takeIf { it.rsa == rsa && (!it.verificationOnly || verifyOnly) }
        if (reuse != null && now - reuse.at in 0 until 60_000) return null
        val request = ProfileRequest(SessionCrypto.nonce(24), now, rsa, reuse?.verificationOnly ?: verifyOnly)
        changeRoute(chat, person.userId) { it.copy(outgoing = request) }
        return packet(chat, person, if (request.verificationOnly) "verify" else "ask", request.id, peer.shared?.version ?: 0)
    }

    private suspend fun changeRoute(chat: String, id: String, change: (PeerRoute) -> PeerRoute) =
        store.changePeer(id) { it.copy(routes = it.routes + (chat to change(it.routes[chat] ?: PeerRoute()))) }

    suspend fun enqueue(messages: List<RemoteMessage>) {
        val account = keys.currentUserId() ?: return
        inbox.add(account, messages)
        flush()
    }

    private suspend fun drainInbox(account: String) {
        val done = mutableSetOf<String>()
        val self = keys.selfChatId()
        val refreshed = mutableSetOf<String>()
        for (message in inbox.pending(account).sortedBy { it.chatId != self }) {
            try {
                if (message.chatId != self && !active(message.chatId) && waitingForAcceptance(message.chatId)) continue
                if (active(message.chatId) && message.fromUserId != account && member(message.chatId, message.fromUserId) == null &&
                    message.chatId !in refreshed) {
                    val info = remote.getChatInfo(message.chatId)
                    keys.saveParticipants(info.id, info.users.map { user -> ChatParticipantKey(user.userId,
                        if (user.userId == account) store.own().profile.nickname else store.peer(user.userId).name(user.userId),
                        user.publicKey, user.userId == account) })
                    refreshed.add(message.chatId)
                }
                receive(message)
                done.add(message.id)
            } catch (e: CancellationException) { throw e }
            catch (e: ChatHttpFailure) {
                if (e.code in setOf(400, 403, 404, 410)) done.add(message.id)
            } catch (_: Exception) { }
        }
        inbox.acknowledge(account, done)
    }

    private suspend fun waitingForAcceptance(chat: String): Boolean {
        val thread = local.observeThreads().value.firstOrNull { it.id == chat } ?: return false
        if (thread.invitationStatus != "pending" && thread.invitationStatus != "none") return false
        return keys.participantsFor(chat).any { it.isCurrentUser && it.publicKey.isNotBlank() }
    }

    private suspend fun receive(message: RemoteMessage) {
        val me = keys.currentUserId() ?: return
        if (message.toUserId != me) return
        val self = me == message.fromUserId && message.chatId == keys.selfChatId()
        if (!self && !active(message.chatId)) return
        val privateKey = keys.chatPrivateKeyRef(message.chatId) ?: return
        val (event, signer) = protocol.open(message, privateKey) ?: return
        if (self) {
            applySettings(event, signer)
            return
        }
        val person = member(event.chat, event.from) ?: return
        val peer = store.peer(event.from)
        val route = peer.routes[event.chat] ?: PeerRoute()
        val rsa = tag(person)
        if (peer.signingKey.isNotEmpty() && signer != peer.signingKey || route.rsa.isNotEmpty() && rsa != route.rsa) return
        when (event.type) {
            "ask" -> {
                if (event.request in route.answered) return
                if (route.incoming != event.request) changeRoute(event.chat, event.from) {
                    it.copy(incoming = event.request, known = event.known)
                }
                if (peer.signingKey == signer && route.rsa == rsa) {
                    changeRoute(event.chat, event.from) { it.copy(accepted = event.direct) }
                    answer(event.chat, person)
                } else {
                    send(event.chat, person, "proof", event.request)
                    prepareRequest(event.chat, person, verifyOnly = true)?.let { remote.sendServiceMessage(event.chat, listOf(it)) }
                }
            }
            "verify" -> send(event.chat, person, "verified", event.request)
            "proof", "verified", "same", "deny", "data" -> {
                val pending = route.outgoing ?: return
                if (pending.id != event.request || pending.rsa != rsa || pending.verificationOnly != (event.type == "verified")) return
                if (event.type == "data" && event.profile == null) return
                store.changePeer(event.from) {
                    val updated = route.copy(rsa = rsa, accepted = event.direct,
                        outgoing = if (event.type == "proof") pending else null)
                    it.copy(signingKey = signer, routes = it.routes + (event.chat to updated),
                        shared = if (event.type == "data") newer(it.shared, event.profile) else it.shared,
                        deniedUntil = when (event.type) {
                            "deny" -> profileNow() + 3_600_000
                            "data", "same" -> 0
                            else -> it.deniedUntil
                        })
                }
                if (event.type == "data") prefetch(event.profile?.avatar)
                answer(event.chat, person)
            }
            "push" -> if (peer.signingKey == signer && route.rsa == rsa && route.accepted && event.direct &&
                store.own().directChats[event.chat] == event.from && threadType(event.chat) == ChatType.Personal &&
                event.profile != null && event.profile.version > (peer.shared?.version ?: 0)) {
                store.changePeer(event.from) { it.copy(shared = event.profile, deniedUntil = 0) }
                prefetch(event.profile.avatar)
            }
        }
    }

    private fun prefetch(ref: AvatarRef?) {
        if (ref == null) return
        work.launch {
            try { avatars.load(ref) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    private fun newer(before: SharedProfile?, next: SharedProfile?): SharedProfile? =
        if (next != null && next.version > (before?.version ?: 0)) next else before

    private suspend fun answer(chat: String, person: ChatParticipantKey) {
        val own = store.own()
        val route = store.peer(person.userId).routes[chat] ?: return
        if (route.incoming.isEmpty() || route.rsa != tag(person)) return
        val peer = store.peer(person.userId)
        val friend = own.directChats.any { (directChat, id) ->
            if (id != person.userId || !active(directChat) || threadType(directChat) != ChatType.Personal) false
            else {
                val directRoute = peer.routes[directChat]
                val participant = member(directChat, id)
                directRoute?.accepted == true && participant != null && directRoute.rsa == tag(participant)
            }
        }
        val allowed = own.audience == ProfileAudience.Everyone || own.audience == ProfileAudience.Friends && friend
        val type = when {
            !allowed -> "deny"
            route.known == own.profile.version -> "same"
            else -> "data"
        }
        send(chat, person, type, route.incoming, profile = own.profile.takeIf { type == "data" })
        changeRoute(chat, person.userId) {
            it.copy(incoming = "", answered = (it.answered + route.incoming).takeLast(16))
        }
    }

    suspend fun nicknameChanged() {
        val nick = cleanProfileName(preferences.getNickname())
        store.changeOwn {
            if (it.profile.nickname == nick) it else it.copy(
                profile = it.profile.copy(version = nextProfileVersion(it.profile.version), nickname = nick),
                settingsVersion = nextProfileVersion(it.settingsVersion))
        }
        flush()
    }

    suspend fun setAudience(audience: ProfileAudience) = lock.withLock {
        store.changeOwn {
            if (it.audience == audience) it else it.copy(audience = audience,
                settingsVersion = nextProfileVersion(it.settingsVersion),
                profile = it.profile.copy(version = nextProfileVersion(it.profile.version)))
        }
        flush()
    }

    fun flush() = background {
        val account = keys.currentUserId() ?: return@background
        restoreSettings(account)
        drainInbox(account)
        val own = store.own()
        try { publishSettings(own) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { }
        if (own.audience == ProfileAudience.Nobody) return@background
        for ((chat, id) in own.directChats) {
            if (!active(chat) || threadType(chat) != ChatType.Personal) continue
            val peer = store.peer(id)
            val route = peer.routes[chat] ?: continue
            if (peer.signingKey.isEmpty() || !route.accepted || route.pushed >= own.profile.version) continue
            val person = member(chat, id) ?: continue
            if (route.rsa != tag(person)) continue
            try {
                send(chat, person, "push", SessionCrypto.nonce(24), profile = own.profile)
                changeRoute(chat, id) { it.copy(pushed = own.profile.version) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }

    private suspend fun restoreSettings(account: String) {
        if (!store.own().restoring) return
        val chat = keys.selfChatId()
        val key = chat?.let { keys.selfChatPrivateKeyRef() }
        if (chat != null && key != null) {
            var offset = 0
            var found = false
            while (!found) {
                val page = remote.getMessageHistory(chat, offset, 50)
                for (message in page) {
                    if (message.fromUserId != account || message.toUserId != account || message.chunks.firstOrNull() != "opaque_v1") continue
                    val (event, signer) = protocol.open(message, key) ?: continue
                    if (event.type == "settings" && applySettings(event, signer)) found = true
                }
                if (page.size < 50) break
                offset += page.size
            }
        }
        store.changeOwn { it.copy(restoring = false) }
    }

    private suspend fun publishSettings(own: OwnProfile) {
        if (own.settingsVersion <= own.selfSent) return
        val chat = keys.selfChatId() ?: return
        val key = keys.selfChatPublicKey() ?: return
        val me = checkNotNull(keys.currentUserId())
        val sync = OwnSettings(own.settingsVersion, own.audience, own.profile)
        val event = ProfileEvent("settings", chat, me, me, SessionCrypto.nonce(24), settings = sync)
        remote.sendServiceMessage(chat, listOf(protocol.seal(event, key, own.signingSeed)))
        store.changeOwn { it.copy(selfSent = maxOf(it.selfSent, own.settingsVersion)) }
    }

    private suspend fun applySettings(event: ProfileEvent, signer: String): Boolean {
        val sync = event.settings ?: return false
        val own = store.own()
        if (event.type != "settings" || !sync.profile.valid()) return false
        val seed = Base64.decode(own.signingSeed)
        val trusted = try { Base64.encode(ProfileSigning.publicKey(seed)) == signer } finally { seed.fill(0) }
        if (!trusted) return false
        if (sync.version <= own.settingsVersion) return true
        store.changeOwn { it.copy(profile = sync.profile, audience = sync.audience,
            settingsVersion = sync.version, selfSent = sync.version, pendingAvatar = null) }
        preferences.saveNickname(sync.profile.nickname)
        return true
    }
}
