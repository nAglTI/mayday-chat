@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.feature.chat.data.media

import kotlinx.serialization.json.*
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.PrivateKeyRef
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
internal fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
internal fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean
internal fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.uuid(key: String) = Uuid.parse(string(key)).toString()
internal fun mediaText(vararg parts: Any): ByteArray = parts.joinToString("\n").encodeToByteArray()

internal class RoomEnvelopes(
    private val cipher: EncryptionService,
    private val privateKey: PrivateKeyRef,
    private val signingKey: MediaSigningKey,
    private val chat: String,
    private val room: String,
    private val conversation: String,
    private val me: MlsMember,
) {
    private fun signatureInput(revision: Long, id: String, from: MlsMember, to: MlsMember, type: String,
        directRound: Long, payload: String) = mediaText("mayday/room-envelope/v1", chat, room, conversation, revision,
        id, from.user, from.session, from.key, to.user, to.session, to.key, type, directRound, payload)

    suspend fun seal(revision: Long, id: String, to: MlsMember, rsa: String, type: String, payload: JsonObject,
        directRound: Long): String {
        val content = Base64.encode(payload.toString().encodeToByteArray())
        val signature = signingKey.sign(signatureInput(revision, id, me, to, type, directRound, content))
        val inner = buildJsonObject {
            put("type", type)
            put("payload", content)
            put("signature", Base64.encode(signature))
        }.toString().encodeToByteArray()
        val key = cipher.generateAttachmentKey().key
        try {
            val packet = buildJsonObject {
                put("key", cipher.encrypt(key, rsa))
                put("box", Base64.encode(cipher.encryptAttachment(inner, key)))
            }.toString().encodeToByteArray()
            require(packet.size <= 65536)
            return Base64.encode(packet)
        } finally { inner.fill(0) }
    }

    suspend fun open(revision: Long, id: String, from: MlsMember, encoded: String, directRound: Long): Pair<String, JsonObject> {
        require(encoded.length <= 87384)
        val packet = Json.parseToJsonElement(Base64.decode(encoded).decodeToString()).jsonObject
        val plain = cipher.decryptAttachment(Base64.decode(packet.string("box")), cipher.decrypt(packet.string("key"), privateKey))
        try {
            val inner = Json.parseToJsonElement(plain.decodeToString()).jsonObject
            val type = inner.string("type")
            val payload = inner.string("payload")
            val signature = Base64.decode(inner.string("signature"))
            require(MediaSigningKey.verify(Base64.decode(from.key), signatureInput(revision, id, from, me, type,
                directRound, payload), signature))
            return type to Json.parseToJsonElement(Base64.decode(payload).decodeToString()).jsonObject
        } finally { plain.fill(0) }
    }
}

