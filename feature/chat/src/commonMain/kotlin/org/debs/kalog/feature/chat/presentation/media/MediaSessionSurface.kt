package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.debs.kalog.feature.chat.data.media.VoiceRoom

@Composable
internal fun MediaSessionSurface(chatId: String, room: VoiceRoom, onLeave: () -> Unit, onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit) {
    var attempt by remember(chatId,room.id) { mutableIntStateOf(0) }
    var automaticRetries by remember(chatId,room.id) { mutableIntStateOf(0) }
    val call = LocalJoinedVoiceRoom.current
    var releasing by remember(call) { mutableStateOf(call.previous) }
    val previous = releasing
    if (previous != null && !previous.isCompleted) {
        LaunchedEffect(previous) { previous.await(); releasing = null }
        VoiceRoomContent { compact ->
            if (!compact) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(chatLocalized("Switching voice connection…", "Переключаем голосовую связь…"))
            }
        }
        return
    }
    val current = attempt
    key(chatId,room.id,current) {
        PlatformMediaSession(chatId,room,onLeave,onRoster,onExpand) { automatic ->
            if (current == attempt && (!automatic || automaticRetries < 3)) {
                automaticRetries = if (automatic) automaticRetries + 1 else 0
                releasing = call.disconnect()
                attempt++
            }
        }
    }
}

@Composable
internal expect fun PlatformMediaSession(chatId: String, room: VoiceRoom, onLeave: () -> Unit,
    onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit, reconnect: (Boolean) -> Unit)

