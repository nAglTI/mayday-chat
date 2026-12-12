package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.debs.kalog.feature.chat.data.media.VoiceRoom
import org.debs.kalog.feature.chat.localization.chatLocalized

internal actual suspend fun PointerInputScope.detectParticipantMenuGesture(onOpen: (Offset) -> Unit) =
    detectMobileParticipantMenu(onOpen)

@Composable
internal actual fun PlatformMediaSession(chatId: String, room: VoiceRoom, onLeave: () -> Unit,
    onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit, reconnect: (Boolean) -> Unit) {
    val context = LocalContext.current
    var access by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    var projection by remember { mutableStateOf<CompletableDeferred<Intent?>?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { access?.complete(it) }
    val share = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        projection?.complete(it.data.takeIf { _ -> it.resultCode == Activity.RESULT_OK })
    }
    val rtc = remember(chatId,room.id) { runCatching { AndroidRtc(context, { slot ->
        withContext(Dispatchers.Main.immediate) {
            val name = if (slot == 0) Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA
            if (ContextCompat.checkSelfPermission(context,name) != PackageManager.PERMISSION_GRANTED) {
                val result = CompletableDeferred<Boolean>()
                check(access == null)
                access = result
                try { permission.launch(name); check(result.await()) } finally { access = null }
            }
        }
    }, {
        withContext(Dispatchers.Main.immediate) {
            val result = CompletableDeferred<Intent?>()
            check(projection == null)
            projection = result
            try {
                share.launch(context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
                result.await()
            } finally { projection = null }
        }
    }) }.getOrNull() }
    if (rtc != null) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(rtc, lifecycle) {
            val observer = LifecycleEventObserver { _, _ ->
                rtc.talkInput.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            }
            lifecycle.addObserver(observer)
            rtc.talkInput.foreground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            onDispose { lifecycle.removeObserver(observer); rtc.talkInput.foreground(true) }
        }
        NativeRoomPanel(chatId,room,rtc,onLeave,onRoster,onExpand,reconnect)
    }
    else VoiceRoomContent { compact -> if (!compact) TextButton(onClick = onLeave) { Text(chatLocalized("Native media engine unavailable · Leave", "Нативная медиасвязь недоступна · Выйти")) } }
}
