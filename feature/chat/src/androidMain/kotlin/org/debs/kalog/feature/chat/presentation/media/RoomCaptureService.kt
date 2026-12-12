package org.debs.kalog.feature.chat.presentation.media

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal class RoomCaptureOwner(private val context: Context) {
    val id = UUID.randomUUID().toString()
    private var mask = 0
    private var pending: CompletableDeferred<Unit>? = null
    init { current.set(this) }

    suspend fun enable(slot: Int) {
        val done = CompletableDeferred<Unit>()
        synchronized(this) {
            check(current.get() === this)
            mask = mask or (1 shl slot)
            pending = done
            ContextCompat.startForegroundService(context,intent())
        }
        try { withTimeout(8_000) { done.await() } } finally { synchronized(this) { if (pending === done) pending = null } }
    }
    private fun intent() = Intent(context,RoomCaptureService::class.java).putExtra("owner",id).putExtra("capture",mask)
    @Synchronized fun started(value: Int, failure: Exception?) {
        if (value != mask) return
        if (failure == null) pending?.complete(Unit) else pending?.completeExceptionally(failure)
    }
    @Synchronized fun disable(slot: Int) {
        if (current.get() !== this || mask and (1 shl slot) == 0) return
        mask = mask and (1 shl slot).inv()
        if (mask == 0) context.stopService(intent()) else context.startService(intent())
    }
    @Synchronized fun close() {
        pending?.cancel()
        if (current.compareAndSet(this,null)) context.stopService(intent())
    }
    companion object { val current = AtomicReference<RoomCaptureOwner?>(null) }
}

class RoomCaptureService : Service() {
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val owner = RoomCaptureOwner.current.get()
        if (owner == null || intent == null || intent.getStringExtra("owner") != owner.id) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val mask = intent.getIntExtra("capture",0)
        try {
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                val manager = checkNotNull(getSystemService(NotificationManager::class.java))
                manager.createNotificationChannel(NotificationChannel("mayday-room","Голосовая связь",NotificationManager.IMPORTANCE_LOW))
                Notification.Builder(this,"mayday-room")
            } else @Suppress("DEPRECATION") Notification.Builder(this)
            val note = builder.setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("Голосовая комната")
                .setContentText(if (mask and 4 != 0) "Идёт демонстрация экрана" else "Идёт медиасвязь")
                .setVisibility(Notification.VISIBILITY_SECRET).setOngoing(true).build()
            var types = if (mask and 4 != 0) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            if (Build.VERSION.SDK_INT >= 30 && mask and 1 != 0) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (Build.VERSION.SDK_INT >= 30 && mask and 2 != 0) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (Build.VERSION.SDK_INT >= 29) startForeground(7153,note,types) else startForeground(7153,note)
            owner.started(mask,null)
        } catch (e: Exception) { owner.started(mask,e); stopSelf(startId) }
        return START_NOT_STICKY
    }
}
