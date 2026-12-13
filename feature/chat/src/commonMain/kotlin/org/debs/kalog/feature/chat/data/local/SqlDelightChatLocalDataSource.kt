package org.debs.kalog.feature.chat.data.local

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.debs.kalog.core.crypto.ChaCha20Poly1305CryptoManager
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.database.KalogDatabase
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.domain.model.AvatarAccent
import org.debs.kalog.feature.chat.domain.model.DeliveryStatus

internal class SqlDelightChatLocalDataSource(
    private val database: KalogDatabase,
    private val secureKeyValueStorage: SecureKeyValueStorage,
    private val encryptionService: EncryptionService,
    private val json: Json,
) : ChatLocalDataSource {
    private val mutex = Mutex()
    private val threadsState = MutableStateFlow(emptyList<LocalChatThread>())
    private var loaded = false
    private var threadLocalIdsByRemoteId = emptyMap<String, String>()

    override fun observeThreads(): StateFlow<List<LocalChatThread>> = threadsState.asStateFlow()

    override suspend fun loadPersisted() = mutex.withLock {
        loadPersistedLocked()
    }

    override suspend fun upsertThreads(threads: List<LocalChatThread>) = mutex.withLock {
        ensureLoadedLocked()
        val codec = codec()
        val currentThreads = threadsState.value.associateBy(LocalChatThread::id)
        val preparedThreads = threads.map { incoming ->
            val existing = currentThreads[incoming.id]
            val localId = threadLocalIdsByRemoteId[incoming.id] ?: newLocalId("thread")
            val invitationStatus = if (incoming.invitationStatus == INVITATION_STATUS_NONE) {
                existing?.invitationStatus ?: INVITATION_STATUS_NONE
            } else {
                incoming.invitationStatus
            }
            PreparedThreadRow(
                localId = localId,
                thread = incoming.copy(invitationStatus = invitationStatus),
            )
        }
        val preparedMessages = preparedThreads.filter { it.thread.messages.isNotEmpty() }.associate { prepared ->
            val existingMessages = currentThreads[prepared.thread.id]?.messages.orEmpty()
            val merged = mergeMessages(
                existingMessages = existingMessages,
                incomingMessages = prepared.thread.messages,
            )
            prepared.localId to merged.map { message ->
                PreparedMessageRow(
                    localId = existingLocalMessageId(prepared.localId, message.id) ?: newLocalId("message"),
                    threadLocalId = prepared.localId,
                    message = message,
                )
            }
        }

        preparedThreads.forEach { prepared ->
            val thread = prepared.thread
            val title = codec.encrypt(thread.title)
            val subtitle = codec.encrypt(thread.subtitle)
            val initials = codec.encrypt(thread.avatarInitials)
            val accent = codec.encrypt(thread.avatarAccent.name)
            val type = codec.encrypt(thread.typeRaw)
            val status = codec.encrypt(thread.invitationStatus)
            if (thread.id in currentThreads) {
                database.chatQueries.updateThreadDetails(title, subtitle, initials, accent, type, status, prepared.localId)
            } else {
                database.chatQueries.insertThread(
                    local_id = prepared.localId,
                    remote_id_ciphertext = codec.encrypt(thread.id),
                    title_ciphertext = title,
                    subtitle_ciphertext = subtitle,
                    avatar_initials_ciphertext = initials,
                    avatar_accent_ciphertext = accent,
                    unread_count = thread.unreadCount.toLong(),
                    chat_type_ciphertext = type,
                    invitation_status_ciphertext = status,
                )
            }
            if (prepared.thread.messages.isNotEmpty()) {
                replaceMessagesByThreadLocalId(prepared.localId, preparedMessages.getValue(prepared.localId), codec)
            }
        }
        loadPersistedLocked(codec)
    }

    override suspend fun removeChatsExcept(chatIds: Set<String>) = mutex.withLock {
        ensureLoadedLocked()
        val localIdsToKeep = chatIds.mapNotNull(threadLocalIdsByRemoteId::get).toSet()
        database.chatQueries.selectAllThreads().executeAsList()
            .filter { row -> row.local_id !in localIdsToKeep }
            .forEach { row -> database.chatQueries.deleteThreadByLocalId(row.local_id) }
        loadPersistedLocked()
    }

    override suspend fun replaceMessages(chatId: String, messages: List<LocalChatMessage>) = mutex.withLock {
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return@withLock
        val codec = codec()
        replaceMessagesByThreadLocalId(
            threadLocalId = localId,
            messages = messages.sortedBy(LocalChatMessage::position).map { message ->
                PreparedMessageRow(
                    localId = existingLocalMessageId(localId, message.id) ?: newLocalId("message"),
                    threadLocalId = localId,
                    message = message,
                )
            },
            codec = codec,
        )
        loadPersistedLocked(codec)
    }

    override suspend fun prependMessages(chatId: String, messages: List<LocalChatMessage>) = mutex.withLock {
        mergeMessagesForChat(chatId, messages)
    }

    override suspend fun appendMessages(chatId: String, messages: List<LocalChatMessage>) = mutex.withLock {
        mergeMessagesForChat(chatId, messages)
    }

    override suspend fun storePolled(
        chatId: String,
        messages: List<LocalChatMessage>,
        reading: Boolean,
    ): List<String> = mutex.withLock {
        ensureLoadedLocked()
        val localId = checkNotNull(threadLocalIdsByRemoteId[chatId])
        val thread = threadsState.value.first { it.id == chatId }
        val existing = thread.messages.mapTo(mutableSetOf(), LocalChatMessage::id)
        val fresh = messages.filterNot { it.id in existing }
        if (fresh.isEmpty()) return@withLock emptyList()

        val unread = fresh.unreadIds(reading)
        val merged = mergeMessages(thread.messages, fresh)
        val codec = codec()
        val inserts = fresh.map { message ->
            prepareInsert(PreparedMessageRow(newLocalId("message"), localId, message), codec)
        }
        val echoes = if (merged.size < thread.messages.size + fresh.size) {
            val retained = merged.mapTo(mutableSetOf(), LocalChatMessage::id)
            (existing - retained).mapNotNull { existingLocalMessageId(localId, it) }
        } else emptyList()

        database.transaction {
            echoes.forEach { database.chatQueries.deleteMessageByLocalId(it) }
            inserts.forEach { it() }
            if (unread.isNotEmpty()) database.chatQueries.incrementUnreadCount(unread.size.toLong(), localId)
        }
        val updated = thread.copy(messages = merged, unreadCount = thread.unreadCount + unread.size)
        threadsState.value = threadsState.value.map { if (it.id == chatId) updated else it }.sortForDisplay()
        unread
    }

    override suspend fun hasMessages(chatId: String): Boolean = mutex.withLock {
        ensureLoadedLocked()
        threadsState.value.firstOrNull { thread -> thread.id == chatId }?.messages?.isNotEmpty() == true
    }

    override suspend fun nextMessagePosition(chatId: String): Long = mutex.withLock {
        ensureLoadedLocked()
        threadsState.value
            .firstOrNull { thread -> thread.id == chatId }
            ?.messages
            ?.maxOfOrNull(LocalChatMessage::position)
            ?.plus(1)
            ?: 1L
    }

    override suspend fun previousMessagePosition(chatId: String): Long = mutex.withLock {
        ensureLoadedLocked()
        threadsState.value
            .firstOrNull { thread -> thread.id == chatId }
            ?.messages
            ?.minOfOrNull(LocalChatMessage::position)
            ?.minus(1)
            ?: 0L
    }

    override suspend fun incrementUnreadCount(chatId: String, incrementBy: Int) = mutex.withLock {
        if (incrementBy <= 0) return@withLock
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return@withLock
        database.chatQueries.incrementUnreadCount(
            unread_count = incrementBy.toLong(),
            local_id = localId,
        )
        loadPersistedLocked()
    }

    override suspend fun markChatOpened(chatId: String) = mutex.withLock {
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return@withLock
        database.chatQueries.markChatOpened(localId)
        threadsState.value = threadsState.value.map { if (it.id == chatId) it.copy(unreadCount = 0) else it }
    }

    override suspend fun updateChatTitle(chatId: String, title: String) = mutex.withLock {
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return@withLock
        val codec = codec()
        database.chatQueries.updateChatTitle(
            title_ciphertext = codec.encrypt(title),
            local_id = localId,
        )
        loadPersistedLocked(codec)
    }

    override suspend fun updateInvitationStatus(chatId: String, status: String) = mutex.withLock {
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return@withLock
        val codec = codec()
        database.chatQueries.updateInvitationStatus(
            invitation_status_ciphertext = codec.encrypt(status),
            local_id = localId,
        )
        loadPersistedLocked(codec)
    }

    override suspend fun clearAll() = mutex.withLock {
        database.chatQueries.deleteAllMessages()
        database.chatQueries.deleteAllThreads()
        database.chatQueries.deleteAllSyncState()
        database.chatQueries.deleteAllNotificationEvents()
        threadsState.value = emptyList()
        threadLocalIdsByRemoteId = emptyMap()
        loaded = true
    }

    private suspend fun mergeMessagesForChat(chatId: String, messages: List<LocalChatMessage>) {
        ensureLoadedLocked()
        val localId = threadLocalIdsByRemoteId[chatId] ?: return
        val currentMessages = threadsState.value.firstOrNull { thread -> thread.id == chatId }?.messages.orEmpty()
        val merged = mergeMessages(
            existingMessages = currentMessages,
            incomingMessages = messages,
        )
        val codec = codec()
        replaceMessagesByThreadLocalId(
            threadLocalId = localId,
            messages = merged.map { message ->
                PreparedMessageRow(
                    localId = existingLocalMessageId(localId, message.id) ?: newLocalId("message"),
                    threadLocalId = localId,
                    message = message,
                )
            },
            codec = codec,
        )
        loadPersistedLocked(codec)
    }

    private suspend fun ensureLoadedLocked() {
        if (!loaded) {
            loadPersistedLocked()
        }
    }

    private suspend fun loadPersistedLocked() {
        loadPersistedLocked(codec())
    }

    private suspend fun loadPersistedLocked(codec: LocalDatabaseCodec) {
        val rows = database.chatQueries.selectAllThreads().executeAsList()
        val threadsWithLocalIds = rows.mapNotNull { row ->
            runCatching {
                val remoteId = codec.decrypt(row.remote_id_ciphertext)
                val messages = database.chatQueries
                    .selectMessagesByThreadLocalId(row.local_id)
                    .executeAsList()
                    .mapNotNull { messageRow ->
                        runCatching {
                            LocalChatMessage(
                                id = codec.decrypt(messageRow.remote_id_ciphertext),
                                chatId = remoteId,
                                sender = messageRow.sender_ciphertext?.let { codec.decrypt(it) },
                                encryptedChunks = json.decodeFromString<List<String>>(
                                    codec.decrypt(messageRow.encrypted_chunks_json_ciphertext),
                                ),
                                timestamp = codec.decrypt(messageRow.timestamp_ciphertext),
                                isService = messageRow.is_service != 0L,
                                isMine = messageRow.is_mine?.let { it != 0L },
                                deliveryStatus = messageRow.delivery_status_ciphertext
                                    ?.let { codec.decrypt(it) }
                                    ?.takeIf(String::isNotBlank)
                                    ?.let(DeliveryStatus::valueOf),
                                position = messageRow.position,
                                messageType = codec.decrypt(messageRow.message_type_ciphertext),
                                fromUserId = messageRow.from_user_id_ciphertext?.let { codec.decrypt(it) },
                                toUserId = messageRow.to_user_id_ciphertext?.let { codec.decrypt(it) },
                            )
                        }.getOrNull()
                    }
                row.local_id to LocalChatThread(
                    id = remoteId,
                    title = codec.decrypt(row.title_ciphertext),
                    subtitle = codec.decrypt(row.subtitle_ciphertext),
                    typeRaw = codec.decrypt(row.chat_type_ciphertext),
                    avatarInitials = codec.decrypt(row.avatar_initials_ciphertext),
                    avatarAccent = runCatching {
                        AvatarAccent.valueOf(codec.decrypt(row.avatar_accent_ciphertext))
                    }.getOrDefault(AvatarAccent.Sky),
                    unreadCount = row.unread_count.toInt(),
                    messages = messages,
                    invitationStatus = codec.decrypt(row.invitation_status_ciphertext).ifBlank {
                        INVITATION_STATUS_NONE
                    },
                )
            }.getOrNull()
        }
        threadLocalIdsByRemoteId = threadsWithLocalIds.associate { (localId, thread) -> thread.id to localId }
        threadsState.value = threadsWithLocalIds.map { (_, thread) -> thread }.sortForDisplay()
        loaded = true
    }

    private suspend fun replaceMessagesByThreadLocalId(
        threadLocalId: String,
        messages: List<PreparedMessageRow>,
        codec: LocalDatabaseCodec,
    ) {
        val inserts = messages.map { prepareInsert(it, codec) }
        database.transaction {
            database.chatQueries.deleteMessagesByThreadLocalId(threadLocalId)
            inserts.forEach { it() }
        }
    }

    private suspend fun prepareInsert(prepared: PreparedMessageRow, codec: LocalDatabaseCodec): () -> Unit {
        val message = prepared.message
        val id = codec.encrypt(message.id)
        val sender = message.sender?.let { codec.encrypt(it) }
        val chunks = codec.encrypt(json.encodeToString(message.encryptedChunks))
        val timestamp = codec.encrypt(message.timestamp)
        val delivery = message.deliveryStatus?.name?.let { codec.encrypt(it) }
        val type = codec.encrypt(message.messageType)
        val from = message.fromUserId?.let { codec.encrypt(it) }
        val to = message.toUserId?.let { codec.encrypt(it) }
        return {
            database.chatQueries.insertMessage(
                local_id = prepared.localId,
                thread_local_id = prepared.threadLocalId,
                remote_id_ciphertext = id,
                sender_ciphertext = sender,
                encrypted_chunks_json_ciphertext = chunks,
                timestamp_ciphertext = timestamp,
                is_service = if (message.isService) 1L else 0L,
                is_mine = message.isMine?.let { if (it) 1L else 0L },
                delivery_status_ciphertext = delivery,
                position = message.position,
                message_type_ciphertext = type,
                from_user_id_ciphertext = from,
                to_user_id_ciphertext = to,
            )
        }
    }

    private suspend fun existingLocalMessageId(threadLocalId: String, remoteMessageId: String): String? {
        val codec = codec()
        return database.chatQueries.selectMessagesByThreadLocalId(threadLocalId).executeAsList()
            .firstOrNull { row ->
                runCatching { codec.decrypt(row.remote_id_ciphertext) == remoteMessageId }.getOrDefault(false)
            }
            ?.local_id
    }

    private suspend fun codec(): LocalDatabaseCodec {
        val existingKey = secureKeyValueStorage.getStringOrNull(LOCAL_DATABASE_KEY)
        if (!existingKey.isNullOrBlank()) {
            return LocalDatabaseCodec(existingKey)
        }

        val existingRows = database.chatQueries.selectThreadCount().executeAsOne()
        if (existingRows > 0L) {
            error("Local chat database key is unavailable.")
        }

        val generatedKey = encryptionService.generateAttachmentKey().key
        secureKeyValueStorage.putString(LOCAL_DATABASE_KEY, generatedKey)
        return LocalDatabaseCodec(generatedKey)
    }

    private fun mergeMessages(
        existingMessages: List<LocalChatMessage>,
        incomingMessages: List<LocalChatMessage>,
    ): List<LocalChatMessage> {
        val merged = existingMessages.associateBy(LocalChatMessage::id).toMutableMap()
        incomingMessages.forEach { incoming ->
            val matchingLocalEchoId = if (incoming.isMine == true && !incoming.id.isLocalEchoMessageId()) {
                merged.values.firstOrNull { existing ->
                    existing.id.isLocalEchoMessageId() && existing.hasSameLocalEchoFingerprint(incoming)
                }?.id
            } else {
                null
            }
            if (matchingLocalEchoId != null) {
                merged.remove(matchingLocalEchoId)
            } else if (incoming.id.isLocalEchoMessageId() && merged.values.any { existing ->
                    !existing.id.isLocalEchoMessageId() && existing.hasSameLocalEchoFingerprint(incoming)
                }
            ) {
                return@forEach
            }

            val existing = merged[incoming.id]
            merged[incoming.id] = if (existing == null) {
                incoming
            } else {
                incoming.copy(
                    sender = incoming.sender ?: existing.sender,
                    encryptedChunks = incoming.encryptedChunks.ifEmpty { existing.encryptedChunks },
                    timestamp = incoming.timestamp.ifBlank { existing.timestamp },
                    isService = incoming.isService,
                    isMine = incoming.isMine ?: existing.isMine,
                    deliveryStatus = incoming.deliveryStatus ?: existing.deliveryStatus,
                    position = existing.position,
                    messageType = incoming.messageType.ifBlank { existing.messageType },
                    fromUserId = incoming.fromUserId ?: existing.fromUserId,
                    toUserId = incoming.toUserId ?: existing.toUserId,
                )
            }
        }
        return merged.values.sortedBy(LocalChatMessage::position)
    }

    private fun newLocalId(prefix: String): String {
        return "$prefix-${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
    }

    private data class PreparedThreadRow(
        val localId: String,
        val thread: LocalChatThread,
    )

    private data class PreparedMessageRow(
        val localId: String,
        val threadLocalId: String,
        val message: LocalChatMessage,
    )

    private companion object {
        private const val LOCAL_DATABASE_KEY = "chat.local_database.key"
        private const val INVITATION_STATUS_NONE = "none"
    }
}

@OptIn(ExperimentalEncodingApi::class)
private class LocalDatabaseCodec(
    private val key: String,
) {
    suspend fun encrypt(value: String): String {
        return Base64.encode(ChaCha20Poly1305CryptoManager.encrypt(value.encodeToByteArray(), key))
    }

    suspend fun decrypt(value: String): String {
        return ChaCha20Poly1305CryptoManager.decrypt(Base64.decode(value), key).decodeToString()
    }
}

private fun LocalChatMessage.hasSameLocalEchoFingerprint(other: LocalChatMessage): Boolean {
    return !isService &&
        !other.isService &&
        isMine == true &&
        other.isMine == true &&
        fromUserId == other.fromUserId &&
        toUserId == other.toUserId &&
        encryptedChunks.isNotEmpty() &&
        encryptedChunks == other.encryptedChunks
}

private fun Collection<LocalChatThread>.sortForDisplay(): List<LocalChatThread> {
    return sortedByDescending { thread ->
        thread.messages.asSequence().filterNot(LocalChatMessage::isHiddenProfileEvent)
            .maxOfOrNull(LocalChatMessage::timestamp).orEmpty()
    }
}
