package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.automirrored.filled.StopScreenShare
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.debs.kalog.core.preferences.KeyValueStorage
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.koin.compose.koinInject

private const val cameraPreview = "media.preview.camera"
private const val screenPreview = "media.preview.screen"

@Composable
internal fun RoomCallPanel(
    bridge: RoomSession,
    localLevel: Float,
    onLeave: () -> Unit,
    onRetry: () -> Unit,
) {
    val ui by bridge.ui.collectAsState()
    val prefs = koinInject<KeyValueStorage>()
    val scope = rememberCoroutineScope()
    val camera: Boolean? by remember(prefs) { prefs.observeBoolean(cameraPreview, true) }.collectAsState(initial = null)
    val screen: Boolean? by remember(prefs) { prefs.observeBoolean(screenPreview, true) }.collectAsState(initial = null)
    val colors = MaterialTheme.colorScheme
    var settings by remember(bridge) { mutableStateOf(false) }
    val showSettings = settings && !ui.ended && ui.trust == null && ui.pendingConsent == null

    LaunchedEffect(bridge, ui.available, camera, screen) {
        if (ui.available && camera != null && screen != null) bridge.command("previews", buildJsonObject {
            put("camera", camera == true)
            put("screen", screen == true)
        })
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(colors.surface)) {
        val compact = maxWidth < 340.dp || maxHeight < 210.dp
        val large = maxWidth >= 680.dp * LocalDensity.current.fontScale.coerceAtLeast(1f) && maxHeight >= 240.dp
        val showCaptureButtons = maxWidth >= 276.dp
        val showAudioButton = maxWidth >= 350.dp
        val margin = if (compact) 4.dp else 12.dp
        val joiningLabel = chatLocalized("Joining room", "Вход в комнату")
        val alert = when {
            ui.ended -> ui.status
            ui.warning -> chatLocalized("Protected frames could not be read", "Не удалось расшифровать кадры")
            ui.mediaUnavailable -> ui.status
            else -> ui.notice
        }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxWidth().weight(1f).background(colors.surfaceContainerLowest)) {
                if (alert.isNotBlank()) {
                    Surface(color = if (ui.warning || ui.ended || ui.mediaUnavailable) colors.errorContainer else colors.secondaryContainer) {
                        Row(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
                            .padding(horizontal = margin, vertical = if (compact) 1.dp else 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Info, null, Modifier.size(18.dp))
                            Text(alert, Modifier.weight(1f).padding(vertical = 3.dp), style = MaterialTheme.typography.bodyMedium,
                                maxLines = if (compact) 1 else 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    if (!ui.available && !ui.ended) {
                        CircularProgressIndicator(Modifier.size(if (compact) 18.dp else 28.dp)
                            .semantics { contentDescription = joiningLabel }, strokeWidth = 2.dp)
                    } else if (ui.tiles.isNotEmpty()) {
                        RoomVideoGrid(ui, bridge, localLevel)
                    } else {
                        Icon(if (ui.ended) Icons.Default.HeadsetOff else Icons.Default.Headset, null,
                            Modifier.size(if (compact) 22.dp else 36.dp), tint = colors.outline)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().padding(horizontal = margin, vertical = if (compact) 2.dp else 9.dp),
                contentAlignment = Alignment.Center) {
                Row(Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (ui.ended || ui.mediaUnavailable) {
                        CallButton(Icons.Default.Refresh, chatLocalized("Reconnect to the room", "Переподключиться к комнате"),
                            false, true, large, chatLocalized("Reconnect", "Переподключиться"), onClick = onRetry)
                    }
                    if (!ui.ended) {
                        val mode by bridge.talk.mode.collectAsState()
                        val mic = if (ui.mic) chatLocalized("Mute microphone", "Выключить микрофон") else chatLocalized("Unmute microphone", "Включить микрофон")
                        val video = if (ui.camera) chatLocalized("Turn off camera", "Выключить камеру") else chatLocalized("Turn on camera", "Включить камеру")
                        val share = if (ui.screen) chatLocalized("Stop sharing", "Остановить показ") else chatLocalized("Share screen", "Показать экран")
                        CallButton(if (ui.mic) Icons.Default.Mic else Icons.Default.MicOff, mic, ui.mic,
                            ui.micAllowed, large, chatLocalized("Mic", "Микрофон")) { bridge.command("mic") }
                        if (mode.enabled && ui.mic) HoldToTalk(bridge.talk, ui.micAllowed)
                        if (showAudioButton) CallButton(if (ui.playback) Icons.Default.Headset else Icons.Default.HeadsetOff,
                            if (ui.playback) chatLocalized("Mute room audio", "Выключить звук участников") else chatLocalized("Unmute room audio", "Включить звук участников"),
                            ui.playback, ui.available, large, chatLocalized("Audio", "Звук")) { bridge.command("playback") }
                        if (showCaptureButtons) {
                            CallButton(if (ui.camera) Icons.Default.Videocam else Icons.Default.VideocamOff, video,
                                ui.camera, ui.cameraAllowed && camera != null, large, chatLocalized("Camera", "Камера")) { bridge.command("camera") }
                            CallButton(if (ui.screen) Icons.AutoMirrored.Filled.StopScreenShare else Icons.AutoMirrored.Filled.ScreenShare, share,
                                ui.screen, ui.screenAllowed && screen != null, large, chatLocalized("Screen", "Экран")) { bridge.command("screen") }
                        }
                        CallButton(Icons.Default.MoreHoriz, chatLocalized("Call settings", "Настройки звонка"),
                            false, true, large, chatLocalized("More", "Ещё")) { settings = true }
                    }
                    CallButton(Icons.Default.CallEnd, chatLocalized("Leave room", "Выйти из комнаты"),
                        false, true, large, chatLocalized("Leave", "Выйти"), danger = true, onClick = onLeave)
                }
            }
        }
        if (showSettings) {
            RoomCallSettings(ui, bridge, camera, screen, showCaptureControls = !showCaptureButtons,
                setCamera = { value -> scope.launch { prefs.putBoolean(cameraPreview, value) } },
                setScreen = { value -> scope.launch { prefs.putBoolean(screenPreview, value) } },
                dismiss = { settings = false })
        }
    }

    val choices by bridge.screenChoices.collectAsState()
    choices?.takeIf { ui.ready && ui.trust == null && ui.pendingConsent == null }?.let { picker ->
        CaptureSourceDialog(picker, bridge::sourceThumbnail, bridge::selectScreen, bridge::refreshScreens, bridge::cancelPicker)
    }
    ui.trust?.let { contact ->
        var showFingerprint by remember(contact) { mutableStateOf(false) }
        AlertDialog(onDismissRequest = {}, title = { Text(chatLocalized("Participant’s chat key changed", "Ключ участника изменился")) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(contact.name, style = MaterialTheme.typography.titleLarge)
                Text(chatLocalized("If you didn’t expect this change, contact the participant before accepting the new key.",
                    "Если вы не ожидали смены ключа, свяжитесь с участником перед тем, как принять новый ключ."))
                if (showFingerprint) Fingerprint(contact.fingerprint)
                else TextButton({ showFingerprint = true }) {
                    Text(chatLocalized("Show new key fingerprint", "Показать отпечаток нового ключа"))
                }
            } },
            confirmButton = { TextButton({ bridge.command("trust", Json.encodeToJsonElement(contact).jsonObject) }) {
                Text(chatLocalized("Accept new key", "Принять новый ключ"))
            } },
            dismissButton = { TextButton(onLeave) { Text(chatLocalized("Leave room", "Выйти из комнаты")) } })
    }
    ui.pendingConsent?.let { choice ->
        AlertDialog(onDismissRequest = { bridge.command("cancelDirect") },
            title = { Text(chatLocalized("Allow a direct connection?", "Разрешить прямое соединение?")) },
            text = { Text(chatLocalized("With mutual consent, " + choice.name + " can see your public IP address. You can withdraw consent in call settings.",
                "При обоюдном согласии " + choice.name + " сможет увидеть ваш публичный IP. Согласие можно отозвать в настройках звонка.")) },
            confirmButton = { TextButton({ bridge.command("allowDirect", Json.encodeToJsonElement(choice).jsonObject) }) {
                Text(chatLocalized("Allow P2P", "Разрешить P2P"))
            } },
            dismissButton = { TextButton({ bridge.command("cancelDirect") }) { Text(chatLocalized("Cancel", "Отмена")) } })
    }
}

@Composable
internal fun CallSources(ui: CallUi, bridge: RoomSession, onSelect: () -> Unit) {
    fun select(action: String) {
        bridge.command(action)
        onSelect()
    }
    val remote = ui.tiles.filter { !it.own && it.kind == "screen" }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (ui.tiles.any { it.focus }) AssistChip(onClick = { select("grid") },
            label = { Text(chatLocalized("Back to grid", "Вернуться к сетке")) }, leadingIcon = { Icon(Icons.Default.GridView, null, Modifier.size(16.dp)) })
        remote.forEach { tile ->
            val name = org.debs.kalog.feature.chat.presentation.components.profileName(tile.user, tile.name)
            FilterChip(selected = tile.watch, onClick = { bridge.toggleWatch(tile); onSelect() },
                enabled = ui.ready || tile.watch, label = {
                    Text((if (tile.watch) chatLocalized("Watching", "Просмотр") else chatLocalized("Watch screen", "Смотреть экран")) + " · " + name)
                }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.ScreenShare, null, Modifier.size(16.dp)) })
        }
        if (remote.size > 1 && (remote.any { !it.watch } || ui.tiles.any { it.focus })) AssistChip(
            onClick = { select("all") }, enabled = ui.ready, label = { Text(chatLocalized("Watch all screens", "Смотреть все экраны")) })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CallButton(
    icon: ImageVector, description: String, selected: Boolean, enabled: Boolean,
    showLabel: Boolean, label: String, danger: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background = when {
        danger -> colors.error
        selected -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val foreground = when {
        danger -> colors.onError
        selected -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    val fill by animateColorAsState(if (enabled) background else colors.surfaceContainerLow, tween(150), label = "control fill")
    val ink by animateColorAsState(if (enabled) foreground else colors.onSurface.copy(alpha = .38f), tween(150), label = "control icon")
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(description) } }, state = rememberTooltipState()) {
        Surface(onClick = onClick, enabled = enabled, shape = CircleShape, color = fill, contentColor = ink,
            modifier = Modifier.semantics { role = Role.Button; contentDescription = description }) {
            Row(if (showLabel) Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp) else Modifier.size(48.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                Crossfade(icon, animationSpec = tween(110), label = "control state") { glyph ->
                    Icon(glyph, null, Modifier.size(22.dp))
                }
                if (showLabel) Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            }
        }
    }
}
