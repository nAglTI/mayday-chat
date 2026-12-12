package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import org.debs.kalog.feature.chat.data.media.VoiceRoom
import org.debs.kalog.feature.chat.localization.chatLocalized

internal actual suspend fun PointerInputScope.detectParticipantMenuGesture(onOpen: (Offset) -> Unit) =
    detectMobileParticipantMenu(onOpen)

@Composable
internal actual fun PlatformMediaSession(chatId: String, room: VoiceRoom, onLeave: () -> Unit,
    onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit, reconnect: (Boolean) -> Unit) {
    VoiceRoomContent { compact ->
        if (!compact) TextButton(onClick = onLeave) {
            Text(chatLocalized("Voice rooms require the desktop or Android client · Close",
                "Для голосовой связи нужен desktop- или Android-клиент · Закрыть"))
        }
    }
}

