package org.debs.kalog.feature.chat.data.local

import kotlinx.coroutines.flow.StateFlow

internal interface ChatLocalDataSource {
    fun observeThreads(): StateFlow<List<LocalChatThread>>

    suspend fun loadPersisted() = Unit

    suspend fun upsertThreads(threads: List<LocalChatThread>)

    suspend fun removeChatsExcept(chatIds: Set<String>)

    suspend fun replaceMessages(chatId: String, messages: List<LocalChatMessage>)

    suspend fun prependMessages(chatId: String, messages: List<LocalChatMessage>)

    suspend fun appendMessages(chatId: String, messages: List<LocalChatMessage>)

    suspend fun storePolled(chatId: String, messages: List<LocalChatMessage>, reading: Boolean): List<String> {
        val existing = observeThreads().value.first { it.id == chatId }.messages.mapTo(mutableSetOf(), LocalChatMessage::id)
        val fresh = messages.filterNot { it.id in existing }
        if (fresh.isEmpty()) return emptyList()
        appendMessages(chatId, fresh)
        val unread = fresh.unreadIds(reading)
        if (unread.isNotEmpty()) incrementUnreadCount(chatId, unread.size)
        return unread
    }

    suspend fun hasMessages(chatId: String): Boolean

    suspend fun nextMessagePosition(chatId: String): Long

    suspend fun previousMessagePosition(chatId: String): Long

    suspend fun incrementUnreadCount(chatId: String, incrementBy: Int)

    suspend fun markChatOpened(chatId: String)

    suspend fun updateChatTitle(chatId: String, title: String)

    suspend fun updateInvitationStatus(chatId: String, status: String)

    suspend fun clearAll()
}

internal fun List<LocalChatMessage>.unreadIds(reading: Boolean): List<String> =
    if (reading) emptyList() else mapNotNull { if (!it.isService && it.isMine == false) it.id else null }
