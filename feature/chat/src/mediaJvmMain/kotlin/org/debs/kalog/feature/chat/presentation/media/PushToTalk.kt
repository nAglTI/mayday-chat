package org.debs.kalog.feature.chat.presentation.media

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class TalkKey(val code: Int, val name: String, val russian: String = name)
internal data class TalkMode(val enabled: Boolean, val key: Int, val overlay: Boolean) {
    fun encode() = listOf(enabled, key, overlay).joinToString("/")
}

internal interface RoomTalkInput {
    val keys: List<TalkKey>
    val overlayPermission: StateFlow<Boolean>? get() = null
    fun down(code: Int): Boolean
    fun monitor(code: Int?, overlay: Boolean) {}
    fun requestOverlayPermission() {}
    fun close() {}
}

internal class PushToTalk(val input: RoomTalkInput) {
    private val config = MutableStateFlow(TalkMode(false, input.keys.firstOrNull()?.code ?: 0, false))
    val mode = config.asStateFlow()
    private val pressing = MutableStateFlow(false)
    val held = pressing.asStateFlow()
    private var armed = false
    private var editing = false
    private var waitForRelease = true
    private var touchOwner: Any? = null

    fun restore(raw: String?) {
        if (raw == null) return
        val parts = raw.split('/')
        val enabled = parts.getOrNull(0)?.toBooleanStrictOrNull() ?: true
        val key = parts.getOrNull(1)?.toIntOrNull() ?: 0
        configure(TalkMode(enabled, key, parts.getOrNull(2)?.toBooleanStrictOrNull() == true))
    }

    @Synchronized fun configure(value: TalkMode) {
        config.value = value.copy(key = value.key.takeIf { code -> input.keys.any { it.code == code } } ?: 0,
            overlay = value.overlay && input.overlayPermission != null)
        reset()
    }

    @Synchronized fun arm(enabled: Boolean) {
        armed = enabled
        reset()
    }

    @Synchronized fun editingKey(value: Boolean) {
        editing = value
        reset()
    }

    private fun reset() {
        touchOwner = null
        pressing.value = false
        waitForRelease = true
        val options = config.value
        val listen = armed && options.enabled && !editing
        input.monitor(options.key.takeIf { listen }, listen && options.overlay)
    }

    @Synchronized fun touch(owner: Any, pressed: Boolean) {
        if (pressed && armed && config.value.enabled && !editing) touchOwner = owner
        else if (touchOwner === owner) touchOwner = null
    }

    @Synchronized fun permitsAudio(): Boolean {
        if (!armed || editing) return false
        val options = config.value
        if (!options.enabled) return true
        val down = input.down(options.key)
        if (!down) waitForRelease = false
        val open = touchOwner != null || (down && !waitForRelease)
        pressing.value = open
        return open
    }
}
