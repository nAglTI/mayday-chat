@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.feature.chat.data.profile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal enum class ProfileAudience { Friends, Everyone, Nobody }

@Serializable
internal data class AvatarRef(val id: String, val key: String) {
    fun valid() = id.length == 36 && Uuid.parseOrNull(id)?.toString() == id && key.length == 44 &&
        runCatching { Base64.decode(key).size == 32 }.getOrDefault(false)
}

@Serializable
internal data class SharedProfile(val version: Long = 1, val nickname: String = "", val avatar: AvatarRef? = null) {
    fun valid() = version > 0 && nickname.length <= 80 && nickname == cleanProfileName(nickname) && avatar?.valid() != false
}

internal fun cleanProfileName(value: String) = value.trim().filterNot {
    it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}.take(80).trim()

@Serializable
internal data class AvatarSlot(val id: String, val seed: String, val registered: Boolean = false)

@Serializable
internal data class PendingAvatar(val before: String, val next: AvatarRef?)

@Serializable
internal data class OwnProfile(
    val signingSeed: String,
    val audience: ProfileAudience = ProfileAudience.Friends,
    val profile: SharedProfile = SharedProfile(),
    val slot: AvatarSlot? = null,
    val pendingAvatar: PendingAvatar? = null,
    val directChats: Map<String, String> = emptyMap(),
    val settingsVersion: Long = 1,
    val selfSent: Long = 0,
    val restoring: Boolean = false,
)

@Serializable
internal data class ProfileRequest(val id: String, val at: Long, val rsa: String, val verificationOnly: Boolean = false)

@Serializable
internal data class PeerRoute(
    val rsa: String = "",
    val accepted: Boolean = false,
    val outgoing: ProfileRequest? = null,
    val incoming: String = "",
    val known: Long = 0,
    val answered: List<String> = emptyList(),
    val pushed: Long = 0,
)

@Serializable
internal data class PeerProfile(
    val signingKey: String = "",
    val shared: SharedProfile? = null,
    val alias: String = "",
    val previousName: String = "",
    val deniedUntil: Long = 0,
    val routes: Map<String, PeerRoute> = emptyMap(),
) {
    fun name(id: String): String {
        val nickname = shared?.nickname ?: previousName
        if (alias.isBlank()) return nickname.ifBlank { id }
        return if (nickname.isBlank() || nickname == alias) alias else "$alias ($nickname)"
    }
}

internal data class ContactView(val name: String, val alias: String, val avatar: AvatarRef?)
internal data class ProfileView(
    val account: String = "",
    val own: SharedProfile = SharedProfile(),
    val audience: ProfileAudience = ProfileAudience.Friends,
    val contacts: Map<String, ContactView> = emptyMap(),
)

internal class ProfileStore(
    private val vault: SecureKeyValueStorage,
    private val keys: ChatKeyStore,
    private val cipher: EncryptionService,
    private val preferences: ChatPreferencesDataSource,
    private val json: Json,
) {
    private val lock = Mutex()
    private val state = MutableStateFlow(ProfileView())
    val view = state.asStateFlow()
    private var account = ""
    private var local: OwnProfile? = null
    private val peers = mutableMapOf<String, PeerProfile>()

    private suspend fun load(): OwnProfile {
        val user = checkNotNull(keys.currentUserId())
        if (account == user) local?.let { return it }
        val raw = vault.getStringOrNull("profile.v1.$user")
        val own = raw?.let { json.decodeFromString<OwnProfile>(it) } ?: OwnProfile(
            signingSeed = cipher.generateAttachmentKey().key,
            slot = AvatarSlot(Uuid.random().toString(), cipher.generateAttachmentKey().key),
            profile = SharedProfile(nickname = cleanProfileName(preferences.getNickname())),
        ).also { vault.putString("profile.v1.$user", json.encodeToString(it)) }
        account = user
        local = own
        peers.clear()
        state.value = ProfileView(user, own.profile, own.audience)
        return own
    }

    suspend fun own(): OwnProfile = lock.withLock { load() }

    suspend fun changeOwn(change: (OwnProfile) -> OwnProfile): OwnProfile = lock.withLock {
        val before = load()
        val after = change(before)
        if (after != before) {
            vault.putString("profile.v1.$account", json.encodeToString(after))
            local = after
            state.value = state.value.copy(own = after.profile, audience = after.audience)
        }
        after
    }

    private suspend fun loadPeer(id: String): PeerProfile {
        load()
        peers[id]?.let { return it }
        val raw = vault.getStringOrNull("profile.v1.$account.$id")
        val peer = raw?.let { json.decodeFromString<PeerProfile>(it) } ?: PeerProfile(
            previousName = cleanProfileName(preferences.getUserNickname(id).orEmpty()))
        peers[id] = peer
        updateView(id, peer)
        return peer
    }

    suspend fun peer(id: String) = lock.withLock { loadPeer(id) }

    suspend fun displayNameOrNull(id: String): String? = try {
        peer(id).name(id)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    suspend fun changePeer(id: String, change: (PeerProfile) -> PeerProfile): PeerProfile = lock.withLock {
        val before = loadPeer(id)
        val after = change(before)
        if (before != after) {
            vault.putString("profile.v1.$account.$id", json.encodeToString(after))
            peers[id] = after
            updateView(id, after)
        }
        after
    }

    private fun updateView(id: String, peer: PeerProfile) {
        val contact = ContactView(peer.name(id), peer.alias, peer.shared?.avatar)
        if (state.value.contacts[id] != contact) {
            state.value = state.value.copy(contacts = state.value.contacts + (id to contact))
        }
    }

    suspend fun alias(id: String, value: String) {
        changePeer(id) { it.copy(alias = cleanProfileName(value)) }
    }

    suspend fun reset() = lock.withLock {
        account = ""
        local = null
        peers.clear()
        state.value = ProfileView()
    }

    suspend fun exportOwn() = json.encodeToString(own().copy(selfSent = 0, restoring = true))
}

internal fun profileNow() = Clock.System.now().toEpochMilliseconds()
internal fun nextProfileVersion(previous: Long) = maxOf(previous + 1, profileNow())
