package org.debs.kalog.feature.chat.data.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.GeneratedAttachmentKey
import org.debs.kalog.core.crypto.GeneratedKeyPair
import org.debs.kalog.core.database.KalogDatabase
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.domain.model.AvatarAccent
import org.debs.kalog.feature.chat.domain.model.DeliveryStatus

class SqlDelightChatLocalDataSourceJvmTest {
    @Test
    fun loadPersisted_roundTripsEncryptedLocalMessagesWithoutPlaintextRows() = runBlocking {
        val database = inMemoryDatabase()
        val secureStorage = FakeSecureKeyValueStorage()
        val source = createSource(database, secureStorage)
        val thread = localThread(
            id = "chat-secret-id",
            title = "Very Secret Title",
            messages = listOf(
                localMessage(
                    id = "message-secret-id",
                    chatId = "chat-secret-id",
                    sender = "Alice Secret",
                    encryptedChunks = listOf("ciphertext-chunk"),
                    fromUserId = "user-secret-from",
                    toUserId = "user-secret-to",
                ),
            ),
        )

        source.upsertThreads(listOf(thread))
        val reloadedSource = createSource(database, secureStorage)
        reloadedSource.loadPersisted()

        assertEquals(listOf(thread), reloadedSource.observeThreads().value)
        val rawDatabaseText = buildString {
            database.chatQueries.selectAllThreads().executeAsList().forEach(::appendLine)
            database.chatQueries.selectMessagesByThreadLocalId(
                database.chatQueries.selectAllThreads().executeAsOne().local_id,
            ).executeAsList().forEach(::appendLine)
        }
        listOf(
            "chat-secret-id",
            "Very Secret Title",
            "message-secret-id",
            "Alice Secret",
            "ciphertext-chunk",
            "user-secret-from",
            "user-secret-to",
        ).forEach { plaintext ->
            assertFalse(
                rawDatabaseText.contains(plaintext),
                "Raw database rows must not contain plaintext value: $plaintext",
            )
        }
    }

    @Test
    fun upsertThreads_preservesExistingInvitationStatusWhenIncomingStatusIsNone() = runBlocking {
        val database = inMemoryDatabase()
        val source = createSource(database, FakeSecureKeyValueStorage())
        source.upsertThreads(
            listOf(
                localThread(
                    id = "chat-1",
                    invitationStatus = "pending",
                ),
            ),
        )

        source.upsertThreads(
            listOf(
                localThread(
                    id = "chat-1",
                    title = "Updated title",
                    invitationStatus = "none",
                ),
            ),
        )

        val reloaded = source.observeThreads().value.single()
        assertEquals("pending", reloaded.invitationStatus)
        assertEquals("Updated title", reloaded.title)
    }

    @Test
    fun appendMessages_replacesMatchingLocalEchoWithServerMessage() = runBlocking {
        val database = inMemoryDatabase()
        val source = createSource(database, FakeSecureKeyValueStorage())
        source.upsertThreads(listOf(localThread(id = "chat-1")))
        source.appendMessages(
            chatId = "chat-1",
            messages = listOf(
                localMessage(
                    id = "local-1",
                    chatId = "chat-1",
                    encryptedChunks = listOf("same-ciphertext"),
                    fromUserId = "user-1",
                    toUserId = "user-2",
                    isMine = true,
                    deliveryStatus = DeliveryStatus.Sent,
                ),
            ),
        )
        source.appendMessages(
            chatId = "chat-1",
            messages = listOf(
                localMessage(
                    id = "server-1",
                    chatId = "chat-1",
                    encryptedChunks = listOf("same-ciphertext"),
                    fromUserId = "user-1",
                    toUserId = "user-2",
                    isMine = true,
                    deliveryStatus = DeliveryStatus.Sent,
                ),
            ),
        )

        val messages = source.observeThreads().value.single().messages
        assertEquals(listOf("server-1"), messages.map(LocalChatMessage::id))
    }

    private fun createSource(
        database: KalogDatabase,
        secureStorage: SecureKeyValueStorage,
    ): SqlDelightChatLocalDataSource {
        return SqlDelightChatLocalDataSource(
            database = database,
            secureKeyValueStorage = secureStorage,
            encryptionService = FakeEncryptionService(),
            json = Json,
        )
    }

    private fun inMemoryDatabase(): KalogDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        KalogDatabase.Schema.create(driver)
        return KalogDatabase(driver)
    }

    private fun localThread(
        id: String,
        title: String = "Title",
        invitationStatus: String = "none",
        messages: List<LocalChatMessage> = emptyList(),
    ): LocalChatThread {
        return LocalChatThread(
            id = id,
            title = title,
            subtitle = "Subtitle",
            typeRaw = "personal",
            avatarInitials = "ST",
            avatarAccent = AvatarAccent.Rose,
            unreadCount = 0,
            messages = messages,
            invitationStatus = invitationStatus,
        )
    }

    private fun localMessage(
        id: String,
        chatId: String,
        sender: String = "Alice",
        encryptedChunks: List<String> = listOf("ciphertext"),
        fromUserId: String = "user-1",
        toUserId: String = "user-2",
        isMine: Boolean = false,
        deliveryStatus: DeliveryStatus? = null,
    ): LocalChatMessage {
        return LocalChatMessage(
            id = id,
            chatId = chatId,
            sender = sender,
            encryptedChunks = encryptedChunks,
            timestamp = "2026-07-05T10:15:30Z",
            isService = false,
            isMine = isMine,
            deliveryStatus = deliveryStatus,
            position = 1,
            messageType = "default",
            fromUserId = fromUserId,
            toUserId = toUserId,
        )
    }
}

private class FakeSecureKeyValueStorage : SecureKeyValueStorage {
    private val values = mutableMapOf<String, String>()

    override suspend fun getStringOrNull(key: String): String? = values[key]

    override suspend fun putString(key: String, value: String) {
        values[key] = value
    }

    override suspend fun remove(key: String) {
        values.remove(key)
    }

    override suspend fun clear() {
        values.clear()
    }
}

@OptIn(ExperimentalEncodingApi::class)
private class FakeEncryptionService : EncryptionService {
    override val algorithmLabel: String = "fake"
    override val maxPayloadBytesPerChunk: Int = 190

    override suspend fun generateKeyPair(): GeneratedKeyPair = error("Not used")

    override suspend fun generateAttachmentKey(): GeneratedAttachmentKey {
        return GeneratedAttachmentKey(
            key = Base64.encode(ByteArray(32) { 7 }),
            sizeBits = 256,
            algorithmLabel = "ChaCha20-Poly1305",
        )
    }

    override suspend fun encrypt(message: String, publicKey: String): String = error("Not used")

    override suspend fun decrypt(message: String, privateKey: String): String = error("Not used")

    override suspend fun encryptAttachment(bytes: ByteArray, key: String): ByteArray = error("Not used")

    override suspend fun decryptAttachment(bytes: ByteArray, key: String): ByteArray = error("Not used")

    override suspend fun encryptToChunks(
        message: String,
        publicKey: String,
        chunkSizeBytes: Int,
    ): List<String> = error("Not used")

    override suspend fun decryptFromChunks(chunks: List<String>, privateKey: String): String = error("Not used")
}
