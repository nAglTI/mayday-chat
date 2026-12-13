package org.debs.kalog.feature.chat.presentation.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.notifications.NotificationOptions
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.koin.compose.koinInject

@Composable
fun NotificationSetup(accountInstance: Int) {
    val alerts = koinInject<ChatAlerts>()
    val options by alerts.options.collectAsState()
    val scope = rememberCoroutineScope()
    var failed by remember(accountInstance) { mutableStateOf(false) }
    var dismissed by remember(accountInstance) { mutableStateOf(false) }
    DisposableEffect(accountInstance) {
        alerts.accountReady.value = true
        onDispose { alerts.accountReady.value = false }
    }
    LaunchedEffect(accountInstance) {
        try {
            alerts.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    if (!alerts.android || dismissed || options == null || options?.background != null) return
    fun choose(enabled: Boolean) {
        if (failed && !enabled) {
            dismissed = true
            return
        }
        scope.launch {
            try {
                alerts.update { it.copy(background = enabled) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }
    AlertDialog(
        onDismissRequest = { choose(false) },
        title = { Text(chatLocalized("Messages in the background", "Сообщения в фоне")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(chatLocalized(
                    "Keep a connection to Mayday for faster delivery with a silent status notification. Battery saver checks periodically. You can switch modes in Settings.",
                    "Для быстрой доставки Mayday поддерживает соединение и показывает тихое уведомление. В режиме экономии сообщения проверяются периодически. Режим можно изменить в настройках.",
                ))
                if (failed) SaveError()
            }
        },
        confirmButton = { TextButton({ choose(true) }) { Text(chatLocalized("Fast delivery", "Быстрая доставка")) } },
        dismissButton = { TextButton({ choose(false) }) { Text(chatLocalized("Battery saver", "Экономия заряда")) } },
    )
}

@Composable
internal fun NotificationSettings(chatId: String? = null) {
    val alerts = koinInject<ChatAlerts>()
    val options by alerts.options.collectAsState()
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    fun save(change: (NotificationOptions) -> NotificationOptions) {
        scope.launch {
            try {
                alerts.update(change)
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
            val state = options
            if (state == null) {
                TextButton(onClick = {
                    scope.launch {
                        try { alerts.load() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failed = true }
                    }
                }) { Text(chatLocalized("Load notification settings", "Загрузить настройки уведомлений")) }
            } else if (chatId != null) {
                OptionRow(chatLocalized("Chat notifications", "Уведомления чата"), chatId !in state.mutedChats,
                    chatLocalized("Includes voice room sounds. Unread messages are still counted.",
                        "Включая звуки голосовых комнат. Непрочитанные сообщения по-прежнему учитываются.")) { enabled ->
                    save { it.copy(mutedChats = if (enabled) it.mutedChats - chatId else it.mutedChats + chatId) }
                }
            } else {
                Text(chatLocalized("Notifications and sounds", "Уведомления и звуки"),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(vertical = 6.dp))
                OptionRow(chatLocalized("New messages", "Новые сообщения"), state.messages,
                    chatLocalized("Only when you are not viewing that chat", "Только когда вы не смотрите этот чат")) { value ->
                    save { it.copy(messages = value) }
                }
                OptionRow(chatLocalized("Chat invitations", "Приглашения в чат"), state.invitations) { value ->
                    save { it.copy(invitations = value) }
                }
                OptionRow(chatLocalized("Message and invitation sounds", "Звук сообщений и приглашений"), state.messageSounds) { value ->
                    save { it.copy(messageSounds = value) }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                OptionRow(chatLocalized("Join and leave sounds", "Звук входа и выхода из комнаты"), state.roomSounds) { value ->
                    save { it.copy(roomSounds = value) }
                }
                OptionRow(chatLocalized("Camera and screen sharing sounds", "Звуки камеры и демонстрации экрана"), state.videoSounds) { value ->
                    save { it.copy(videoSounds = value) }
                }
                OptionRow(chatLocalized("Screen sharing notifications", "Уведомлять о начале демонстрации"), state.screenNotifications,
                    chatLocalized("In the voice room you joined", "В голосовой комнате, где вы находитесь")) { value ->
                    save { it.copy(screenNotifications = value) }
                }
                if (alerts.android) {
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    val unavailable by alerts.backgroundUnavailable.collectAsState()
                    OptionRow(chatLocalized("Fast background delivery", "Быстрая доставка в фоне"), state.background == true,
                        if (state.background == true && unavailable)
                            chatLocalized("Service unavailable. Periodic checks are active.", "Служба недоступна. Работает периодическая проверка.")
                        else if (state.background == true)
                            chatLocalized("Keeps a connection with a silent status notification", "Постоянное соединение с тихим уведомлением")
                        else chatLocalized("Battery saver · checks every 15 minutes or later", "Экономия заряда · проверка раз в 15 минут или реже")
                    ) { value -> save { it.copy(background = value) } }
                }
            }
            if (failed) SaveError()
        }
    }
}

@Composable
private fun SaveError() {
    Text(chatLocalized("Notification settings unavailable", "Настройки уведомлений недоступны"),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun OptionRow(label: String, checked: Boolean, hint: String? = null, toggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(checked, role = Role.Switch, onValueChange = toggle).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
