package org.debs.kalog.feature.chat.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.crypto.GeneratedAttachmentKey
import org.debs.kalog.core.crypto.GeneratedKeyPair
import org.debs.kalog.core.crypto.PrivateKeyRef
import org.debs.kalog.feature.chat.data.currentUserDisplayName
import org.debs.kalog.feature.chat.data.cache.ChatAttachmentFileCache
import org.debs.kalog.feature.chat.data.cache.EncryptedCachedAttachmentPart
import org.debs.kalog.feature.chat.data.cache.NoOpChatAttachmentFileCache
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.crypto.ChatMessageCipher
import org.debs.kalog.feature.chat.data.crypto.ChatParticipantKey
import org.debs.kalog.feature.chat.data.local.ChatLocalDataSource
import org.debs.kalog.feature.chat.data.local.LocalChatMessage
import org.debs.kalog.feature.chat.data.local.LocalChatThread
import org.debs.kalog.feature.chat.data.local.isLocalEchoMessageId
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.debs.kalog.feature.chat.data.remote.ChatRemoteDataSource
import org.debs.kalog.feature.chat.data.remote.api.ChatHttpFailure
import org.debs.kalog.feature.chat.data.profile.ProfileExchange
import org.debs.kalog.feature.chat.data.profile.ProfileStore
import org.debs.kalog.feature.chat.data.profile.ProfileView
import org.debs.kalog.feature.chat.data.profile.AvatarFiles
import org.debs.kalog.feature.chat.data.remote.RemoteCreateSelfChatResult
import org.debs.kalog.feature.chat.data.remote.RemoteChatInfo
import org.debs.kalog.feature.chat.data.remote.RemoteChatSummary
import org.debs.kalog.feature.chat.data.remote.RemoteChatUser
import org.debs.kalog.feature.chat.data.remote.RemoteMessage
import org.debs.kalog.feature.chat.data.remote.RemotePolledMessages
import org.debs.kalog.feature.chat.data.remote.RemoteSendPayload
import org.debs.kalog.feature.chat.data.remote.ServiceMessageData
import org.debs.kalog.feature.chat.domain.model.ChatAttachment
import org.debs.kalog.feature.chat.domain.model.ChatAttachmentEncryptionSpec
import org.debs.kalog.feature.chat.domain.model.ChatAttachmentPart
import org.debs.kalog.feature.chat.domain.model.ChatInvitationNotification
import org.debs.kalog.feature.chat.domain.model.ChatNotificationMessage
import org.debs.kalog.feature.chat.domain.model.ChatParticipant
import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome
import org.debs.kalog.feature.chat.domain.model.ChatType
import org.debs.kalog.feature.chat.domain.model.DeliveryStatus
import org.debs.kalog.feature.chat.domain.model.PreparedChatAttachment
import org.debs.kalog.feature.chat.domain.repository.ChatInvitationKeyPending
import org.debs.kalog.feature.chat.domain.repository.ChatRecipientKeysPending
import org.debs.kalog.feature.chat.domain.repository.ChatRepository
import org.debs.kalog.feature.chat.localization.chatLocalized
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Serializable
private data class AccountKeySyncServiceData(
    @SerialName("eventId") val eventId: String,
    @SerialName("originDeviceId") val originDeviceId: String,
    @SerialName("chatId") val chatId: String,
    @SerialName("chatType") val chatType: String,
    @SerialName("publicKey") val publicKey: String,
    @SerialName("privateKeyRef") val privateKeyRef: String,
    @SerialName("createdAtEpochMillis") val createdAtEpochMillis: Long,
)

@Serializable
private data class AccountKeySyncRequestServiceData(
    @SerialName("eventId") val eventId: String,
    @SerialName("originDeviceId") val originDeviceId: String,
    @SerialName("chatId") val chatId: String,
    @SerialName("createdAtEpochMillis") val createdAtEpochMillis: Long,
)

internal class OfflineFirstChatRepository(
    private val localDataSource: ChatLocalDataSource,
    private val remoteDataSource: ChatRemoteDataSource,
    private val chatMessageCipher: ChatMessageCipher,
    private val chatKeyStore: ChatKeyStore,
    private val encryptionService: EncryptionService,
    private val chatPreferencesDataSource: ChatPreferencesDataSource,
    private val json: Json,
    private val attachmentFileCache: ChatAttachmentFileCache = NoOpChatAttachmentFileCache,
    private val profileStore: ProfileStore? = null,
    private val profileExchange: ProfileExchange? = null,
    private val avatarFiles: AvatarFiles? = null,
    private val avatarManager: org.debs.kalog.feature.chat.data.profile.AvatarManager? = null,
    private val alerts: ChatAlerts? = null,
) : ChatRepository {
    private val sessionMutex = Mutex()
    private val messagePollMutex = Mutex()
    private val chatStateMutex = Mutex()
    private val activePresenceId = MutableStateFlow<String?>(null)
    private val completedMessagePolls = MutableStateFlow(0L)
    private val syncRetrying = MutableStateFlow(false)
    private val paginationStates = MutableStateFlow<Map<String, MessagePaginationState>>(emptyMap())
    private var sessionStarted = false
    internal var lastPollTimestamp: String? = null
    private val syncLoopJob = MutableStateFlow<Job?>(null)
    private val workerJob = MutableStateFlow<Job?>(null)
    private val syncEnabled = MutableStateFlow(true)
    private val profileView = profileStore?.view ?: MutableStateFlow(ProfileView())
    private val attachmentDownloadCoordinator = ChatAttachmentDownloadCoordinator(
        remoteDataSource = remoteDataSource,
        encryptionService = encryptionService,
        attachmentFileCache = attachmentFileCache,
    )

    override suspend fun startSession() {
        syncEnabled.value = true

        sessionMutex.withLock {
            if (sessionStarted) return

            try {
                if (chatKeyStore.requiresFreshIdentity()) {
                    remoteDataSource.clearSession()
                    localDataSource.clearAll()
                    attachmentDownloadCoordinator.clearAll()
                    chatKeyStore.resetIdentityKeys(encryptionService::deletePrivateKey)
                }
                localDataSource.loadPersisted()
                restoreLastPollTimestamp()
                bootstrapSession()
                avatarManager?.resumePending()
                sessionStarted = true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // Allow future retries when bootstrap fails.
            }
        }
    }

    override fun observeSyncRetrying() = syncRetrying.asStateFlow()

    override suspend fun runSyncLoop() = syncLoop(background = false)

    override suspend fun runBackgroundSyncLoop() = syncLoop(background = true)

    @OptIn(kotlin.uuid.ExperimentalUuidApi::class)
    private suspend fun syncLoop(background: Boolean) {
        val presenceId = if (background) null else kotlin.uuid.Uuid.random().toString()
        val loopJob = currentCoroutineContext()[Job]
        syncEnabled.value = true
        syncLoopJob.value = loopJob
        var retry = CHAT_SYNC_RETRY_DELAY_MS
        var wait = BACKGROUND_POLL_SECONDS

        try {
            while (currentCoroutineContext().isActive && syncEnabled.value) {
                val pollStartedAt = TimeSource.Monotonic.markNow()
                try {
                    if (background && !canReceiveInBackground()) {
                        delay(60_000L)
                        continue
                    }
                    startSession()
                    ensureUserSession()
                    if (presenceId != null) activePresenceId.value = presenceId
                    pollNewMessages(if (background) wait else null)
                    retry = CHAT_SYNC_RETRY_DELAY_MS
                    throttleSuccessfulPollIteration(pollStartedAt)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    syncRetrying.value = !background
                    delay(retry)
                    if (background) {
                        wait = (wait / 2).coerceAtLeast(30)
                        retry = (retry * 2).coerceAtMost(60_000L)
                    }
                }
            }
        } finally {
            if (syncLoopJob.compareAndSet(loopJob, null)) syncRetrying.value = false
            if (presenceId != null && activePresenceId.compareAndSet(presenceId, null) &&
                (alerts == null || alerts.networkRevision.value != null)
            ) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(1_500) {
                        try {
                            remoteDataSource.leavePresence(presenceId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Unit
                        }
                    }
                }
            }
        }
    }

    override suspend fun getCurrentUserId(): String? {
        startSession()
        return chatKeyStore.currentUserId()
    }

    override suspend fun clearAllData() {
        syncEnabled.value = false
        val currentJob = currentCoroutineContext()[Job]
        for (job in listOfNotNull(syncLoopJob.value, workerJob.value)) {
            if (job !== currentJob) job.cancelAndJoin()
        }
        alerts?.reset()
        avatarManager?.reset()
        profileExchange?.reset()
        avatarFiles?.reset()
        remoteDataSource.clearSession()
        sessionStarted = false
        lastPollTimestamp = null
        paginationStates.value = emptyMap()
        deleteStoredPrivateKeys(localDataSource.observeThreads().value.map(LocalChatThread::id))
        localDataSource.clearAll()
        chatPreferencesDataSource.clearAll()
        chatKeyStore.clearAll()
        attachmentDownloadCoordinator.clearAll()
    }

    override suspend fun clearCachedAttachments(): Int {
        return attachmentDownloadCoordinator.clearCachedAttachments()
    }

    override suspend fun clearCachedAttachmentsOlderThan(ageMillis: Long): Int {
        return attachmentDownloadCoordinator.clearCachedAttachmentsOlderThan(ageMillis)
    }

    override suspend fun closeChat() {
        attachmentDownloadCoordinator.cancelAll()
        chatPreferencesDataSource.clearLastOpenedChatId()
    }

    override fun observeChats() = combine(localDataSource.observeThreads(), profileView) { threads, _ ->
        threads.map { thread ->
            thread.toDomain(
                profiles = profileStore,
                directPeer = directPeer(thread),
                chatMessageCipher = chatMessageCipher,
                chatPreferencesDataSource = chatPreferencesDataSource,
                loadAttachmentFiles = false,
            )
        }
    }

    override fun observeChat(chatId: String) = combine(
        localDataSource.observeThreads(),
        paginationStates,
        profileView,
        attachmentDownloadCoordinator.cachedAttachmentFiles,
        attachmentDownloadCoordinator.attachmentLoadStates,
    ) { threads, states, _, cachedFiles, loadStates ->
        val thread = threads.firstOrNull { it.id == chatId } ?: return@combine null
        val paginationState = states[chatId] ?: MessagePaginationState()
        val domainThread = thread.toDomain(
            profiles = profileStore,
            directPeer = directPeer(thread),
            hasMoreMessages = paginationState.hasMore,
            isLoadingMoreMessages = paginationState.isLoading,
            chatMessageCipher = chatMessageCipher,
            chatPreferencesDataSource = chatPreferencesDataSource,
            cachedAttachmentFiles = cachedFiles,
            attachmentLoadStates = loadStates,
            loadAttachmentFiles = false,
        )
        attachmentDownloadCoordinator.scheduleAttachmentDownloads(domainThread)
        domainThread
    }

    override suspend fun requestAttachmentDownload(chatId: String, attachmentId: String) {
        val attachment = findAttachmentInChat(chatId, attachmentId) ?: return
        attachmentDownloadCoordinator.activateChat(chatId)
        attachmentDownloadCoordinator.scheduleAttachmentDownload(
            chatId = chatId,
            attachment = attachment,
            userInitiated = true,
        )
    }

    private suspend fun directPeer(thread: LocalChatThread): String? {
        if (thread.typeRaw.toChatType() != ChatType.Personal) return null
        return chatKeyStore.participantsFor(thread.id).firstOrNull { !it.isCurrentUser }?.userId
    }

    override suspend fun markRead(chatId: String) {
        if (localDataSource.observeThreads().value.any { it.id == chatId && it.unreadCount > 0 }) {
            localDataSource.markChatOpened(chatId)
        }
    }

    override suspend fun openChat(chatId: String) {
        attachmentDownloadCoordinator.activateChat(chatId)
        startSession()
        ensureUserSession()
        if (alerts == null || alerts.visibleChat == chatId) markRead(chatId)
        chatPreferencesDataSource.saveLastOpenedChatId(chatId)
        syncChat(chatId)
        initializePaginationFromLoadedMessages(chatId)
        profileExchange?.enter(chatId)
    }

    override suspend fun refreshChatMessages(chatId: String): Boolean {
        startSession()
        ensureUserSession()

        val beforeMessageIds = localDataSource.observeThreads().value
            .firstOrNull { thread -> thread.id == chatId }
            ?.messages
            ?.mapTo(mutableSetOf(), LocalChatMessage::id)
            .orEmpty()

        pollNewMessages()

        val afterMessageIds = localDataSource.observeThreads().value
            .firstOrNull { thread -> thread.id == chatId }
            ?.messages
            ?.mapTo(mutableSetOf(), LocalChatMessage::id)
            .orEmpty()

        return afterMessageIds.any { messageId -> messageId !in beforeMessageIds }
    }

    private suspend fun appendLocalEchoMessage(
        chatId: String,
        currentUserId: String,
        chunks: List<String>,
    ) {
        val nextPosition = localDataSource.nextMessagePosition(chatId)
        localDataSource.appendMessages(
            chatId = chatId,
            messages = listOf(
                LocalChatMessage(
                    id = newLocalEchoMessageId(),
                    chatId = chatId,
                    sender = currentUserDisplayName(),
                    encryptedChunks = chunks,
                    timestamp = Clock.System.now().toString(),
                    isService = false,
                    isMine = true,
                    deliveryStatus = DeliveryStatus.Sent,
                    position = nextPosition,
                    messageType = "default",
                    fromUserId = currentUserId,
                    toUserId = currentUserId,
                ),
            ),
        )
    }

    private suspend fun findAttachmentInChat(
        chatId: String,
        attachmentId: String,
    ): ChatAttachment? {
        val thread = localDataSource.observeThreads().value.firstOrNull { it.id == chatId } ?: return null
        thread.messages
            .filterNot { message -> message.isService }
            .forEach { message ->
                val payload = runCatching<DecodedUserMessagePayload?> {
                    val decryptedBody = if (message.encryptedChunks.isEmpty()) {
                        ""
                    } else {
                        chatMessageCipher.decryptIncomingBody(
                            chatId = chatId,
                            chunks = message.encryptedChunks,
                            isEncrypted = true,
                        ) ?: return@runCatching null
                    }
                    decryptedBody.toIncomingMessagePayload()
                }.getOrNull()
                payload?.attachments?.firstOrNull { attachment -> attachment.id == attachmentId }?.let { attachment ->
                    return attachment
                }
            }
        return null
    }

    override suspend fun loadMoreMessages(chatId: String): Boolean {
        startSession()
        ensureUserSession()

        val currentState = paginationStates.value[chatId] ?: MessagePaginationState()
        if (!currentState.hasMore || currentState.isLoading) return false

        val currentOffset = maxOf(
            currentState.nextOffset,
            loadedMessageCount(chatId),
        )
        updatePaginationState(chatId) { it.copy(isLoading = true) }
        return try {
            val history = remoteDataSource.getMessageHistory(
                chatId = chatId,
                offset = currentOffset,
                limit = DEFAULT_MESSAGES_PAGE_SIZE,
            )
            if (history.isEmpty()) {
                updatePaginationState(chatId) { state -> state.copy(hasMore = false, isLoading = false) }
                return false
            }

            val orderedMessages = normalizeMessagesOldestFirst(history)
            val currentUserId = requireCurrentUserId()
            if (loadedMessageCount(chatId) == 0) {
                localDataSource.replaceMessages(
                    chatId = chatId,
                    messages = orderedMessages.mapIndexed { index, message ->
                        message.toLocal(
                            currentUserId = currentUserId,
                            position = index.toLong() + 1,
                        )
                    },
                )
            } else {
                val startPosition = localDataSource.previousMessagePosition(chatId) - orderedMessages.size + 1
                localDataSource.prependMessages(
                    chatId = chatId,
                    messages = orderedMessages.mapIndexed { index, message ->
                        message.toLocal(
                            currentUserId = currentUserId,
                            position = startPosition + index,
                        )
                    },
                )
            }
            updatePaginationState(chatId) { state ->
                state.copy(
                    nextOffset = currentOffset + history.size,
                    hasMore = history.size >= DEFAULT_MESSAGES_PAGE_SIZE,
                    isLoading = false,
                )
            }
            true
        } catch (error: CancellationException) {
            updatePaginationState(chatId) { state -> state.copy(isLoading = false) }
            throw error
        } catch (_: Throwable) {
            updatePaginationState(chatId) { state -> state.copy(isLoading = false) }
            false
        }
    }

    override suspend fun sendMessage(
        chatId: String,
        plainText: String,
        attachments: List<PreparedChatAttachment>,
    ) {
        startSession()
        ensureUserSession()
        val currentUserId = requireCurrentUserId()
        val recipients = prepareChatRecipientsForSending(chatId, currentUserId)

        val payloads = chatMessageCipher.encryptOutgoing(recipients, buildMessagePayload(plainText, attachments))
        val localEchoPayload = payloads.first { payload -> payload.recipientId == currentUserId }

        remoteDataSource.sendMessage(
            chatId = chatId,
            payloads = payloads.map { payload ->
                RemoteSendPayload(
                    recipientId = payload.recipientId,
                    chunks = payload.chunks,
                )
            },
        )

        appendLocalEchoMessage(
            chatId = chatId,
            currentUserId = currentUserId,
            chunks = localEchoPayload.chunks,
        )
        if (alerts == null || alerts.visibleChat == chatId) markRead(chatId)
    }

    override suspend fun prepareAttachment(
        chatId: String,
        attachment: ChatAttachment,
        onUploadProgress: (bytesSent: Long, totalBytes: Long) -> Unit,
    ): PreparedChatAttachment {
        startSession()
        ensureUserSession()

        val generatedKey = encryptionService.generateAttachmentKey()
        val sourceSizeBytes = attachment.contentBytes?.size?.toLong() ?: attachment.sizeBytes
        val shouldUseChunkedUpload = sourceSizeBytes != null &&
            sourceSizeBytes > ATTACHMENT_UPLOAD_CHUNK_BYTES &&
            (attachment.contentBytes != null || attachment.localUri != null)

        if (shouldUseChunkedUpload) {
            return prepareChunkedAttachment(
                chatId = chatId,
                attachment = attachment,
                key = generatedKey,
                totalBytes = sourceSizeBytes,
                onUploadProgress = onUploadProgress,
            )
        }

        val uploadReservation = remoteDataSource.initAttachmentUpload()
        val plainBytes = attachment.contentBytes ?: attachment.localUri?.let { localUri ->
            attachmentFileCache.readBytes(localUri)
        } ?: error(
            chatLocalized(
                en = "Unable to read attachment bytes.",
                ru = "Не удалось прочитать данные вложения.",
            ),
        )
        val encryptedBytes = encryptionService.encryptAttachment(plainBytes, generatedKey.key)
        attachmentFileCache.putEncrypted(
            attachmentId = uploadReservation.attachmentId,
            fileName = attachment.name,
            mimeType = attachment.mimeType,
            encryptedBytes = encryptedBytes,
            plainSizeBytes = plainBytes.size.toLong(),
            decryptionKey = generatedKey.key,
        )
        remoteDataSource.uploadAttachment(
            attachmentId = uploadReservation.attachmentId,
            uploadToken = uploadReservation.uploadToken,
            bytes = encryptedBytes,
            contentType = attachment.mimeType,
            onProgress = onUploadProgress,
        )

        val preparedAttachment = attachment.copy(
            id = uploadReservation.attachmentId,
            encryptionKeyId = uploadReservation.attachmentId,
            contentBytes = null,
            localUri = null,
        )
        return PreparedChatAttachment(
            attachment = preparedAttachment,
            encryption = ChatAttachmentEncryptionSpec(
                uuid = uploadReservation.attachmentId,
                key = generatedKey.key,
                algorithm = generatedKey.algorithmLabel,
                sizeBits = generatedKey.sizeBits,
            ),
        )
    }

    private suspend fun prepareChunkedAttachment(
        chatId: String,
        attachment: ChatAttachment,
        key: GeneratedAttachmentKey,
        totalBytes: Long,
        onUploadProgress: (bytesSent: Long, totalBytes: Long) -> Unit,
    ): PreparedChatAttachment {
        val firstReservation = remoteDataSource.initAttachmentUpload()
        val parts = mutableListOf<ChatAttachmentPart>()
        val encryptedCacheParts = mutableListOf<EncryptedCachedAttachmentPart>()
        var offset = 0L
        var uploadedBytes = 0L
        var index = 0

        while (offset < totalBytes) {
            val plainChunk = readAttachmentChunk(attachment, offset, ATTACHMENT_UPLOAD_CHUNK_BYTES)
                ?: error(
                    chatLocalized(
                        en = "Unable to read attachment chunk.",
                        ru = "Не удалось прочитать фрагмент вложения.",
                    ),
                )
            if (plainChunk.isEmpty()) break

            val reservation = if (index == 0) {
                firstReservation
            } else {
                remoteDataSource.initAttachmentUpload()
            }
            val encryptedBytes = encryptionService.encryptAttachment(plainChunk, key.key)
            val uploadedBeforeChunk = uploadedBytes
            remoteDataSource.uploadAttachment(
                attachmentId = reservation.attachmentId,
                uploadToken = reservation.uploadToken,
                bytes = encryptedBytes,
                contentType = attachment.mimeType,
            ) { bytesSent, encryptedTotalBytes ->
                val plainBytesSent = if (encryptedTotalBytes > 0L) {
                    ((bytesSent * plainChunk.size) / encryptedTotalBytes)
                        .coerceIn(0L, plainChunk.size.toLong())
                } else {
                    0L
                }
                onUploadProgress(
                    (uploadedBeforeChunk + plainBytesSent).coerceAtMost(totalBytes),
                    totalBytes,
                )
            }

            parts += ChatAttachmentPart(
                id = reservation.attachmentId,
                index = index,
                sizeBytes = plainChunk.size.toLong(),
            )
            encryptedCacheParts += EncryptedCachedAttachmentPart(
                id = reservation.attachmentId,
                index = index,
                encryptedBytes = encryptedBytes,
                plainSizeBytes = plainChunk.size.toLong(),
                decryptionKey = key.key,
            )
            uploadedBytes += plainChunk.size
            offset += plainChunk.size
            index += 1

            if (plainChunk.size < ATTACHMENT_UPLOAD_CHUNK_BYTES) break
        }

        check(parts.isNotEmpty()) {
            chatLocalized(
                en = "Attachment did not produce any upload chunks.",
                ru = "Вложение не удалось разбить на фрагменты для загрузки.",
            )
        }

        val preparedAttachment = attachment.copy(
            id = firstReservation.attachmentId,
            encryptionKeyId = firstReservation.attachmentId,
            sizeBytes = attachment.sizeBytes ?: totalBytes,
            contentBytes = null,
            localUri = null,
            chunkSizeBytes = ATTACHMENT_UPLOAD_CHUNK_BYTES.toLong(),
            parts = parts,
        )
        attachmentFileCache.putEncryptedFromChunks(
            attachmentId = firstReservation.attachmentId,
            fileName = attachment.name,
            mimeType = attachment.mimeType,
            plainSizeBytes = totalBytes,
        ) { append ->
            encryptedCacheParts.forEach { part -> append(part) }
        }
        return PreparedChatAttachment(
            attachment = preparedAttachment,
            encryption = ChatAttachmentEncryptionSpec(
                uuid = firstReservation.attachmentId,
                key = key.key,
                algorithm = key.algorithmLabel,
                sizeBits = key.sizeBits,
                parts = parts,
                chunkSizeBytes = ATTACHMENT_UPLOAD_CHUNK_BYTES.toLong(),
            ),
        )
    }

    private suspend fun readAttachmentChunk(
        attachment: ChatAttachment,
        offset: Long,
        length: Int,
    ): ByteArray? {
        attachment.contentBytes?.let { bytes ->
            if (offset >= bytes.size) return ByteArray(0)
            val startIndex = offset.toInt()
            val endIndex = minOf(startIndex + length, bytes.size)
            return bytes.copyOfRange(startIndex, endIndex)
        }

        return attachment.localUri?.let { localUri ->
            attachmentFileCache.readBytes(localUri, offset, length)
        }
    }

    override suspend fun createDirectChat(targetUserId: String): String {
        startSession()
        ensureUserSession()
        val chatKeyPair = generateChatKeyPair()

        val chat = remoteDataSource.createDirectChat(
            targetUserId = targetUserId,
            publicKey = chatKeyPair.publicKey,
        )
        chatKeyStore.saveChatKeyPair(chat.id, chatKeyPair.publicKey, chatKeyPair.privateKeyRef)
        syncChat(chat.id)
        localDataSource.updateInvitationStatus(chat.id, INVITATION_STATUS_ACCEPTED)
        profileExchange?.invitationAccepted(chat.id, targetUserId)
        publishChatKeySyncSafely(chat.id)
        return chat.id
    }

    override suspend fun createGroupChat(publicKey: String?): String {
        startSession()
        ensureUserSession()
        val generatedChatKeyPair = if (publicKey == null) generateChatKeyPair() else null

        val chat = remoteDataSource.createGroupChat(generatedChatKeyPair?.publicKey ?: publicKey.orEmpty())
        generatedChatKeyPair?.let { keyPair ->
            chatKeyStore.saveChatKeyPair(chat.id, keyPair.publicKey, keyPair.privateKeyRef)
        }
        syncChat(chat.id)
        localDataSource.updateInvitationStatus(chat.id, INVITATION_STATUS_ACCEPTED)
        publishChatKeySyncSafely(chat.id)
        return chat.id
    }

    override suspend fun ensureSelfChat(): String {
        startSession()
        ensureUserSession()
        return ensureSelfChatInternal()
    }

    override suspend fun inviteUserToChat(chatId: String, userId: String) {
        startSession()
        ensureUserSession()

        remoteDataSource.inviteUserToChat(chatId, userId)
        syncChat(chatId)
    }

    override suspend fun leaveGroupChat(chatId: String) {
        startSession()
        ensureUserSession()

        remoteDataSource.leaveGroupChat(chatId)
        removeLocalChat(chatId)
        paginationStates.value = paginationStates.value - chatId
    }

    override suspend fun setGroupChatPublicKey(chatId: String, publicKey: String) {
        startSession()
        ensureUserSession()

        remoteDataSource.setGroupChatPublicKey(chatId, publicKey)
        syncChatParticipants(chatId)
    }

    override suspend fun renameChatLocally(chatId: String, newTitle: String) {
        chatPreferencesDataSource.saveChatTitle(chatId, newTitle)
        localDataSource.updateChatTitle(chatId, newTitle)
    }

    override suspend fun getChatParticipants(chatId: String): List<ChatParticipant> {
        return chatKeyStore.participantsFor(chatId).map { participant ->
            val resolvedDisplayName = if (!participant.isCurrentUser) {
                profileStore?.displayNameOrNull(participant.userId) ?: participant.displayName
            } else {
                participant.displayName
            }
            ChatParticipant(
                userId = participant.userId,
                displayName = resolvedDisplayName,
                isCurrentUser = participant.isCurrentUser,
            )
        }
    }

    override suspend fun acceptChatInvitation(chatId: String) {
        startSession()
        ensureUserSession()

        val keyReady = chatStateMutex.withLock {
            syncChatParticipants(chatId)
            val registered = ensureChatKeyRegistered(chatId)
            if (registered) localDataSource.updateInvitationStatus(chatId, INVITATION_STATUS_ACCEPTED)
            registered
        }

        if (!keyReady) {
            requestChatKeySyncSafely(chatId)
            throw ChatInvitationKeyPending()
        }

        profileExchange?.invitationAccepted(chatId)
    }

    override suspend fun declineChatInvitation(chatId: String) {
        startSession()
        ensureUserSession()

        remoteDataSource.leaveChat(chatId)
        removeLocalChat(chatId)
        paginationStates.value = paginationStates.value - chatId
    }

    override suspend fun broadcastNicknameToAllChats() {
        profileExchange?.nicknameChanged()
    }

    override suspend fun findDirectChatWith(userId: String): String? {
        val threads = localDataSource.observeThreads().value
        val currentUserId = chatKeyStore.currentUserId() ?: return null
        for (thread in threads) {
            if (thread.typeRaw.toChatType() != ChatType.Personal) continue
            val participants = chatKeyStore.participantsFor(thread.id)
            val hasTarget = participants.any { it.userId == userId }
            val hasSelf = participants.any { it.userId == currentUserId }
            if (hasTarget && hasSelf) return thread.id
        }
        return null
    }

    private suspend fun ensureChatKeyRegistered(chatId: String): Boolean {
        val currentUserId = chatKeyStore.currentUserId() ?: return false
        val thread = localDataSource.observeThreads().value.firstOrNull { it.id == chatId }
        if (thread?.typeRaw?.toChatType() == ChatType.Self) {
            val keyPair = ensureSelfChatKeyPair(chatId)
            chatKeyStore.saveSelfChatId(chatId)
            chatKeyStore.saveChatKeyPair(chatId, keyPair.publicKey, keyPair.privateKeyRef)
            return true
        }
        val participants = chatKeyStore.participantsFor(chatId)
        val currentUserParticipant = participants.firstOrNull { it.userId == currentUserId }
        val storedPublicKey = chatKeyStore.chatPublicKey(chatId)
        val storedPrivateKeyRef = chatKeyStore.chatPrivateKeyRef(chatId)
        val storedKeyPair = if (!storedPublicKey.isNullOrBlank() && storedPrivateKeyRef != null) {
            GeneratedKeyPair(
                publicKey = storedPublicKey,
                privateKeyRef = storedPrivateKeyRef,
            )
        } else {
            null
        }

        if (
            currentUserParticipant != null &&
            currentUserParticipant.publicKey.isNotBlank() &&
            storedKeyPair != null &&
            currentUserParticipant.publicKey == storedKeyPair.publicKey
        ) {
            return true
        }

        if (currentUserParticipant != null && currentUserParticipant.publicKey.isNotBlank() && storedKeyPair == null) {
            return false
        }

        val keyPair = storedKeyPair ?: run {
            generateChatKeyPair().also { generatedKeyPair ->
                chatKeyStore.saveChatKeyPair(chatId, generatedKeyPair.publicKey, generatedKeyPair.privateKeyRef)
            }
        }

        remoteDataSource.setGroupChatPublicKey(chatId, keyPair.publicKey)
        syncChatParticipants(chatId)
        return true
    }

    private suspend fun prepareChatRecipientsForSending(chatId: String, currentUserId: String): List<ChatParticipantKey> {
        val registered = chatStateMutex.withLock { ensureChatKeyRegistered(chatId) }
        if (!registered) requestChatKeySyncSafely(chatId)
        check(registered) {
            chatLocalized(
                en = "Chat key sync is pending.",
                ru = "РЎРёРЅС…СЂРѕРЅРёР·Р°С†РёСЏ РєР»СЋС‡Р° С‡Р°С‚Р° РµС‰Рµ РЅРµ Р·Р°РІРµСЂС€РµРЅР°.",
            )
        }
        val isPersonal = localDataSource.observeThreads().value
            .firstOrNull { it.id == chatId }
            ?.typeRaw?.toChatType() == ChatType.Personal

        fun needsPeerKeyRefresh(participants: List<ChatParticipantKey>): Boolean {
            val peers = participants.filter { it.userId != currentUserId }
            return (isPersonal || peers.isNotEmpty()) && peers.none { it.publicKey.isNotBlank() }
        }

        var participants = chatKeyStore.participantsFor(chatId)
        val hasOwnKey = participants.any { it.userId == currentUserId && it.publicKey.isNotBlank() }
        if (!hasOwnKey || needsPeerKeyRefresh(participants)) {
            if (hasOwnKey && !isPersonal) {
                refreshParticipantsSafely(setOf(chatId))
            } else {
                syncChatParticipants(chatId)
            }
            participants = chatKeyStore.participantsFor(chatId)
        }
        if (isPersonal && needsPeerKeyRefresh(participants)) throw ChatRecipientKeysPending()

        return participants.filter { it.publicKey.isNotBlank() }
    }

    private suspend fun bootstrapSession() {
        ensureUserSession()
        try {
            syncChats()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Polling and per-chat sync can recover even if the initial chat list sync fails.
        }
    }

    private suspend fun ensureUserSession() {
        val keysRegenerated = ensureTransportKeys()
        if (!keysRegenerated && chatKeyStore.currentUserId() != null && chatKeyStore.serverPublicKey() != null) return

        val session = remoteDataSource.start(requireTransportPublicKey())
        chatKeyStore.saveCurrentUserKeys(
            userId = session.userId,
            publicKey = requireTransportPublicKey(),
            privateKeyRef = requireTransportPrivateKeyRef(),
        )
        chatKeyStore.saveServerPublicKey(session.serverPublicKey)
    }

    private suspend fun ensureTransportKeys(): Boolean {
        val publicKey = chatKeyStore.currentUserPublicKey()
        val privateKeyRef = chatKeyStore.currentUserPrivateKeyRef()
        if (publicKey != null && privateKeyRef != null) return false

        val keyPair = encryptionService.generateKeyPair()
        chatKeyStore.saveCurrentUserKeys(
            userId = chatKeyStore.currentUserId(),
            publicKey = keyPair.publicKey,
            privateKeyRef = keyPair.privateKeyRef,
        )
        return true
    }

    private suspend fun ensureSelfChatInternal(): String {
        chatKeyStore.selfChatId()?.takeIf(String::isNotBlank)?.let { storedChatId ->
            val keyPair = ensureSelfChatKeyPair(storedChatId)
            chatKeyStore.saveChatKeyPair(storedChatId, keyPair.publicKey, keyPair.privateKeyRef)
            val localThread = localDataSource.observeThreads().value.firstOrNull { thread -> thread.id == storedChatId }
            if (localThread != null) return storedChatId
            try {
                syncChat(storedChatId, skipKeyRegistration = true)
                localDataSource.updateInvitationStatus(storedChatId, INVITATION_STATUS_ACCEPTED)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // The stored id can still be opened once the next sync succeeds.
            }
            return storedChatId
        }

        val existingSummary = remoteDataSource.getChats().firstOrNull { chat -> chat.type.isSelfChatType() }
        if (existingSummary != null) {
            val keyPair = ensureSelfChatKeyPair(existingSummary.id)
            rememberSelfChat(existingSummary.id, keyPair)
            syncChat(existingSummary.id, seedMessages = existingSummary.seedMessages, skipKeyRegistration = true)
            localDataSource.updateInvitationStatus(existingSummary.id, INVITATION_STATUS_ACCEPTED)
            return existingSummary.id
        }

        val keyPair = ensureSelfChatKeyPair()
        val createdChatId = when (val result = remoteDataSource.createSelfChat(keyPair.publicKey)) {
            is RemoteCreateSelfChatResult.Created -> result.chat.id
            RemoteCreateSelfChatResult.AlreadyExists -> (
                remoteDataSource.getChats().firstOrNull { chat -> chat.type.isSelfChatType() }
                    ?: error(
                        chatLocalized(
                            en = "Self chat already exists but was not returned by the chat list.",
                            ru = "Self-чат уже существует, но не вернулся в списке чатов.",
                        ),
                    )
            ).id
        }
        rememberSelfChat(createdChatId, keyPair)
        syncChat(createdChatId, skipKeyRegistration = true)
        localDataSource.updateInvitationStatus(createdChatId, INVITATION_STATUS_ACCEPTED)
        return createdChatId
    }

    private suspend fun ensureSelfChatKeyPair(chatId: String? = null): GeneratedKeyPair {
        val publicKey = chatKeyStore.selfChatPublicKey()
            ?: chatId?.let { chatKeyStore.chatPublicKey(it) }
        val privateKeyRef = chatKeyStore.selfChatPrivateKeyRef()
            ?: chatId?.let { chatKeyStore.chatPrivateKeyRef(it) }
        if (!publicKey.isNullOrBlank() && privateKeyRef != null) {
            chatKeyStore.saveSelfChatKeyPair(publicKey, privateKeyRef)
            return GeneratedKeyPair(publicKey = publicKey, privateKeyRef = privateKeyRef)
        }

        val keyPair = generateChatKeyPair()
        chatKeyStore.saveSelfChatKeyPair(keyPair.publicKey, keyPair.privateKeyRef)
        return keyPair
    }

    private suspend fun rememberSelfChat(chatId: String, keyPair: GeneratedKeyPair? = null) {
        chatKeyStore.saveSelfChatId(chatId)
        val savedKeyPair = keyPair ?: run {
            val publicKey = chatKeyStore.selfChatPublicKey()
            val privateKeyRef = chatKeyStore.selfChatPrivateKeyRef()
            if (!publicKey.isNullOrBlank() && privateKeyRef != null) {
                GeneratedKeyPair(publicKey = publicKey, privateKeyRef = privateKeyRef)
            } else {
                null
            }
        }
        if (savedKeyPair != null) {
            chatKeyStore.saveChatKeyPair(chatId, savedKeyPair.publicKey, savedKeyPair.privateKeyRef)
        }
    }

    private suspend fun syncChats() {
        val currentUserId = chatKeyStore.currentUserId() ?: return
        val cursor = lastPollTimestamp
        val chatSummaries = remoteDataSource.getChats().map { chat ->
            if (cursor == null) chat else chat.copy(
                seedMessages = chat.seedMessages.filter { isSameOrNewerTimestamp(cursor, it.createdAt) },
            )
        }
        chatSummaries.firstOrNull { chat -> chat.type.isSelfChatType() }?.let { chat ->
            rememberSelfChat(chat.id)
        }
        val previous = localDataSource.observeThreads().value.associateBy(LocalChatThread::id)
        val existingChatIds = previous.keys
        val listedChatIds = chatSummaries.map(RemoteChatSummary::id).toSet()
        val seedMessages = chatSummaries.flatMap(RemoteChatSummary::seedMessages)

        val threads = chatSummaries.map { chat ->
            buildLocalThreadFromSummary(
                summary = chat,
                currentUserId = currentUserId,
            )
        }

        localDataSource.removeChatsExcept(listedChatIds)
        (existingChatIds - listedChatIds).forEach { removedChatId ->
            profileExchange?.forget(removedChatId)
            chatKeyStore.clearChatState(removedChatId)
        }
        localDataSource.upsertThreads(threads)
        handleServiceMessages(seedMessages)
        if (cursor == null) {
            alerts?.incoming(ChatSyncOutcome.Success(emptyList(), newInvitations(previous)))
            updateLastPollTimestamp(seedMessages.map(RemoteMessage::createdAt) + MIN_POLL_TIMESTAMP)
        }
    }

    private suspend fun canReceiveInBackground(): Boolean =
        chatPreferencesDataSource.isAccountOnboardingCompleted() && !chatKeyStore.requiresFreshIdentity() &&
            chatKeyStore.currentUserId() != null && chatKeyStore.currentUserPrivateKeyRef() != null &&
            chatKeyStore.currentUserPublicKey() != null && chatKeyStore.serverPublicKey() != null

    override suspend fun syncOnceForNotifications(): ChatSyncOutcome {
        val job = currentCoroutineContext()[Job]
        if (!workerJob.compareAndSet(null, job)) return emptyPoll
        return try {
            if (!syncEnabled.value || syncLoopJob.value?.isActive == true) return emptyPoll
            if (alerts != null && !canReceiveInBackground()) return ChatSyncOutcome.SecureStorageLocked
            startSession()
            ensureUserSession()
            pollNewMessages(waitSeconds = WORKER_POLL_SECONDS)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            ChatSyncOutcome.Failed(error.message)
        } finally {
            workerJob.compareAndSet(job, null)
        }
    }

    private suspend fun syncChatParticipants(chatId: String) {
        val currentUserId = requireCurrentUserId()
        val chatInfo = remoteDataSource.getChatInfo(chatId)
        saveChatParticipants(chatId, chatInfo.users, currentUserId)
    }

    private suspend fun syncChat(
        chatId: String,
        seedMessages: List<RemoteMessage> = emptyList(),
        skipKeyRegistration: Boolean = false,
    ) {
        val currentUserId = requireCurrentUserId()
        val missingRegisteredKey = chatStateMutex.withLock {
            val chatInfo = remoteDataSource.getChatInfo(chatId)
            saveChatParticipants(chatId, chatInfo.users, currentUserId)
            val selfChat = chatInfo.type.isSelfChatType()
            if (selfChat) rememberSelfChat(chatInfo.id)

            val registeredKey = chatInfo.users.firstOrNull { it.userId == currentUserId }
                ?.publicKey?.takeIf(String::isNotBlank)
            val localKey = if (!selfChat && !skipKeyRegistration && registeredKey != null) {
                chatKeyStore.chatPrivateKeyRef(chatId)
            } else {
                null
            }
            val status = when {
                selfChat -> INVITATION_STATUS_ACCEPTED
                skipKeyRegistration -> INVITATION_STATUS_NONE
                localKey != null && chatKeyStore.chatPublicKey(chatId) == registeredKey -> INVITATION_STATUS_ACCEPTED
                else -> INVITATION_STATUS_PENDING
            }
            val thread = buildLocalThread(chatInfo, currentUserId, seedMessages)
            localDataSource.upsertThreads(listOf(thread.copy(invitationStatus = status)))
            !selfChat && !skipKeyRegistration && registeredKey != null && localKey == null
        }
        if (missingRegisteredKey) requestChatKeySyncSafely(chatId)
        handleServiceMessages(seedMessages)
    }

    private suspend fun syncUnknownChats(
        chatIds: Set<String>,
        messagesByChatId: Map<String, List<RemoteMessage>>,
    ): Set<String> {
        val inaccessibleChats = mutableSetOf<String>()
        for (chatId in chatIds) {
            try {
                syncChat(chatId)
                val thread = localDataSource.observeThreads().value.firstOrNull { it.id == chatId }
                if (thread?.invitationStatus != INVITATION_STATUS_PENDING ||
                    messagesByChatId[chatId].orEmpty().none { !it.isServiceMessage() }
                ) continue

                chatStateMutex.withLock {
                    if (ensureChatKeyRegistered(chatId)) {
                        localDataSource.updateInvitationStatus(chatId, INVITATION_STATUS_ACCEPTED)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: ChatHttpFailure) {
                if (error.code == 403 || error.code == 404) inaccessibleChats += chatId
            } catch (_: Exception) {
                continue
            }
        }
        return inaccessibleChats
    }

    private suspend fun buildLocalThread(
        chatInfo: RemoteChatInfo,
        currentUserId: String,
        seedMessages: List<RemoteMessage>,
    ): LocalChatThread {
        val existingThread = localDataSource.observeThreads().value.firstOrNull { thread -> thread.id == chatInfo.id }
        val existingMessageIds = existingThread?.messages.orEmpty()
            .mapTo(mutableSetOf(), LocalChatMessage::id)
        val normalizedSeedMessages = normalizeMessagesOldestFirst(seedMessages)
        val seedMessagesStartPosition = existingThread?.lastMessagePosition?.plus(1) ?: 1L
        val savedTitle = chatPreferencesDataSource.getChatTitle(chatInfo.id)
        val resolvedTitle = resolveChatTitle(
            type = chatInfo.type,
            rawTitle = savedTitle ?: chatInfo.title,
            users = chatInfo.users,
            currentUserId = currentUserId,
            fallbackTitle = existingThread?.title.orEmpty(),
        )

        return LocalChatThread(
            id = chatInfo.id,
            title = resolvedTitle,
            subtitle = buildSubtitle(chatInfo.type, chatInfo.users),
            typeRaw = chatInfo.type,
            avatarInitials = buildAvatarInitials(resolvedTitle),
            avatarAccent = buildAvatarAccent(chatInfo.id),
            unreadCount = existingThread?.unreadCount ?: 0,
            messages = normalizedSeedMessages
                .filter { message -> message.id !in existingMessageIds }
                .mapIndexed { index, message ->
                message.toLocal(
                    currentUserId = currentUserId,
                    position = seedMessagesStartPosition + index,
                )
            },
            invitationStatus = if (chatInfo.type.isSelfChatType()) {
                INVITATION_STATUS_ACCEPTED
            } else {
                existingThread?.invitationStatus ?: INVITATION_STATUS_NONE
            },
        )
    }

    private suspend fun buildLocalThreadFromSummary(
        summary: RemoteChatSummary,
        currentUserId: String,
    ): LocalChatThread {
        val existingThread = localDataSource.observeThreads().value.firstOrNull { thread -> thread.id == summary.id }
        val existingMessageIds = existingThread?.messages.orEmpty()
            .mapTo(mutableSetOf(), LocalChatMessage::id)
        val normalizedSeedMessages = normalizeMessagesOldestFirst(summary.seedMessages)
        val seedMessagesStartPosition = existingThread?.lastMessagePosition?.plus(1) ?: 1L
        val savedTitle = chatPreferencesDataSource.getChatTitle(summary.id)
        val resolvedTitle = resolveChatTitle(
            type = summary.type,
            rawTitle = savedTitle ?: summary.title,
            users = emptyList(),
            currentUserId = currentUserId,
            fallbackTitle = existingThread?.title.orEmpty(),
        )

        return LocalChatThread(
            id = summary.id,
            title = resolvedTitle,
            subtitle = existingThread?.subtitle ?: buildSubtitle(summary.type, emptyList()),
            typeRaw = summary.type,
            avatarInitials = buildAvatarInitials(resolvedTitle),
            avatarAccent = buildAvatarAccent(summary.id),
            unreadCount = existingThread?.unreadCount ?: 0,
            messages = normalizedSeedMessages
                .filter { message -> message.id !in existingMessageIds }
                .mapIndexed { index, message ->
                    message.toLocal(
                        currentUserId = currentUserId,
                        position = seedMessagesStartPosition + index,
                    )
                },
            invitationStatus = if (summary.type.isSelfChatType()) {
                INVITATION_STATUS_ACCEPTED
            } else {
                existingThread?.invitationStatus ?: INVITATION_STATUS_NONE
            },
        )
    }

    private suspend fun saveChatParticipants(chatId: String, users: List<RemoteChatUser>, currentUserId: String) {
        chatKeyStore.saveParticipants(
            chatId = chatId,
            participants = users.map { user ->
                val savedNickname = if (user.userId != currentUserId) {
                    profileStore?.view?.value?.contacts?.get(user.userId)?.name
                } else {
                    null
                }
                ChatParticipantKey(
                    userId = user.userId,
                    displayName = when {
                        user.userId == currentUserId -> currentUserDisplayName()
                        savedNickname != null -> savedNickname
                        else -> user.userId
                    },
                    publicKey = user.publicKey,
                    isCurrentUser = user.userId == currentUserId,
                )
            },
        )
    }

    private suspend fun resolveChatTitle(
        type: String,
        rawTitle: String,
        users: List<RemoteChatUser>,
        currentUserId: String,
        fallbackTitle: String,
    ): String {
        if (type.toChatType() == ChatType.Self) {
            return SELF_CHAT_TITLE
        }
        if (type.toChatType() != ChatType.Personal) {
            return rawTitle.ifBlank { fallbackTitle }
        }

        val titleFromUserId = rawTitle
            .takeIf(String::isNotBlank)
            ?.let { title -> chatPreferencesDataSource.getUserNickname(title) }
        if (titleFromUserId != null) return titleFromUserId

        val titleFromParticipants = buildPersonalChatTitle(
            type = type,
            users = users,
            currentUserId = currentUserId,
            chatPreferencesDataSource = chatPreferencesDataSource,
        )
        return rawTitle.ifBlank { titleFromParticipants.ifBlank { fallbackTitle } }
    }

    private suspend fun removeLocalChat(chatId: String) {
        profileExchange?.forget(chatId)
        deletePrivateKeyRef(chatKeyStore.chatPrivateKeyRef(chatId))
        val remainingChatIds = localDataSource.observeThreads().value
            .map(LocalChatThread::id)
            .filterNot { it == chatId }
            .toSet()
        localDataSource.removeChatsExcept(remainingChatIds)
        chatKeyStore.clearChatState(chatId)
    }

    private suspend fun deleteStoredPrivateKeys(chatIds: Iterable<String>) {
        val privateKeyRefs = buildList {
            chatKeyStore.currentUserPrivateKeyRef()?.let(::add)
            chatKeyStore.selfChatPrivateKeyRef()?.let(::add)
            chatIds
                .distinct()
                .forEach { chatId -> chatKeyStore.chatPrivateKeyRef(chatId)?.let(::add) }
            runCatching { chatKeyStore.exportSnapshot() }
                .getOrNull()
                ?.let { snapshot ->
                    PrivateKeyRef.deserializeOrNull(snapshot.currentUserPrivateKeyRef)?.let(::add)
                    snapshot.selfChatPrivateKeyRef?.let { privateKeyRef ->
                        PrivateKeyRef.deserializeOrNull(privateKeyRef)?.let(::add)
                    }
                    snapshot.chatKeys.forEach { keyPair ->
                        PrivateKeyRef.deserializeOrNull(keyPair.privateKeyRef)?.let(::add)
                    }
                }
        }
        privateKeyRefs
            .distinct()
            .forEach { privateKeyRef -> deletePrivateKeyRef(privateKeyRef) }
    }

    private suspend fun deletePrivateKeyRef(privateKeyRef: PrivateKeyRef?) {
        if (privateKeyRef == null) return
        try {
            encryptionService.deletePrivateKey(privateKeyRef)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // Local state cleanup should continue even if the OS key was already removed.
        }
    }

    private fun PrivateKeyRef.Companion.deserializeOrNull(value: String): PrivateKeyRef? {
        return runCatching { deserialize(value) }.getOrNull()
    }

    private suspend fun pollNewMessages(waitSeconds: Int? = null): ChatSyncOutcome.Success {
        val completedBefore = completedMessagePolls.value
        return messagePollMutex.withLock {
            if (completedMessagePolls.value != completedBefore) return@withLock emptyPoll
            if (waitSeconds == WORKER_POLL_SECONDS && syncLoopJob.value?.isActive == true) return@withLock emptyPoll

            val result = remoteDataSource.pollMessages(
                lastPollTimestamp ?: MIN_POLL_TIMESTAMP,
                activePresenceId.value.takeIf { waitSeconds == null },
                waitSeconds,
            )
            val outcome = if (result.messages.isEmpty()) emptyPoll else applyPolledMessages(result)
            profileExchange?.flush()
            completedMessagePolls.value = completedBefore + 1
            syncRetrying.value = false
            outcome
        }
    }

    private suspend fun applyPolledMessages(result: RemotePolledMessages): ChatSyncOutcome.Success {
        val previous = localDataSource.observeThreads().value.associateBy(LocalChatThread::id)
        val messages = result.messages.distinctBy(RemoteMessage::id)
        val byChat = messages.groupBy(RemoteMessage::chatId)
        val incoming = mutableListOf<ChatNotificationMessage>()
        val refresh = mutableSetOf<String>()
        val currentUserId = requireCurrentUserId()
        val outcome: ChatSyncOutcome.Success
        try {
            val inaccessible = syncUnknownChats(byChat.keys - previous.keys, byChat)
            val threads = localDataSource.observeThreads().value.associateBy(LocalChatThread::id)
            for ((chatId, batch) in byChat) {
                val thread = threads[chatId] ?: continue
                val ordered = normalizeMessagesOldestFirst(batch)
                if (hasMissingKeysForUsers(chatId, batch.map(RemoteMessage::fromUserId).filter { it != currentUserId }.toSet())) {
                    refresh += chatId
                }
                val nextPosition = localDataSource.nextMessagePosition(chatId)
                val local = ordered.mapIndexed { index, message -> message.toLocal(currentUserId, nextPosition + index) }
                val reading = if (alerts != null) alerts.visibleChat else chatPreferencesDataSource.currentOpenedChatId()
                withContext(NonCancellable) {
                    val unread = localDataSource.storePolled(chatId, local, reading == chatId)
                    if (unread.isNotEmpty() && alerts?.visibleChat == chatId) {
                        markRead(chatId)
                    } else {
                        unread.mapTo(incoming) { ChatNotificationMessage(chatId, it, thread.title) }
                    }
                }
            }

            handleServiceMessages(messages.filter { it.chatId in threads })
            refreshParticipantsSafely(refresh)
            if (byChat.keys.all { it in threads || it in inaccessible }) {
                updateLastPollTimestamp(messages.map(RemoteMessage::createdAt))
            }
        } finally {
            outcome = ChatSyncOutcome.Success(incoming, newInvitations(previous))
            withContext(NonCancellable) { alerts?.incoming(outcome) }
        }
        return outcome
    }

    private fun newInvitations(previous: Map<String, LocalChatThread>): List<ChatInvitationNotification> =
        localDataSource.observeThreads().value.mapNotNull { thread ->
            if (thread.invitationStatus == INVITATION_STATUS_PENDING &&
                previous[thread.id]?.invitationStatus != INVITATION_STATUS_PENDING
            ) ChatInvitationNotification(thread.id, thread.title) else null
        }

    private suspend fun handleServiceMessages(messages: List<RemoteMessage>) {
        val serviceMessages = messages.filter { message ->
            message.isServiceMessage()
        }
        for (message in serviceMessages) {
            try {
                when (message.chunks.firstOrNull()?.trim().orEmpty()) {
                    SERVICE_EVENT_USER_ADDED -> syncChat(message.chatId)
                    SERVICE_EVENT_PUBLIC_KEY_PROVIDED -> handlePublicKeyProvided(
                        chatId = message.chatId,
                        userId = decodeServiceMessageData(message)?.userID,
                    )
                    SERVICE_EVENT_ACCOUNT_KEY_SYNC -> handleAccountKeySync(message)
                    SERVICE_EVENT_ACCOUNT_KEY_SYNC_REQUEST -> handleAccountKeySyncRequest(message)
                }
            } catch (error: ChatHttpFailure) {
                if (error.code != 403 && error.code != 404) throw error
            }
        }
        val opaque = serviceMessages.filter { it.chunks.firstOrNull() == "opaque_v1" }
        if (opaque.isNotEmpty()) profileExchange?.enqueue(opaque)
    }

    private suspend fun publishChatKeySyncSafely(chatId: String) {
        try {
            publishChatKeySync(chatId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // The next chat list sync or explicit request can retry key synchronization.
        }
    }

    private suspend fun publishChatKeySync(chatId: String) {
        val thread = localDataSource.observeThreads().value.firstOrNull { it.id == chatId }
        if (thread?.typeRaw?.toChatType() == ChatType.Self) return

        val publicKey = chatKeyStore.chatPublicKey(chatId)?.takeIf(String::isNotBlank) ?: return
        val privateKeyRef = chatKeyStore.chatPrivateKeyRef(chatId) ?: return
        val exportedPrivateKeyRef = encryptionService.exportPrivateKey(privateKeyRef).serialize()
        val data = AccountKeySyncServiceData(
            eventId = newServiceEventId(),
            originDeviceId = requireDeviceId(),
            chatId = chatId,
            chatType = thread?.typeRaw.orEmpty(),
            publicKey = publicKey,
            privateKeyRef = exportedPrivateKeyRef,
            createdAtEpochMillis = Clock.System.now().toEpochMilliseconds(),
        )
        sendAccountServiceMessage(SERVICE_EVENT_ACCOUNT_KEY_SYNC, json.encodeToString(data))
    }

    private suspend fun requestChatKeySyncSafely(chatId: String) {
        try {
            requestChatKeySync(chatId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            // A later sync pass can request the key again.
        }
    }

    private suspend fun requestChatKeySync(chatId: String) {
        val thread = localDataSource.observeThreads().value.firstOrNull { it.id == chatId }
        if (thread?.typeRaw?.toChatType() == ChatType.Self) return
        val data = AccountKeySyncRequestServiceData(
            eventId = newServiceEventId(),
            originDeviceId = requireDeviceId(),
            chatId = chatId,
            createdAtEpochMillis = Clock.System.now().toEpochMilliseconds(),
        )
        sendAccountServiceMessage(SERVICE_EVENT_ACCOUNT_KEY_SYNC_REQUEST, json.encodeToString(data))
    }

    private suspend fun sendAccountServiceMessage(eventType: String, payloadJson: String) {
        val selfChatId = ensureSelfChatInternal()
        val currentUserId = requireCurrentUserId()
        val selfPublicKey = chatKeyStore.selfChatPublicKey()?.takeIf(String::isNotBlank)
            ?: chatKeyStore.chatPublicKey(selfChatId)?.takeIf(String::isNotBlank)
            ?: return
        val encryptedDataChunks = encryptionService.encryptToChunks(payloadJson, selfPublicKey)
        remoteDataSource.sendServiceMessage(
            chatId = selfChatId,
            payloads = listOf(
                RemoteSendPayload(
                    recipientId = currentUserId,
                    chunks = listOf(eventType) + encryptedDataChunks,
                ),
            ),
        )
    }

    private suspend fun handleAccountKeySync(message: RemoteMessage) {
        val data = decodeAccountServiceMessageData<AccountKeySyncServiceData>(message) ?: return
        if (data.originDeviceId == requireDeviceId()) return
        if (data.chatId.isBlank() || data.publicKey.isBlank() || data.privateKeyRef.isBlank()) return
        if (chatKeyStore.chatPrivateKeyRef(data.chatId) != null) return

        val exportedPrivateKeyRef = runCatching { PrivateKeyRef.deserialize(data.privateKeyRef) }
            .getOrNull() as? PrivateKeyRef.Exported ?: return
        if (!isValidKeyPair(data.publicKey, exportedPrivateKeyRef)) return

        val currentUserId = requireCurrentUserId()
        val chatInfo = runCatching { remoteDataSource.getChatInfo(data.chatId) }.getOrNull() ?: return
        val serverPublicKey = chatInfo.users
            .firstOrNull { user -> user.userId == currentUserId }
            ?.publicKey
            ?.takeIf(String::isNotBlank)
            ?: return
        if (serverPublicKey != data.publicKey) return

        val importedPrivateKeyRef = encryptionService.importPrivateKey(
            publicKey = data.publicKey,
            privateKey = exportedPrivateKeyRef,
        )
        try {
            chatKeyStore.saveChatKeyPair(data.chatId, data.publicKey, importedPrivateKeyRef)
            syncChat(data.chatId, skipKeyRegistration = true)
            localDataSource.updateInvitationStatus(data.chatId, INVITATION_STATUS_ACCEPTED)
        } catch (error: Throwable) {
            runCatching { encryptionService.deletePrivateKey(importedPrivateKeyRef) }
            throw error
        }
    }

    private suspend fun handleAccountKeySyncRequest(message: RemoteMessage) {
        val data = decodeAccountServiceMessageData<AccountKeySyncRequestServiceData>(message) ?: return
        if (data.originDeviceId == requireDeviceId()) return
        if (data.chatId.isBlank()) return
        if (chatKeyStore.chatPrivateKeyRef(data.chatId) == null) return
        publishChatKeySyncSafely(data.chatId)
    }

    private suspend inline fun <reified T> decodeAccountServiceMessageData(message: RemoteMessage): T? {
        if (!isSelfChatMessage(message.chatId)) return null
        val payloadChunks = message.chunks.drop(1)
        if (payloadChunks.isEmpty()) return null
        val decryptedPayload = chatMessageCipher.decryptIncomingBody(
            chatId = message.chatId,
            chunks = payloadChunks,
            isEncrypted = true,
        ) ?: return null
        if (decryptedPayload.isBlank()) return null
        return runCatching { json.decodeFromString<T>(decryptedPayload) }.getOrNull()
    }

    private suspend fun isSelfChatMessage(chatId: String): Boolean {
        if (chatId == chatKeyStore.selfChatId()) return true
        val thread = localDataSource.observeThreads().value.firstOrNull { localThread -> localThread.id == chatId }
        if (thread?.typeRaw?.toChatType() != ChatType.Self) return false

        rememberSelfChat(chatId)
        return true
    }

    private suspend fun isValidKeyPair(publicKey: String, privateKeyRef: PrivateKeyRef): Boolean {
        val challenge = "mayday-key-check-${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
        return runCatching {
            encryptionService.decrypt(encryptionService.encrypt(challenge, publicKey), privateKeyRef) == challenge
        }.getOrDefault(false)
    }

    private suspend fun requireDeviceId(): String {
        chatKeyStore.deviceId()?.takeIf(String::isNotBlank)?.let { return it }
        val deviceId = "device-${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
        chatKeyStore.saveDeviceId(deviceId)
        return deviceId
    }

    private fun newServiceEventId(): String {
        return "event-${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
    }

    private fun newLocalEchoMessageId(): String {
        return "local-${Clock.System.now().toEpochMilliseconds()}-${Random.nextLong()}"
    }

    private suspend fun decodeServiceMessageData(message: RemoteMessage): ServiceMessageData? {
        val payloadChunks = message.chunks.drop(1)
        if (payloadChunks.isEmpty()) return null

        val decryptedPayload = chatMessageCipher.decryptIncomingBody(
            chatId = message.chatId,
            chunks = payloadChunks,
            isEncrypted = true,
        ) ?: return null
        if (decryptedPayload.isBlank()) return null

        return runCatching {
            json.decodeFromString<ServiceMessageData>(decryptedPayload)
        }.getOrNull()
    }

    private fun initializePaginationFromLoadedMessages(chatId: String) {
        val initialOffset = loadedMessageCount(chatId)
        updatePaginationState(chatId) { state ->
            state.copy(
                nextOffset = maxOf(state.nextOffset, initialOffset),
                hasMore = true,
                isLoading = false,
            )
        }
    }

    private suspend fun hasMissingKeysForUsers(chatId: String, userIds: Set<String>): Boolean {
        if (userIds.isEmpty()) return false

        val participantsById = chatKeyStore.participantsFor(chatId).associateBy(ChatParticipantKey::userId)
        return userIds.any { userId ->
            participantsById[userId]?.publicKey.isNullOrBlank()
        }
    }

    private suspend fun refreshParticipantsSafely(chatIds: Set<String>) {
        for (chatId in chatIds) {
            try {
                syncChatParticipants(chatId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // Keep processing messages even when participant refresh fails.
            }
        }
    }

    private suspend fun handlePublicKeyProvided(chatId: String, userId: String?) {
        syncChatParticipants(chatId)
        profileExchange?.memberKeysUpdated(chatId, userId)
    }

    private fun loadedMessageCount(chatId: String): Int {
        return localDataSource.observeThreads().value
            .firstOrNull { thread -> thread.id == chatId }
            ?.messages
            ?.size
            ?: 0
    }

    private fun normalizeMessagesOldestFirst(messages: List<RemoteMessage>): List<RemoteMessage> {
        if (messages.size < 2) return messages

        return messages.withIndex()
            .sortedWith { left, right ->
                val chronology = compareMessageChronology(left.value, right.value)
                if (chronology != 0) chronology else left.index.compareTo(right.index)
            }
            .map(IndexedValue<RemoteMessage>::value)
    }

    private suspend fun requireCurrentUserId(): String {
        return checkNotNull(chatKeyStore.currentUserId()) {
            chatLocalized(
                en = "Current user id is not initialized.",
                ru = "ID текущего пользователя не инициализирован.",
            )
        }
    }

    private suspend fun requireTransportPublicKey(): String {
        return checkNotNull(chatKeyStore.currentUserPublicKey()) {
            chatLocalized(
                en = "Current user public key is not initialized.",
                ru = "Публичный ключ текущего пользователя не инициализирован.",
            )
        }
    }

    private suspend fun requireTransportPrivateKeyRef() = checkNotNull(chatKeyStore.currentUserPrivateKeyRef()) {
        chatLocalized(
            en = "Current user private key is not initialized.",
            ru = "Приватный ключ текущего пользователя не инициализирован.",
        )
    }

    private fun buildMessagePayload(
        plainText: String,
        attachments: List<PreparedChatAttachment>,
    ): String {
        return json.encodeToString(
            OutgoingMessagePayload(
                messageText = plainText,
                attachments = attachments.map { prepared ->
                    OutgoingAttachmentPayload(
                        id = prepared.encryption.uuid,
                        type = prepared.attachment.kind.toMessagePayloadType(),
                        key = prepared.encryption.key,
                        name = prepared.attachment.name,
                        mimeType = prepared.attachment.mimeType,
                        sizeBytes = prepared.attachment.sizeBytes,
                        chunkSizeBytes = prepared.encryption.chunkSizeBytes,
                        partIds = prepared.encryption.parts.map(ChatAttachmentPart::id),
                        parts = prepared.encryption.parts.map { part ->
                            AttachmentPartPayload(
                                id = part.id,
                                index = part.index,
                                sizeBytes = part.sizeBytes,
                                key = part.key,
                            )
                        },
                    )
                },
            ),
        )
    }

    private suspend fun restoreLastPollTimestamp() {
        if (lastPollTimestamp == null) {
            lastPollTimestamp = chatPreferencesDataSource.getLastPollTimestamp()
        }
    }

    private suspend fun updateLastPollTimestamp(candidates: Iterable<String>) {
        val latest = latestTimestamp(listOfNotNull(lastPollTimestamp) + candidates)
        if (latest != null && latest != lastPollTimestamp) {
            chatPreferencesDataSource.saveLastPollTimestamp(latest)
            lastPollTimestamp = latest
        }
    }

    private fun isSameOrNewerTimestamp(candidate: String, boundary: String): Boolean {
        if (candidate.isBlank()) return false
        return candidate == boundary || latestTimestamp(listOf(candidate, boundary)) == candidate
    }

    private suspend fun generateChatKeyPair(): GeneratedKeyPair {
        return encryptionService.generateKeyPair()
    }

    private fun updatePaginationState(chatId: String, update: (MessagePaginationState) -> MessagePaginationState) {
        paginationStates.value = paginationStates.value.toMutableMap().apply {
            this[chatId] = update(this[chatId] ?: MessagePaginationState())
        }
    }

    private suspend fun throttleSuccessfulPollIteration(startedAt: TimeMark) {
        val elapsed = startedAt.elapsedNow()
        val remainingDelay = MIN_SUCCESSFUL_POLL_INTERVAL_MS.milliseconds - elapsed
        if (remainingDelay.isPositive()) {
            delay(remainingDelay)
        }
    }

    private fun String.isSelfChatType(): Boolean = toChatType() == ChatType.Self

    private companion object {
        private val emptyPoll = ChatSyncOutcome.Success(emptyList(), emptyList())
        private const val CHAT_SYNC_RETRY_DELAY_MS = 5_000L
        private const val WORKER_POLL_SECONDS = 1
        private const val BACKGROUND_POLL_SECONDS = 120
        private const val MIN_SUCCESSFUL_POLL_INTERVAL_MS = 750L
        private const val DEFAULT_MESSAGES_PAGE_SIZE = 20
        private const val MIN_POLL_TIMESTAMP = "1970-01-01T00:00:00Z"
        private const val SERVICE_EVENT_USER_ADDED = "user_added"
        private const val SERVICE_EVENT_PUBLIC_KEY_PROVIDED = "public_key_provided"
        private const val SERVICE_EVENT_ACCOUNT_KEY_SYNC = "account_key_sync_v1"
        private const val SERVICE_EVENT_ACCOUNT_KEY_SYNC_REQUEST = "account_key_sync_request_v1"
        private const val INVITATION_STATUS_NONE = "none"
        private const val INVITATION_STATUS_PENDING = "pending"
        private const val INVITATION_STATUS_ACCEPTED = "accepted"
        private const val ATTACHMENT_UPLOAD_CHUNK_BYTES = 16 * 1024 * 1024
        private const val SELF_CHAT_TITLE = "Saved Messages"
    }
}
