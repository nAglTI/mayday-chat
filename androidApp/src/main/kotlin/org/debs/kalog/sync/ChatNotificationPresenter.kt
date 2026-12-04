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
import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome

class ChatNotificationPresenter(
    private val context: Context,
) {
    @SuppressLint("MissingPermission")
    fun show(outcome: ChatSyncOutcome.Success) {
        if (!canPostNotifications()) return

        ChatNotificationChannels.ensureCreated(context)
        val manager = NotificationManagerCompat.from(context)
        if (outcome.invitations.isNotEmpty()) {
            manager.notify(CHAT_INVITATION_NOTIFICATION_ID, notification(context.getString(R.string.notification_chat_invitation)))
        }
        if (outcome.newMessages.isNotEmpty()) {
            val message = if (outcome.newMessages.size == 1) {
                context.getString(R.string.notification_new_message)
            } else {
                context.getString(R.string.notification_new_messages)
            }
            manager.notify(NEW_MESSAGE_NOTIFICATION_ID, notification(message))
        }
    }

    private fun notification(message: String) = NotificationCompat.Builder(context, ChatNotificationChannels.CHAT_MESSAGES)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(message)
        .setStyle(NotificationCompat.BigTextStyle().bigText(message))
        .setContentIntent(openAppIntent())
        .setAutoCancel(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .build()

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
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
        private const val OPEN_APP_REQUEST_CODE = 2001
    }
}
