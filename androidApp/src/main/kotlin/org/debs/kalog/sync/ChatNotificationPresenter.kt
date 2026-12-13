package org.debs.kalog.sync

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.debs.kalog.MainActivity
import org.debs.kalog.R
import org.debs.kalog.feature.chat.data.notifications.ChatAlert
import org.debs.kalog.feature.chat.data.notifications.ChatCue

class ChatNotificationPresenter(
    private val context: Context,
) {
    private val chimes = RoomChimes(context)

    @SuppressLint("MissingPermission")
    fun show(alert: ChatAlert) {
        val message = alert.text
        if (message == null) {
            if (alert.sound) chimes.play(alert.cue)
            return
        }
        if (!canPostNotifications()) return
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val screen = alert.cue == ChatCue.ScreenOn
        val channel = if (screen) ChatNotificationChannels.SCREEN else ChatNotificationChannels.CHAT_MESSAGES
        val id = when (alert.cue) {
            ChatCue.Invitation -> CHAT_INVITATION_NOTIFICATION_ID
            ChatCue.ScreenOn -> SCREEN_NOTIFICATION_ID
            else -> NEW_MESSAGE_NOTIFICATION_ID
        }
        val builder = notification(channel, message).setAutoCancel(true)
        if (screen || !alert.sound) builder.setSilent(true)
        else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) builder.setDefaults(NotificationCompat.DEFAULT_SOUND)
        if (screen) builder.setTimeoutAfter(12_000)
        manager.notify(id, builder.build())
        if (screen && alert.sound && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                manager.getNotificationChannel(channel)?.importance != android.app.NotificationManager.IMPORTANCE_NONE)) {
            chimes.play(alert.cue)
        }
    }

    fun deliveryStatus() = notification(ChatNotificationChannels.DELIVERY, context.getString(R.string.notification_delivery))
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setOngoing(true)
        .setSilent(true)
        .setShowWhen(false)
        .build()

    private fun notification(channel: String, message: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification_chat)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setContentIntent(openAppIntent())
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            OPEN_APP_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private companion object {
        private const val NEW_MESSAGE_NOTIFICATION_ID = 1001
        private const val CHAT_INVITATION_NOTIFICATION_ID = 1002
        private const val SCREEN_NOTIFICATION_ID = 1003
        private const val OPEN_APP_REQUEST_CODE = 2001
    }
}
