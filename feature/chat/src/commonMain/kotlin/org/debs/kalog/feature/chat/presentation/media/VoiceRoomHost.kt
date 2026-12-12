package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Deferred
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.koin.compose.koinInject
import org.debs.kalog.feature.chat.data.media.VoiceRoom
import org.debs.kalog.feature.chat.localization.chatLocalized

internal class JoinedVoiceRoom(val chat: String, val title: String, val room: VoiceRoom, val previous: Deferred<Unit>?) {
    var expanded by mutableStateOf(true)
    var attendees by mutableStateOf(emptyList<VoiceAttendee>())
    var panel by mutableStateOf<(@Composable (Boolean) -> Unit)?>(null)
    var stop: (() -> Deferred<Unit>)? = null
    private var release = previous

    fun disconnect(): Deferred<Unit>? {
        stop?.let { release = it() }
        return release
    }
}

internal class VoiceNavigation(val volumes: ParticipantVolumes) {
    var joined by mutableStateOf<JoinedVoiceRoom?>(null)
        private set
    var workspace by mutableStateOf<String?>(null)
    private var releasing: Deferred<Unit>? = null

    fun join(chat: String, title: String, room: VoiceRoom) {
        val current = joined
        if (current != null && current.chat == chat && current.room.id == room.id) {
            current.expanded = true
            return
        }
        releasing = current?.disconnect() ?: releasing
        joined = JoinedVoiceRoom(chat, title, room, releasing?.takeUnless { it.isCompleted })
    }

    fun leave(call: JoinedVoiceRoom) {
        if (joined !== call) return
        releasing = call.disconnect() ?: releasing
        joined = null
    }
}

internal data class ChatProfile(val id: String = "", val nickname: String = "") {
    val name get() = nickname.ifBlank { id.take(8).ifBlank { "…" } }
}

internal val LocalChatProfile = compositionLocalOf { ChatProfile() }
internal val LocalVoiceNavigation = staticCompositionLocalOf<VoiceNavigation> { error("Voice room host missing") }
internal val LocalJoinedVoiceRoom = staticCompositionLocalOf<JoinedVoiceRoom> { error("Active voice room missing") }

@Composable
internal fun VoiceRoomContent(content: @Composable (compact: Boolean) -> Unit) {
    val call = LocalJoinedVoiceRoom.current
    val current by rememberUpdatedState(content)
    val panel: @Composable (Boolean) -> Unit = remember(call) { { compact -> current(compact) } }
    DisposableEffect(call) {
        call.panel = panel
        onDispose { if (call.panel === panel) call.panel = null }
    }
}

@Composable
fun VoiceRoomHost(accountInstance: Int, onOpenChat: (String) -> Unit, content: @Composable () -> Unit) {
    val preferences = koinInject<ChatPreferencesDataSource>()
    val keys = koinInject<ChatKeyStore>()
    val vault = koinInject<SecureKeyValueStorage>()
    val scope = rememberCoroutineScope()
    val navigation = remember(accountInstance, vault, keys) { VoiceNavigation(ParticipantVolumes(keys, vault, scope)) }
    val nickname by remember(accountInstance, preferences) { preferences.observeNickname() }.collectAsState("")
    val userId by produceState("", accountInstance, keys) {
        keys.observeKeyRevision().collect { value = keys.currentUserId().orEmpty() }
    }
    val call = navigation.joined
    CompositionLocalProvider(LocalVoiceNavigation provides navigation, LocalChatProfile provides ChatProfile(userId, nickname)) {
        val showBar = call != null && navigation.workspace != call.chat
        val insets = if (showBar) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)) else Modifier
        Column(Modifier.fillMaxSize().then(insets)) {
            if (call != null && showBar) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { call.expanded = true; onOpenChat(call.chat) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, chatLocalized("Return to call", "Вернуться к разговору"))
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(call.room.title ?: chatLocalized("Voice room", "Голосовая комната"), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                                if (call.title.isNotBlank()) Text(call.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        call.panel?.invoke(true)
                        IconButton({ navigation.leave(call) }) {
                            Icon(Icons.Default.CallEnd, chatLocalized("Leave room", "Выйти из комнаты"), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) { content() }
        }
        if (call != null) key(call) {
            CompositionLocalProvider(LocalJoinedVoiceRoom provides call) {
                MediaSessionSurface(call.chat, call.room, onLeave = { navigation.leave(call) },
                    onRoster = { call.attendees = it }, onExpand = { call.expanded = true; onOpenChat(call.chat) })
            }
        }
    }
}
