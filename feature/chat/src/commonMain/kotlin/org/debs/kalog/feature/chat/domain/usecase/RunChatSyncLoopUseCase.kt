package org.debs.kalog.feature.chat.domain.usecase

import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.domain.repository.ChatRepository

class RunChatSyncLoopUseCase(
    private val repository: ChatRepository,
    private val alerts: ChatAlerts,
) {
    suspend operator fun invoke(background: Boolean = false) {
        combine(alerts.foreground, alerts.networkRevision, alerts.accountReady) { foreground, network, ready ->
            val active = if (background) !foreground else ready && (foreground || !alerts.android)
            network.takeIf { active }
        }.distinctUntilChanged().collectLatest { network ->
            if (network == null) return@collectLatest
            if (background) repository.runBackgroundSyncLoop() else repository.runSyncLoop()
        }
    }
}