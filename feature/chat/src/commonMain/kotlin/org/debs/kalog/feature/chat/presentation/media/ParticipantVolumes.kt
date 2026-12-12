package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.localization.chatLocalized
import kotlin.math.roundToInt

internal const val defaultParticipantVolume = 100
private const val maxParticipantVolume = 500

internal class ParticipantVolumes(
    private val keys: ChatKeyStore,
    private val storage: SecureKeyValueStorage,
    private val scope: CoroutineScope,
) {
    private val values = MutableStateFlow(emptyMap<String, Int>())
    val levels = values.asStateFlow()
    private val storageLock = Mutex()
    private var storageKey: String? = null

    suspend fun restore() = storageLock.withLock {
        if (storageKey != null) return@withLock
        try {
            val owner = keys.currentUserId()?.takeIf { it.isNotBlank() } ?: return@withLock
            val key = "media.participantVolumes." + owner
            val encoded = storage.getStringOrNull(key)
            values.value = encoded?.let { Json.decodeFromString<Map<String, Int>>(it) }.orEmpty()
                .filterValues { it in 0..maxParticipantVolume && it != defaultParticipantVolume } + values.value
            storageKey = key
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withLock
        }
    }

    fun set(user: String, percent: Int) {
        val value = percent.coerceIn(0, maxParticipantVolume)
        values.update { if (value == defaultParticipantVolume) it - user else it + (user to value) }
    }

    fun save() {
        scope.launch(Dispatchers.Default) {
            storageLock.withLock {
                val key = storageKey ?: return@withLock
                val snapshot = values.value
                try {
                    if (snapshot.isEmpty()) storage.remove(key) else storage.putString(key, Json.encodeToString(snapshot))
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@withLock
                }
            }
        }
    }
}

@Composable
internal fun ParticipantVolumeMenu(
    user: String,
    name: String,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    if (user.isBlank() || user == LocalChatProfile.current.id) {
        Box(modifier, content = content)
        return
    }
    val volumes = LocalVoiceNavigation.current.volumes
    val label = chatLocalized("Participant volume", "Громкость участника")
    var editingAlias by remember(user) { mutableStateOf(false) }
    if (editingAlias) org.debs.kalog.feature.chat.presentation.components.AliasDialog(user) { editingAlias = false }
    var anchor by remember(user) { mutableStateOf<IntOffset?>(null) }
    Box(modifier.semantics { onLongClick(label) { anchor = IntOffset.Zero; true } }.pointerInput(user) {
        detectParticipantMenuGesture { point -> anchor = IntOffset(point.x.roundToInt(), point.y.roundToInt()) }
    }) {
        content()
        anchor?.let { position ->
            val ready by produceState(false, volumes) {
                withContext(Dispatchers.Default) { volumes.restore() }
                value = true
            }
            val levels by volumes.levels.collectAsState()
            val percent = levels[user] ?: defaultParticipantVolume
            Box(Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { position }) {
                DropdownMenu(expanded = true, onDismissRequest = { anchor = null }) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(chatLocalized("Local name", "Локальное имя")) },
                        onClick = { anchor = null; editingAlias = true })
                    if (enabled) Column(Modifier.width(250.dp).padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Text(if (ready) "$percent%" else "…", style = MaterialTheme.typography.labelLarge)
                        }
                        Slider(value = percent.toFloat(), onValueChange = { volumes.set(user, it.roundToInt()) },
                            enabled = ready, valueRange = 0f..maxParticipantVolume.toFloat(), onValueChangeFinished = volumes::save,
                            modifier = Modifier.semantics { contentDescription = label; stateDescription = "$percent%" })
                        TextButton(onClick = { volumes.set(user, defaultParticipantVolume); volumes.save() },
                            enabled = ready && percent != defaultParticipantVolume, modifier = Modifier.align(Alignment.End)) {
                            Text(chatLocalized("Reset to 100%", "Вернуть 100%"))
                        }
                    }
                }
            }
        }
    }
}

internal expect suspend fun PointerInputScope.detectParticipantMenuGesture(onOpen: (Offset) -> Unit)

internal suspend fun PointerInputScope.detectMobileParticipantMenu(onOpen: (Offset) -> Unit) {
    awaitEachGesture {
        var press = awaitPointerEvent(PointerEventPass.Initial)
        while (press.type != PointerEventType.Press) press = awaitPointerEvent(PointerEventPass.Initial)
        val down = press.changes.firstOrNull() ?: return@awaitEachGesture
        if (press.buttons.isSecondaryPressed) {
            down.consume()
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            up.consume()
            onOpen(up.position)
        } else if (down.type != PointerType.Mouse) {
            val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            onOpen(held.position)
            waitForUpOrCancellation(PointerEventPass.Initial)?.consume()
        }
    }
}
