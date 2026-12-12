package org.debs.kalog.feature.chat.data.profile

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.PrivateKeyRef
import org.debs.kalog.feature.chat.data.remote.RemoteMessage
import org.debs.kalog.feature.chat.data.remote.RemoteSendPayload
import kotlin.io.encoding.Base64

@Serializable
internal data class ProfileEvent(
    val type: String,
    val chat: String,
    val from: String,
    val to: String,
    val request: String,
    val known: Long = 0,
    val direct: Boolean = false,
    val profile: SharedProfile? = null,
    val settings: OwnSettings? = null,
)

@Serializable
internal data class OwnSettings(
    val version: Long,
    val audience: ProfileAudience,
    val profile: SharedProfile,
)

@Serializable
private data class SignedEvent(val body: String, val key: String, val signature: String)

internal class ProfileProtocol(private val cipher: EncryptionService, private val json: Json) {
    private val domain = "mayday/profile/v1\n"

    suspend fun seal(event: ProfileEvent, recipientRsa: String, seed: String): RemoteSendPayload {
        val privateKey = Base64.decode(seed)
        val body = json.encodeToString(event)
        val signed = try {
            SignedEvent(body, Base64.encode(ProfileSigning.publicKey(privateKey)),
                Base64.encode(ProfileSigning.sign(privateKey, (domain + body).encodeToByteArray())))
        } finally { privateKey.fill(0) }
        val secret = cipher.generateAttachmentKey().key
        val plain = json.encodeToString(signed).encodeToByteArray()
        try {
            val chunks = listOf("opaque_v1", cipher.encrypt(domain + secret, recipientRsa),
                Base64.encode(cipher.encryptAttachment(plain, secret)))
            require(chunks.sumOf(String::length) <= 64 * 1024)
            return RemoteSendPayload(event.to, chunks)
        } finally { plain.fill(0) }
    }

    suspend fun open(message: RemoteMessage, key: PrivateKeyRef): Pair<ProfileEvent, String>? {
        val chunks = message.chunks
        if (chunks.size != 3 || chunks[0] != "opaque_v1" || chunks[1].length > 1024 || chunks[2].length > 65000) return null
        return try {
            val wrapped = cipher.decrypt(chunks[1], key)
            if (!wrapped.startsWith(domain)) return null
            val plain = cipher.decryptAttachment(Base64.decode(chunks[2]), wrapped.removePrefix(domain))
            val signed = try { json.decodeFromString<SignedEvent>(plain.decodeToString()) } finally { plain.fill(0) }
            if (signed.key.length != 44 || signed.signature.length != 88) return null
            if (!ProfileSigning.verify(Base64.decode(signed.key), (domain + signed.body).encodeToByteArray(),
                    Base64.decode(signed.signature))) return null
            val event = json.decodeFromString<ProfileEvent>(signed.body)
            if (event.chat != message.chatId || event.from != message.fromUserId || event.to != message.toUserId ||
                event.request.length !in 16..64 || event.profile?.valid() == false) return null
            event to signed.key
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }
}
