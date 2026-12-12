package org.debs.kalog.feature.chat.data.remote.api

import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import io.ktor.http.URLProtocol
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.debs.kalog.core.network.client.SecureApiClient
import org.debs.kalog.core.network.client.SignedSessionTransport
import org.debs.kalog.core.network.config.NetworkEnvironment
import org.debs.kalog.core.network.config.mediaRoomsEnabled
import org.debs.kalog.core.network.model.SecurePayload
import org.debs.kalog.core.network.security.NetworkDecryptionResult
import org.debs.kalog.feature.chat.localization.chatLocalized

private class ProgressByteArrayContent(
    private val bytes: ByteArray,
    override val contentType: ContentType?,
    private val onProgress: (bytesSent: Long, totalBytes: Long) -> Unit,
) : OutgoingContent.WriteChannelContent() {
    override val contentLength: Long = bytes.size.toLong()

    override suspend fun writeTo(channel: ByteWriteChannel) {
        var offset = 0
        while (offset < bytes.size) {
            val chunkSize = minOf(PROGRESS_UPLOAD_CHUNK_SIZE, bytes.size - offset)
            channel.writeFully(bytes, offset, offset + chunkSize)
            offset += chunkSize
            onProgress(offset.toLong(), contentLength)
        }
    }

    private companion object {
        private const val PROGRESS_UPLOAD_CHUNK_SIZE = 64 * 1024
    }
}

class ChatApiService(
    private val secureApiClient: SecureApiClient,
    private val networkEnvironment: NetworkEnvironment,
    private val json: Json,
) {
    internal val sessions = SignedSessionTransport(secureApiClient, networkEnvironment, json)

    internal fun directStunUrl(port: Int): String? {
        if (port !in 1..65535) return null
        val url = Url(networkEnvironment.resolveUrl("/api/v1/session/open"))
        check(url.protocol == URLProtocol.HTTPS)
        val host = url.host.removeSurrounding("[", "]")
        val address = if (':' in host) "[$host]" else host
        return "stun:$address:$port"
    }

    suspend fun start(request: StartRequestDto): StartResponseDto {
        val response = secureApiClient.httpClient.post(url("/api/v1/start")) {
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(request)
        }
        response.requireSuccess()
        return json.decodeFromString(response.bodyAsText())
    }

    suspend fun getChatList(): List<ChatListItemDto> {
        return postJson(
            path = "/api/v1/chat/list",
            request = EmptyRequestDto,
        )
    }

    suspend fun getChatInfo(chatId: String): ChatInfoDto {
        return postJson(
            path = "/api/v1/chat/info/$chatId",
            request = EmptyRequestDto,
        )
    }

    suspend fun getMessageHistory(chatId: String, offset: Int, limit: Int): List<MessageResponseDto> {
        return postJson(
            path = "/api/v1/message/history/$chatId",
            request = MessageHistoryRequestDto(
                offset = offset,
                limit = limit,
            ),
        )
    }

    suspend fun pollMessages(request: PollMessagesRequestDto): PollMessagesResponseDto {
        return postJson(
            path = "/api/v1/message/poll",
            request = request,
            requestConfig = {
                timeout {
                    requestTimeoutMillis = maxOf(
                        networkEnvironment.requestTimeoutMillis,
                        MESSAGE_POLL_TIMEOUT_MS,
                    )
                    socketTimeoutMillis = maxOf(
                        networkEnvironment.socketTimeoutMillis,
                        MESSAGE_POLL_TIMEOUT_MS,
                    )
                }
            },
        )
    }

    suspend fun leavePresence(presenceId: String) {
        postUnit("/api/v1/chat/presence/leave", buildJsonObject { put("presence_id", presenceId) })
    }

    internal suspend fun pollDirectory(chatId: String, cursor: String?): String =
        postEncryptedBody("/api/v1/chat/directory/poll", buildJsonObject {
            put("chat_id", chatId)
            if (cursor != null) put("cursor", cursor)
        }.toString())

    suspend fun sendMessages(request: SendMessagesRequestDto) {
        postUnit(
            path = "/api/v1/message/send",
            request = request,
        )
    }

    suspend fun createDirectChat(request: CreateDirectChatRequestDto): ChatResponseDto {
        return postJson(
            path = "/api/v1/chat/create",
            request = request,
        )
    }

    suspend fun createGroupChat(request: CreateGroupChatRequestDto): ChatResponseDto {
        return postJson(
            path = "/api/v1/chat/group/create",
            request = request,
        )
    }

    suspend fun createSelfChat(request: CreateSelfChatRequestDto): CreateSelfChatResultDto {
        val response = protectedPost("/api/v1/chat/self/create", json.encodeToString(request))
        return if (response.status.value == 409) {
            CreateSelfChatResultDto.AlreadyExists
        } else {
            CreateSelfChatResultDto.Created(response.decodeEncryptedBody())
        }
    }

    suspend fun inviteUserToChat(request: InviteUserToChatRequestDto) {
        postUnit(
            path = "/api/v1/chat/group/invite",
            request = request,
        )
    }

    suspend fun leaveGroupChat(request: LeaveGroupChatRequestDto) {
        postUnit(
            path = "/api/v1/chat/leave",
            request = request,
        )
    }

    suspend fun leaveChat(request: LeaveGroupChatRequestDto) {
        postUnit(
            path = "/api/v1/chat/leave",
            request = request,
        )
    }

    suspend fun setGroupChatPublicKey(request: SetGroupChatPublicKeyRequestDto) {
        postUnit(
            path = "/api/v1/chat/group/key",
            request = request,
        )
    }

    suspend fun initAttachmentUpload(ttlSeconds: Int = 3600, slotId: String? = null): InitAttachmentResponseDto {
        val request = buildJsonObject {
            put("ttl_seconds", ttlSeconds)
            slotId?.let { put("slot_id", it) }
        }
        return postJson("/api/v1/attachment/init", request)
    }

    internal suspend fun registerAttachmentSlot(id: String, publicKey: String) {
        postUnit("/api/v1/attachment/slot", buildJsonObject {
            put("id", id)
            put("public_key", publicKey)
        })
    }

    internal suspend fun slotChallenge(id: String): AttachmentSlotChallenge {
        val response = secureApiClient.httpClient.post(url("/api/v1/attachment/slot/$id/challenge"))
        response.requireSuccess()
        return json.decodeFromString(response.bodyAsText())
    }

    internal suspend fun manageSlot(id: String, action: String, challenge: AttachmentSlotChallenge, file: String?, signature: String) {
        val response = secureApiClient.httpClient.post(url("/api/v1/attachment/slot/$id/manage")) {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("action", action)
                put("nonce", challenge.nonce)
                put("current", challenge.current)
                file?.let { put("file", it) }
                put("signature", signature)
            }.toString())
        }
        if (response.status.value == 404) throw AvatarUploadExpired()
        response.requireSuccess()
    }

    internal suspend fun downloadAvatar(id: String, maxBytes: Int): ByteArray =
        secureApiClient.httpClient.prepareGet(url("/api/v1/attachment/$id")) { attachmentTimeout() }.execute { response ->
            response.requireSuccess()
            val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            require(length == null || length in 1..maxBytes.toLong())
            response.bodyAsChannel().readRemaining(maxBytes.toLong() + 1).readByteArray().also {
                require(it.size in 1..maxBytes)
            }
        }

    suspend fun uploadAttachment(
        attachmentId: String,
        uploadToken: String,
        bytes: ByteArray,
        contentType: String? = null,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) {
        val response = secureApiClient.httpClient.put(url("/api/v1/attachment/$attachmentId")) {
            attachmentTimeout()
            header(UPLOAD_TOKEN_HEADER, uploadToken)
            setBody(ProgressByteArrayContent(bytes, contentType.toBinaryContentType(), onProgress))
        }
        response.requireSuccess()
    }

    suspend fun downloadAttachment(attachmentId: String, rangeHeader: String? = null): ByteArray {
        val response = secureApiClient.httpClient.get(url("/api/v1/attachment/$attachmentId")) {
            attachmentTimeout()
            rangeHeader?.let { header(HttpHeaders.Range, it) }
        }
        response.requireSuccess()
        return response.bodyAsBytes()
    }

    private fun HttpRequestBuilder.attachmentTimeout() = timeout {
        requestTimeoutMillis = maxOf(networkEnvironment.requestTimeoutMillis, ATTACHMENT_TRANSFER_TIMEOUT_MS)
        socketTimeoutMillis = maxOf(networkEnvironment.socketTimeoutMillis, ATTACHMENT_TRANSFER_TIMEOUT_MS)
    }

    private fun url(path: String): String {
        val target = Url(networkEnvironment.resolveUrl(path))
        require(target.protocol == URLProtocol.HTTPS) { "An HTTPS connection is required." }
        return target.toString()
    }

    private suspend inline fun <reified Request : Any, reified Response : Any> postJson(
        path: String,
        request: Request,
        noinline requestConfig: HttpRequestBuilder.() -> Unit = {},
    ): Response {
        val response = protectedPost(path, json.encodeToString(request), requestConfig = requestConfig)
        return response.decodeEncryptedBody()
    }

    private suspend inline fun <reified Request : Any> postUnit(
        path: String,
        request: Request,
    ) {
        val response = protectedPost(path, json.encodeToString(request))
        response.requireSuccess()
    }

    internal suspend fun mediaPost(path: String, body: String, live: Boolean = false): String {
        check(mediaRoomsEnabled) { "Media rooms are disabled in this build." }
        return postEncryptedBody(path, body, live)
    }

    private suspend fun postEncryptedBody(path: String, body: String, live: Boolean = false): String {
        val response = protectedPost(path, body, mediaCapable = live) {
            timeout {
                requestTimeoutMillis = MESSAGE_POLL_TIMEOUT_MS
                socketTimeoutMillis = MESSAGE_POLL_TIMEOUT_MS
            }
        }
        if (response.status.value !in 200..299) throw MediaHttpException(response.status.value)
        if (live && response.status.value == 208 && response.headers["X-Original-Status"] != "204") {
            throw MediaHttpException(208)
        }
        val wire = response.bodyAsText()
        return if (wire.isBlank()) "" else decryptBody(wire)
    }

    private suspend fun protectedPost(
        path: String, body: String, mediaCapable: Boolean = false,
        requestConfig: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = sessions.post(path, body, mediaCapable, requestConfig)

    private suspend fun decryptBody(wire: String): String {
        val chunks = json.decodeFromString<List<String>>(wire)
        check(chunks.isNotEmpty())
        val result = secureApiClient.unwrapResponseBody(SecurePayload(body = wire, chunks = chunks, isEncrypted = true))
        check(result is NetworkDecryptionResult.Decrypted) {
            chatLocalized("Encrypted response could not be decrypted.", "Не удалось расшифровать ответ сервера.")
        }
        return result.body
    }

    private suspend inline fun <reified Response : Any> HttpResponse.decodeEncryptedBody(): Response {
        requireSuccess()
        return json.decodeFromString(decryptBody(bodyAsText()))
    }
}

@Serializable
internal data class AttachmentSlotChallenge(val nonce: String, val current: String)

internal class AvatarUploadExpired : Exception("Staged avatar expired")

internal class MediaHttpException(val status: Int) : Exception("Media HTTP $status")

internal class ChatHttpFailure(val code: Int, description: String) : IllegalStateException("HTTP $code $description")

private fun HttpResponse.requireSuccess() {
    if (status.value !in 200..299) throw ChatHttpFailure(status.value, status.description)
}

@Serializable
private object EmptyRequestDto

@Serializable
private data class MessageHistoryRequestDto(
    val offset: Int,
    val limit: Int,
)

private const val MESSAGE_POLL_TIMEOUT_MS = 45_000L
private const val ATTACHMENT_TRANSFER_TIMEOUT_MS = 60 * 60 * 1000L
private const val UPLOAD_TOKEN_HEADER = "X-Upload-Token"

private fun String?.toBinaryContentType(): ContentType {
    return ContentType.Application.OctetStream
}
