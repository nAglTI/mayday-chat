package org.debs.kalog.feature.chat.domain.usecase

import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome
import org.debs.kalog.feature.chat.domain.repository.ChatRepository

class RunBackgroundChatSyncOnceUseCase(
    private val repository: ChatRepository,
) {
    suspend operator fun invoke(): ChatSyncOutcome {
        return repository.syncOnceForNotifications()
    }
}
