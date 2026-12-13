package org.debs.kalog.feature.chat.data.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome
import org.debs.kalog.feature.chat.localization.chatLocalized

@Serializable
data class NotificationOptions(
    val messages: Boolean = true,
    val invitations: Boolean = true,
    val messageSounds: Boolean = true,
    val roomSounds: Boolean = true,
    val videoSounds: Boolean = true,
    val screenNotifications: Boolean = true,
    val background: Boolean? = null,
    val mutedChats: Set<String> = emptySet(),
)

enum class ChatCue {
    Message, Invitation, Join, Leave, CameraOn, CameraOff, ScreenOn, ScreenOff
}

data class ChatAlert(val cue: ChatCue, val text: String?, val sound: Boolean)

class ChatAlerts internal constructor(
    private val vault: SecureKeyValueStorage,
    private val json: Json,
) {
    private val lock = Mutex()
    private val current = MutableStateFlow<NotificationOptions?>(null)
    val options = current.asStateFlow()
    val foreground = MutableStateFlow(true)
    val networkRevision = MutableStateFlow<Long?>(0L)
    val accountReady = MutableStateFlow(false)
    val backgroundUnavailable = MutableStateFlow(false)
    internal val visibleChat get() = reading.value.takeIf { foreground.value }
    internal val reading = MutableStateFlow<String?>(null)
    var android = false
        private set
    private val presenter = MutableStateFlow<((ChatAlert) -> Unit)?>(null)

    fun install(android: Boolean, show: (ChatAlert) -> Unit) {
        this.android = android
        foreground.value = !android
        presenter.value = show
    }

    suspend fun load(): NotificationOptions = lock.withLock {
        current.value ?: (vault.getStringOrNull(SETTINGS)?.let { json.decodeFromString<NotificationOptions>(it) }
            ?: NotificationOptions()).also { current.value = it }
    }

    fun detachPresenter() {
        presenter.value = null
    }

    internal suspend fun update(change: (NotificationOptions) -> NotificationOptions) = lock.withLock {
        val next = change(checkNotNull(current.value))
        vault.putString(SETTINGS, json.encodeToString(next))
        current.value = next
    }

    internal suspend fun reset() = lock.withLock {
        current.value = null
        reading.value = null
        accountReady.value = false
        backgroundUnavailable.value = false
    }

    internal suspend fun incoming(outcome: ChatSyncOutcome.Success) {
        if (outcome.invitations.isEmpty() && outcome.newMessages.isEmpty()) return
        val settings = try {
            load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (settings.invitations && outcome.invitations.any { it.chatId !in settings.mutedChats }) {
            show(ChatCue.Invitation, chatLocalized("New chat invitation", "Приглашение в чат"), settings.messageSounds)
        }
        if (!settings.messages) return
        val count = outcome.newMessages.count { it.chatId != visibleChat && it.chatId !in settings.mutedChats }
        if (count == 0) return
        val text = if (count == 1) chatLocalized("New message", "Новое сообщение")
            else chatLocalized("New messages", "Новые сообщения")
        show(ChatCue.Message, text, settings.messageSounds)
    }

    internal fun room(chat: String, cue: ChatCue, remote: Boolean = false) {
        val settings = current.value ?: return
        if (chat in settings.mutedChats) return
        val text = if (remote && cue == ChatCue.ScreenOn && settings.screenNotifications) {
            chatLocalized("Screen sharing started in your voice room", "В голосовой комнате началась демонстрация экрана")
        } else null
        val sound = when (cue) {
            ChatCue.Join, ChatCue.Leave -> settings.roomSounds
            else -> settings.videoSounds
        }
        show(cue, text, sound)
    }

    private fun show(cue: ChatCue, text: String?, sound: Boolean) {
        if (text == null && !sound) return
        try {
            presenter.value?.invoke(ChatAlert(cue, text, sound))
        } catch (_: Exception) {
            return
        }
    }

    private companion object {
        const val SETTINGS = "chat.notifications.v1"
    }
}
