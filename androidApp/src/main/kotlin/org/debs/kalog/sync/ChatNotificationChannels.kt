package org.debs.kalog.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import org.debs.kalog.R

object ChatNotificationChannels {
    const val CHAT_MESSAGES = "chat_messages"
    const val DELIVERY = "chat_delivery"
    const val SCREEN = "chat_screen_sharing"

    fun ensureCreated(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHAT_MESSAGES,
            context.getString(R.string.notification_channel_chat_messages),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notification_channel_chat_messages_description)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
        for ((id, title) in listOf(
            DELIVERY to R.string.notification_channel_delivery,
            SCREEN to R.string.notification_channel_screen,
        )) {
            manager.createNotificationChannel(NotificationChannel(
                id, context.getString(title), NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            })
        }
    }
}
