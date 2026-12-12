package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.debs.kalog.feature.chat.localization.chatLocalized

@Composable
internal fun RoomQuickControls(bridge: RoomSession, ui: CallUi) {
    val mode by bridge.talk.mode.collectAsState()
    if (ui.screen) IconButton(onClick = { bridge.command("screen") }, enabled = ui.screenAllowed, modifier = Modifier.size(40.dp)) {
        Icon(Icons.AutoMirrored.Filled.StopScreenShare, chatLocalized("Stop sharing your screen", "Остановить показ экрана"),
            tint = MaterialTheme.colorScheme.primary)
    }
    if (ui.camera) IconButton(onClick = { bridge.command("camera") }, enabled = ui.cameraAllowed, modifier = Modifier.size(40.dp)) {
        Icon(Icons.Default.Videocam, chatLocalized("Turn off camera", "Выключить камеру"), tint = MaterialTheme.colorScheme.primary)
    }
    if (mode.enabled && ui.mic) HoldToTalk(bridge.talk, ui.micAllowed)
    if (ui.ended) Text(chatLocalized("Disconnected", "Связь завершена"), style = MaterialTheme.typography.labelSmall)
    else if (ui.trust != null) Text(chatLocalized("Verification needed", "Нужна сверка ключей"), style = MaterialTheme.typography.labelSmall)
    if (!ui.ended) IconButton(onClick = { bridge.command("mic") }, enabled = ui.micAllowed) {
        Icon(if (ui.mic) Icons.Default.Mic else Icons.Default.MicOff,
            if (ui.mic) chatLocalized("Mute microphone", "Выключить микрофон") else chatLocalized("Enable microphone", "Включить микрофон"))
    }
}

@Composable
internal fun HoldToTalk(talk: PushToTalk, enabled: Boolean) {
    val owner = remember(talk) { Any() }
    val held by talk.held.collectAsState()
    val label = chatLocalized("Hold to talk", "Держите, чтобы говорить")
    val text = if (held) chatLocalized("Talking", "В эфире") else chatLocalized("Talk", "Говорить")
    val interactive = enabled && LocalWindowInfo.current.isWindowFocused
    DisposableEffect(talk, owner, interactive) { onDispose { talk.touch(owner, false) } }
    Surface(shape = MaterialTheme.shapes.small,
        color = if (held) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.heightIn(min = 40.dp).semantics {
            role = Role.Button
            contentDescription = label
            stateDescription = text
            if (!interactive) disabled()
        }.onFocusChanged { if (!it.hasFocus) talk.touch(owner, false) }.onPreviewKeyEvent {
            if (!interactive || it.key !in listOf(Key.Spacebar, Key.Enter, Key.NumPadEnter)) false
            else { talk.touch(owner, it.type == KeyEventType.KeyDown); true }
        }.focusable(interactive).pointerInput(talk, interactive) {
            if (interactive) detectTapGestures(onPress = {
                talk.touch(owner, true)
                try { tryAwaitRelease() } finally { talk.touch(owner, false) }
            })
        }) {
        Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

@Composable
internal fun TalkSettings(bridge: RoomSession) {
    val talk = bridge.talk
    val mode by talk.mode.collectAsState()
    val ui by bridge.ui.collectAsState()
    var picking by remember(bridge) { mutableStateOf(false) }
    val overlayPermission = talk.input.overlayPermission
    Text(chatLocalized("Microphone mode", "Режим микрофона"), style = MaterialTheme.typography.titleMedium)
    CallSwitch(chatLocalized("Push to talk", "Режим рации"), mode.enabled.takeIf { ui.ready }) {
        bridge.setTalkMode(mode.copy(enabled = it))
    }
    if (!mode.enabled) return
    Text(chatLocalized("Enable the microphone, then hold the button to speak.", "Включите микрофон и удерживайте кнопку, пока говорите."),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (talk.input.keys.isNotEmpty()) {
        val key = talk.input.keys.firstOrNull { it.code == mode.key }
        OutlinedButton(onClick = { talk.editingKey(true); picking = true }) {
            Text(chatLocalized("Talk button", "Кнопка рации") + " · " +
                (key?.let { chatLocalized(it.name, it.russian) } ?: chatLocalized("On screen", "На экране")))
        }
    }
    if (overlayPermission != null) {
        val granted by overlayPermission.collectAsState()
        CallSwitch(chatLocalized("Floating button over other apps", "Плавающая кнопка поверх приложений"), mode.overlay) {
            bridge.setTalkMode(mode.copy(overlay = it))
            if (it && !granted) talk.input.requestOverlayPermission()
        }
        if (mode.overlay && !granted) TextButton(onClick = talk.input::requestOverlayPermission) {
            Text(chatLocalized("Allow display over other apps", "Разрешить показ поверх окон"))
        }
    }
    if (picking) {
        DisposableEffect(talk) { onDispose { talk.editingKey(false) } }
        var filter by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { picking = false }, title = { Text(chatLocalized("Talk button", "Кнопка рации")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedTextField(filter, { filter = it }, singleLine = true, label = { Text(chatLocalized("Find a button", "Найти кнопку")) })
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(talk.input.keys.filter { it.name.contains(filter, true) || it.russian.contains(filter, true) }, key = { it.code }) { item ->
                            DropdownMenuItem(text = { Text(chatLocalized(item.name, item.russian), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                onClick = { bridge.setTalkMode(mode.copy(key = item.code)); picking = false },
                                trailingIcon = { if (item.code == mode.key) Icon(Icons.Default.Check, null) })
                        }
                    }
                }
            }, confirmButton = { TextButton({ picking = false }) { Text(chatLocalized("Close", "Закрыть")) } })
    }
}
