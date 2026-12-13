package org.debs.kalog.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.debs.kalog.feature.chat.domain.usecase.RunChatSyncLoopUseCase
import org.koin.core.context.GlobalContext

class ChatDeliveryService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (started) return START_STICKY
        val koin = GlobalContext.get()
        val alerts = koin.get<ChatAlerts>()
        try {
            startForeground(DELIVERY_ID, ChatNotificationPresenter(this).deliveryStatus())
            started = true
            alerts.backgroundUnavailable.value = false
        } catch (_: RuntimeException) {
            alerts.backgroundUnavailable.value = true
            stopSelf()
            return START_NOT_STICKY
        }
        scope.launch {
            try {
                if (!koin.get<ChatPreferencesDataSource>().isAccountOnboardingCompleted()) {
                    stopSelf()
                    return@launch
                }
                alerts.load()
                alerts.options.map { it?.background == true }.distinctUntilChanged().collectLatest { enabled ->
                    if (enabled) koin.get<RunChatSyncLoopUseCase>().invoke(background = true)
                    else stopSelf()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                alerts.backgroundUnavailable.value = true
                stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val DELIVERY_ID = 1004

        fun start(context: Context, alerts: ChatAlerts) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, ChatDeliveryService::class.java))
            } catch (_: RuntimeException) {
                alerts.backgroundUnavailable.value = true
            }
        }
    }
}
