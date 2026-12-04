package org.debs.kalog.feature.chat.domain.model

sealed interface ChatSyncOutcome {
    data class Success(
        val newMessages: List<ChatNotificationMessage>,
        val invitations: List<ChatInvitationNotification>,
    ) : ChatSyncOutcome

    data object Offline : ChatSyncOutcome

    data object SecureStorageLocked : ChatSyncOutcome

    data class Failed(val reason: String? = null) : ChatSyncOutcome
}

data class ChatNotificationMessage(
    val chatId: String,
    val messageId: String,
    val chatTitle: String,
)

data class ChatInvitationNotification(
    val chatId: String,
    val chatTitle: String,
)
