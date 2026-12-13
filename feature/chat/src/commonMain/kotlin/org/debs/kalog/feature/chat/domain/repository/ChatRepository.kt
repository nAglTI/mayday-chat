package org.debs.kalog.feature.chat.domain.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.debs.kalog.feature.chat.domain.model.ChatAttachment
import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome
import org.debs.kalog.feature.chat.domain.model.ChatParticipant
import org.debs.kalog.feature.chat.domain.model.ChatThread
import org.debs.kalog.feature.chat.domain.model.PreparedChatAttachment

internal class ChatInvitationKeyPending : IllegalStateException()

internal class ChatRecipientKeysPending : IllegalStateException()

interface ChatRepository {
    suspend fun startSession()

    suspend fun runSyncLoop()

    suspend fun runBackgroundSyncLoop() = runSyncLoop()

    suspend fun markRead(chatId: String) = Unit

    fun observeSyncRetrying(): Flow<Boolean> = flowOf(false)

    suspend fun syncOnceForNotifications(): ChatSyncOutcome = ChatSyncOutcome.Failed()

    suspend fun getCurrentUserId(): String?

    suspend fun clearAllData()

    suspend fun clearCachedAttachments(): Int

    suspend fun clearCachedAttachmentsOlderThan(ageMillis: Long): Int

    fun observeChats(): Flow<List<ChatThread>>

    fun observeChat(chatId: String): Flow<ChatThread?>

    suspend fun closeChat()

    suspend fun openChat(chatId: String)

    suspend fun refreshChatMessages(chatId: String): Boolean = false

    suspend fun loadMoreMessages(chatId: String): Boolean

    suspend fun sendMessage(
        chatId: String,
        plainText: String,
        attachments: List<PreparedChatAttachment> = emptyList(),
    )

    suspend fun prepareAttachment(
        chatId: String,
        attachment: ChatAttachment,
        onUploadProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): PreparedChatAttachment

    suspend fun requestAttachmentDownload(chatId: String, attachmentId: String)

    suspend fun createDirectChat(targetUserId: String): String

    suspend fun createGroupChat(publicKey: String? = null): String

    suspend fun ensureSelfChat(): String = error("Self chat is not implemented.")

    suspend fun inviteUserToChat(chatId: String, userId: String)

    suspend fun leaveGroupChat(chatId: String)

    suspend fun setGroupChatPublicKey(chatId: String, publicKey: String)

    suspend fun renameChatLocally(chatId: String, newTitle: String)

    suspend fun getChatParticipants(chatId: String): List<ChatParticipant>

    suspend fun findDirectChatWith(userId: String): String?

    suspend fun acceptChatInvitation(chatId: String)

    suspend fun declineChatInvitation(chatId: String)

    suspend fun broadcastNicknameToAllChats()
}
