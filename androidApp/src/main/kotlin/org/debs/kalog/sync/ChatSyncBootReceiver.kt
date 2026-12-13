package org.debs.kalog.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.koin.core.context.GlobalContext

class ChatSyncBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        ChatSyncScheduler.schedule(app)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val koin = GlobalContext.get()
                val alerts = koin.get<ChatAlerts>()
                if (koin.get<ChatPreferencesDataSource>().isAccountOnboardingCompleted() && alerts.load().background == true) {
                    ChatDeliveryService.start(app, alerts)
                }
            } catch (_: Exception) {
                return@launch
            } finally {
                pending.finish()
            }
        }
    }
}
