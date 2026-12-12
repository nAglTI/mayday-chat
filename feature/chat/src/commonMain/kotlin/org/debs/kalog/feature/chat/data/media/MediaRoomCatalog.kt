@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.feature.chat.data.media

import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid
import kotlin.io.encoding.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.SessionCrypto
import org.debs.kalog.core.network.config.mediaRoomsEnabled
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.remote.api.ChatApiService
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException

@Serializable
internal data class VoiceOccupant(@SerialName("user_id") val user: String, val sharing: Boolean = false)

internal data class VoiceRoom(
    val id: String,
    val title: String?,
    val participants: Int,
    val screenShares: Int = 0,
    val occupants: List<VoiceOccupant> = emptyList(),
)

internal data class ChannelDirectory(
    val cursor: String,
    val members: Set<String>,
    val online: Set<String>,
    val rooms: List<VoiceRoom>,
    val mediaEnabled: Boolean,
)

@Serializable
internal data class VoiceRoomActivity(
    @SerialName("chat_id") val chat: String,
    val participants: Int,
    @SerialName("screen_shares") val screenShares: Int,
)

internal suspend fun mediaPinKey(account: String, chat: String, user: String): String {
    val scope = listOf("mayday/verified-contact/v1", account, chat, user).joinToString("\n").encodeToByteArray()
    return "media.pin." + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(SessionCrypto.sha256(scope))
}

internal class MediaRoomCatalog(
    private val api: ChatApiService,
    private val keys: ChatKeyStore,
    private val cipher: EncryptionService,
    private val json: Json,
    private val vault: SecureKeyValueStorage,
) {
    @Serializable
    private data class Description(val version: Int, val chat: String, val salt: String, val name: String)

    @Serializable
    private class Entry(@SerialName("room_id") val id: String, @SerialName("chat_id") val chat: String,
        val participants: Int = 0, val data: List<String>? = null, @SerialName("screen_shares") val screenShares: Int = 0,
        val occupants: List<VoiceOccupant> = emptyList())

    @Serializable
    private class Catalog(
        val cursor: String, val members: Set<String>, val online: Set<String>, val rooms: List<Entry>? = null,
        @SerialName("media_enabled") val mediaEnabled: Boolean,
    )

    @Serializable
    private class Activity(val rooms: List<VoiceRoomActivity>? = null)

    @Serializable
    private class Copy(val to: String, val data: List<String>)

    @Serializable
    private class Create(@SerialName("chat_id") val chat: String, @SerialName("room_id") val id: String,
        @SerialName("send_data") val copies: List<Copy>)

    private class Cached(val blocks: List<String>, val description: Description?)
    private class Pending(val owner: String, val name: String, val request: Create, val recipients: Map<String,String>)
    private val lock = Mutex()
    private val descriptions = mutableMapOf<String,Cached>()
    private val delivered = mutableMapOf<Pair<String,String>,String>()
    private var owner = ""
    private var pending: Pending? = null

    suspend fun activity(): Map<String, List<VoiceRoomActivity>> =
        json.decodeFromString<Activity>(api.mediaPost("/api/v1/media/room/activity", "{}")).rooms.orEmpty().groupBy { it.chat }

    suspend fun pollDirectory(chatId: String, cursor: String?): ChannelDirectory? {
        val me = checkNotNull(keys.currentUserId())
        val wire = api.pollDirectory(chatId, cursor)
        if (wire.isEmpty()) return null
        val catalog = json.decodeFromString<Catalog>(wire)
        check(me in catalog.members && Uuid.parse(catalog.cursor).toString() == catalog.cursor && catalog.cursor != cursor)
        val enabled = mediaRoomsEnabled && catalog.mediaEnabled
        val rooms = lock.withLock {
            check(keys.currentUserId() == me)
            if (enabled) readRooms(chatId, me, catalog) else emptyList()
        }
        return ChannelDirectory(catalog.cursor, catalog.members, catalog.online.intersect(catalog.members), rooms, enabled)
    }

    private suspend fun readRooms(chatId: String, me: String, catalog: Catalog): List<VoiceRoom> {
        val key = keys.chatPrivateKeyRef(chatId)
        val scope = me + "/" + chatId + "/" + keys.chatPublicKey(chatId).orEmpty()
        if (scope != owner) { owner = scope; descriptions.clear(); delivered.clear() }
        val entries = catalog.rooms.orEmpty().filter { it.chat == chatId }
        val result = entries.map { entry ->
            val blocks = entry.data.orEmpty()
            val saved = descriptions[entry.id]
            val description = if (key == null || blocks.firstOrNull() != "opaque_v1" || blocks.size !in 2..12) null
            else if (saved != null && saved.blocks == blocks) saved.description else try {
                val plain = cipher.decryptFromChunks(blocks.drop(1), key)
                json.decodeFromString<Description>(plain).takeIf { it.version == 1 && it.chat == chatId &&
                    validName(it.name) && it.salt.length == 43 && roomId(it) == entry.id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            descriptions[entry.id] = Cached(blocks,description)
            VoiceRoom(entry.id, description?.name, entry.participants, entry.screenShares,
                entry.occupants.filter { it.user in catalog.members })
        }
        val present = entries.map { it.id }.toSet()
        descriptions.keys.retainAll(present)
        delivered.keys.retainAll { it.first in present }
        return result
    }

    suspend fun shareDescriptions(chat: String) {
        val me = keys.currentUserId() ?: return
        val scope = me + "/" + chat + "/" + keys.chatPublicKey(chat).orEmpty()
        val known = keys.participantsFor(chat).filter { it.userId != me && it.publicKey.isNotEmpty() }
        val (rooms, sentKeys) = lock.withLock {
            if (owner != scope) return
            descriptions.mapNotNull { (room, cached) -> cached.description?.let { room to it } } to delivered.toMap()
        }
        val needed = rooms.asSequence().flatMap { (room, description) ->
            known.asSequence().filter { sentKeys[room to it.userId] != it.publicKey }.map { Triple(room, description, it) }
        }
        if (needed.none()) return
        val info = api.getChatInfo(chat)
        check(info.id == chat && info.users.single { it.userId == me }.publicKey == keys.chatPublicKey(chat))
        var sent = 0
        for ((room,description,peer) in needed) {
            if (sent == 4) break
            if (info.users.none { it.userId == peer.userId && it.publicKey == peer.publicKey }) continue
            if (!matchesPin(me,chat,peer.userId,peer.publicKey)) continue
            val blocks = listOf("opaque_v1") + cipher.encryptToChunks(json.encodeToString(description),peer.publicKey)
            api.mediaPost("/api/v1/media/room/metadata", buildJsonObject {
                put("room_id",room); put("to",peer.userId); put("data",JsonArray(blocks.map(::JsonPrimitive)))
            }.toString())
            lock.withLock { if (owner == scope) delivered[room to peer.userId] = peer.publicKey }
            sent++
        }
    }

    private suspend fun matchesPin(me: String, chat: String, user: String, publicKey: String): Boolean {
        val pin = vault.getStringOrNull(mediaPinKey(me,chat,user)) ?: return true
        return SessionCrypto.sha256(Base64.decode(publicKey)).toHexString() == pin
    }

    suspend fun create(chatId: String, name: String): String = lock.withLock {
        val title = name.trim()
        require(validName(title))
        val me = checkNotNull(keys.currentUserId())
        val existing = pending?.takeIf { it.owner == me && it.name == title && it.request.chat == chatId }
        val attempt = existing ?: prepare(chatId,title,me).also { pending = it }
        val result = try { api.mediaPost("/api/v1/media/room/create", json.encodeToString(attempt.request)) }
            catch (e: MediaHttpException) { if (e.status in listOf(400,403,409,413)) pending = null; throw e }
        val created = json.decodeFromString<Entry>(result)
        check(created.chat == chatId && created.id == attempt.request.id)
        for ((peer,key) in attempt.recipients) delivered[created.id to peer] = key
        pending = null
        created.id
    }

    private suspend fun prepare(chatId: String, title: String, me: String): Pending {
        val description = Description(1, chatId, SessionCrypto.nonce(32), title)
        val id = roomId(description)
        val text = json.encodeToString(description)
        val chat = api.getChatInfo(chatId)
        check(chat.id == chatId && chat.users.single { it.userId == me }.publicKey == keys.chatPublicKey(chatId))
        val known = keys.participantsFor(chatId).associateBy { it.userId }
        val copies = chat.users.filter { it.publicKey.isNotEmpty() }.map { member ->
            if (member.userId != me) check(known[member.userId]?.publicKey == member.publicKey &&
                matchesPin(me,chatId,member.userId,member.publicKey)) { "Chat keys changed." }
            Copy(member.userId, listOf("opaque_v1") + cipher.encryptToChunks(text, member.publicKey))
        }
        check(copies.any { it.to == me })
        return Pending(me,title,Create(chatId,id,copies),chat.users.associate { it.userId to it.publicKey })
    }

    private fun validName(name: String): Boolean = name.isNotBlank() && name == name.trim() &&
        name.encodeToByteArray().size <= 96 && name.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }

    private suspend fun roomId(d: Description): String {
        val bytes = SessionCrypto.sha256(listOf("mayday/room-name/v1", d.chat, d.salt, d.name)
            .joinToString("\n").encodeToByteArray()).copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 15) or 128).toByte()
        bytes[8] = ((bytes[8].toInt() and 63) or 128).toByte()
        return Uuid.fromByteArray(bytes).toString()
    }
}
