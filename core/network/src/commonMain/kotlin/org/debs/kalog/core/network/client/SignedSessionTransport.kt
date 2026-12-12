@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.core.network.client

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.TextContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.debs.kalog.core.crypto.SessionCrypto
import org.debs.kalog.core.network.config.NetworkEnvironment
import org.debs.kalog.core.network.config.mediaRoomsEnabled
import org.debs.kalog.core.network.model.SecurePayload
import org.debs.kalog.core.network.security.NetworkDecryptionResult
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class SignedSessionTransport(
    private val api: SecureApiClient,
    private val environment: NetworkEnvironment,
    private val json: Json,
) {
    private class Session(
        val user: String,
        val id: String,
        val expires: Instant,
        val media: Boolean,
        val sign: suspend (ByteArray) -> String,
    )

    @Serializable
    private class Credentials(
        @SerialName("api_session_id") val id: String,
        val secret: String,
        @SerialName("expires_at") val expiresAt: String,
        @SerialName("media_version") val mediaVersion: Int = 0,
    )

    private val lock = Mutex()
    private var current: Session? = null

    suspend fun post(
        path: String,
        body: String,
        mediaCapable: Boolean = false,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse {
        val target = Url(environment.resolveUrl(path))
        check(target.protocol == URLProtocol.HTTPS) { "A signed HTTPS connection is required." }
        val session = session(checkNotNull(api.currentAccountId()), mediaCapable)
        check(!mediaCapable || session.media) { "Secure media rooms are unavailable on this server." }
        val clear = buildJsonObject {
            put("request_id", SessionCrypto.nonce())
            put("issued_at", Clock.System.now().toString())
            put("body", json.parseToJsonElement(body))
        }
        val encrypted = api.prepareEncryptedRequest(clear.toString())
        check(encrypted.id == session.user) { "Account changed during request." }
        val wire = json.encodeToString(encrypted)
        val digest = SessionCrypto.sha256(wire.encodeToByteArray()).toHexString()
        val mac = session.sign(listOf("aboba/api/request/v1", session.id, "POST", target.toString(), digest)
            .joinToString("\n").encodeToByteArray())

        suspend fun transmit() = api.httpClient.post(target) {
            configure()
            header("X-API-Session", session.id)
            header("X-Request-MAC", mac)
            setBody(TextContent(wire, ContentType.Application.Json))
        }

        var response = transmit()
        if (response.status.value == 425) {
            delay(300)
            response = transmit()
        }
        if (response.status.value == 401) lock.withLock {
            if (current === session) current = null
        }
        return response
    }

    suspend fun mediaSessionId(): String =
        session(checkNotNull(api.currentAccountId()), true).also { check(it.media) }.id

    suspend fun clear() = lock.withLock { current = null }

    private suspend fun session(user: String, mediaCapable: Boolean): Session = lock.withLock {
        check(!mediaCapable || mediaRoomsEnabled) { "Media rooms are disabled in this build." }
        current?.takeIf { it.user == user && it.expires > Clock.System.now() + 30.seconds && (!mediaCapable || it.media) }
            ?.let { return@withLock it }
        current = null
        val bootstrap = buildJsonObject {
            put("id", user)
            if (mediaCapable) put("media_version", 1)
        }
        val url = Url(environment.resolveUrl("/api/v1/session/open"))
        check(url.protocol == URLProtocol.HTTPS)
        val response = api.httpClient.post(url) { setBody(TextContent(bootstrap.toString(), ContentType.Application.Json)) }
        check(response.status.value == 200) { "Unable to open signed session (HTTP " + response.status.value + ")." }
        val chunks = json.decodeFromString<List<String>>(response.bodyAsText())
        check(chunks.isNotEmpty())
        val decrypted = api.unwrapResponseBody(SecurePayload(chunks = chunks, isEncrypted = true))
        check(decrypted is NetworkDecryptionResult.Decrypted)
        val credentials = json.decodeFromString<Credentials>(decrypted.body)
        val id = Uuid.parse(credentials.id).toString()
        val expires = Instant.parse(credentials.expiresAt)
        check(expires > Clock.System.now() && api.currentAccountId() == user)
        Session(user, id, expires, credentials.mediaVersion == 1, SessionCrypto.requestSigner(credentials.secret)).also { current = it }
    }
}
