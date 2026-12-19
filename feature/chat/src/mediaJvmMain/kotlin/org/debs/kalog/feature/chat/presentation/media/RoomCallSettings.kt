package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import org.debs.kalog.feature.chat.localization.chatLocalized

@Composable
internal fun RoomCallSettings(
    ui: CallUi, bridge: RoomSession, camera: Boolean?, screen: Boolean?,
    showCaptureControls: Boolean, setCamera: (Boolean) -> Unit, setScreen: (Boolean) -> Unit, dismiss: () -> Unit,
) {
    var connection by remember(bridge) { mutableStateOf(false) }
    var checking by remember(bridge) { mutableStateOf(false) }
    if (checking && !connection) LaunchedEffect(bridge) {
        try { bridge.checkMicrophone() } finally { checking = false }
    }
    val connectionLabel = chatLocalized("Connection & security", "Связь и защита")
    LaunchedEffect(bridge) { bridge.command("devices") }
    AlertDialog(
        onDismissRequest = { if (connection) connection = false else dismiss() },
        title = { Text(if (connection) connectionLabel else chatLocalized("Call settings", "Настройки звонка")) },
        text = { key(connection) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (connection) {
                    ConnectionSettings(ui, bridge)
                } else {
                    SectionTitle(chatLocalized("My preview", "Мой предпросмотр"))
                    CallSwitch(chatLocalized("Show my camera", "Показывать мою камеру"), camera, setCamera)
                    CallSwitch(chatLocalized("Show my screen", "Показывать мой экран"), screen, setScreen)
                    Text(chatLocalized("Only changes what you see in the grid.", "Влияет только на то, что вы видите в сетке."),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (ui.screen && bridge.canChooseSource) TextButton(onClick = { dismiss(); bridge.changeScreen() }, enabled = ui.ready && ui.screenAllowed) {
                        Text(chatLocalized("Change shared window or display", "Сменить окно или экран"))
                    }
                    if (ui.tiles.any { !it.own && it.kind == "screen" } || ui.tiles.any { it.focus }) {
                        CallSources(ui, bridge, onSelect = dismiss)
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    TalkSettings(bridge)
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    SectionTitle(chatLocalized("Devices", "Устройства"))
                    if (showCaptureControls) {
                        TextButton(onClick = { dismiss(); bridge.command("camera") }, enabled = ui.cameraAllowed && camera != null) {
                            Text(if (ui.camera) chatLocalized("Turn off camera", "Выключить камеру") else chatLocalized("Turn on camera", "Включить камеру"))
                        }
                        TextButton(onClick = { dismiss(); bridge.command("screen") }, enabled = ui.screenAllowed && screen != null) {
                            Text(if (ui.screen) chatLocalized("Stop sharing", "Остановить показ") else chatLocalized("Share screen", "Показать экран"))
                        }
                    }
                    CallSwitch(chatLocalized("Play room audio", "Воспроизводить звук участников"), ui.playback) { bridge.command("playback") }
                    ui.deviceChoices.forEachIndexed { slot, choices ->
                        if (choices.isNotEmpty()) DevicePicker(
                            when (slot) {
                                0 -> chatLocalized("Microphone", "Микрофон")
                                1 -> chatLocalized("Camera", "Камера")
                                else -> chatLocalized("Audio output", "Вывод звука")
                            },
                            choices, ui.selectedDevices.getOrNull(slot) ?: 0, enabled = !checking && !ui.checkingMicrophone,
                        ) { device -> bridge.command("input", buildJsonObject { put("slot", slot); put("device", device.id) }) }
                    }
                    NoiseModePicker(ui.microphoneFilters?.noise, bridge::setNoiseMode)
                    CallSwitch(chatLocalized("Echo cancellation", "Подавление эха"),
                        ui.microphoneFilters?.echoCancellation, bridge::setEchoCancellation)
                    OutlinedButton(onClick = { checking = !checking },
                        enabled = checking || (ui.micAllowed && ui.deviceChoices.isNotEmpty())) {
                        Text(when {
                            ui.checkingMicrophone -> chatLocalized("Stop microphone check", "Завершить проверку")
                            checking -> chatLocalized("Cancel microphone check", "Отменить проверку")
                            else -> chatLocalized("Check microphone", "Проверить микрофон")
                        })
                    }
                    if (ui.checkingMicrophone) {
                        val level by bridge.microphoneLevel.collectAsState()
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            WorkspaceAvatar(ui.self, LocalChatProfile.current.name, 28.dp, level)
                            Text(chatLocalized("Speak to hear yourself. Only you can hear the check.",
                                "Говорите, чтобы услышать себя. Звук проверки слышен только вам."), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (ui.rawMicrophoneCheck) Text(chatLocalized(
                        "WebRTC noise suppression is only available when sending audio to the room.",
                        "Шумоподавление WebRTC на этом устройстве работает только при передаче в комнату."),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (ui.microphoneNotice.isNotEmpty()) Text(ui.microphoneNotice, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                    if (ui.outputNotice.isNotEmpty()) Text(ui.outputNotice, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    OutlinedButton(onClick = { connection = true }) {
                        Icon(Icons.Default.Lock, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(connectionLabel)
                    }
                }
            }
        } },
        dismissButton = if (connection) { { TextButton({ connection = false }) { Text(chatLocalized("Back", "Назад")) } } } else null,
        confirmButton = { TextButton(dismiss) { Text(chatLocalized("Done", "Готово")) } },
    )
}

@Composable
private fun ConnectionSettings(ui: CallUi, bridge: RoomSession) {
    var diagnostics by remember(bridge) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val status = ui.notice.ifBlank { ui.status.ifBlank { chatLocalized("Connecting…", "Подключение…") } }
    Text(status, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
    if (ui.consent != null) TextButton({ bridge.withdraw(ui.consent) }) {
        Text(chatLocalized("Withdraw P2P consent", "Отозвать согласие на P2P"))
    } else if (ui.pair) TextButton({ bridge.command("direct") }, enabled = ui.ready) {
        Text(chatLocalized("Allow a direct connection…", "Разрешить прямое соединение…"))
    }
    if (ui.fingerprint.isNotBlank()) {
        SectionTitle(chatLocalized("My key fingerprint", "Отпечаток моего ключа"))
        Fingerprint(ui.fingerprint)
    }
    if (ui.canRekey) TextButton({ bridge.command("rekey") }) { Text(chatLocalized("Rotate call keys", "Обновить ключи звонка")) }
    HorizontalDivider(Modifier.padding(vertical = 4.dp))
    TextButton({ diagnostics = !diagnostics }) {
        Text(if (diagnostics) chatLocalized("Hide diagnostics", "Скрыть диагностику") else chatLocalized("Show diagnostics", "Показать диагностику"))
    }
    if (diagnostics) {
        DisposableEffect(bridge) {
            bridge.diagnosticsVisible = true
            onDispose { bridge.diagnosticsVisible = false }
        }
        val labels = listOf(
            chatLocalized("Outgoing ICE", "ICE отправки"), chatLocalized("Incoming ICE", "ICE получения"),
            chatLocalized("Key epoch", "Эпоха ключей"), chatLocalized("Authenticated frames", "Проверенные кадры"),
            chatLocalized("Rejected frames", "Отклонённые кадры"), chatLocalized("Round-trip time", "Задержка"),
            chatLocalized("Rendered video frames", "Отрисовано кадров"), chatLocalized("Video freezes", "Замирания видео"),
            chatLocalized("Audio interruptions", "Прерывания звука"),
        )
        labels.forEachIndexed { index, label ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text(ui.stats.getOrNull(index) ?: "—", style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
}

@Composable
internal fun CallSwitch(label: String, checked: Boolean?, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value = checked == true, enabled = checked != null,
        role = Role.Switch, onValueChange = change).heightIn(min = 48.dp).padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked == true, onCheckedChange = null, enabled = checked != null)
    }
}

@Composable
private fun NoiseModePicker(mode: NoiseMode?, select: (NoiseMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labels = mapOf(
        NoiseMode.OFF to chatLocalized("Off", "Выкл."),
        NoiseMode.SIMPLE to chatLocalized("Basic", "Простое"),
        NoiseMode.AI to chatLocalized("AI", "С ИИ"),
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(chatLocalized("Noise suppression", "Шумоподавление"), Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { open = true }, enabled = mode != null, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(labels[mode] ?: "—")
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                labels.forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { open = false; select(value) },
                        trailingIcon = { if (mode == value) Icon(Icons.Default.Check, null, Modifier.size(16.dp)) })
                }
            }
        }
    }
}

@Composable
private fun DevicePicker(label: String, choices: List<RoomDevice>, current: Int, enabled: Boolean, select: (RoomDevice) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            OutlinedButton({ open = true }, enabled = enabled) {
                Text(choices.getOrNull(current)?.name ?: chatLocalized("Disconnected", "Устройство отключено"),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                choices.forEachIndexed { index, device ->
                    DropdownMenuItem(text = { Text(device.name) }, onClick = { open = false; select(device) },
                        trailingIcon = { if (index == current) Icon(Icons.Default.Check, null, Modifier.size(16.dp)) })
                }
            }
        }
    }
}

@Composable
internal fun Fingerprint(value: String) {
    SelectionContainer {
        Text(value.chunked(4).joinToString(" "), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface)
    }
}
