package org.debs.kalog.feature.chat.presentation.media

import kotlinx.serialization.json.JsonObject
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.notifications.ChatCue

internal class RoomAlerts(private val chat: String, private val alerts: ChatAlerts) {
    private var members: Set<String>? = null
    private var cameras = emptySet<String>()
    private var screens = emptySet<String>()
    private var localCamera = false
    private var localScreen = false
    private var closed = false

    @Synchronized
    fun update(state: JsonObject) {
        if (closed) return
        val self = state.str("session")
        val peers = state.rows("members").filter { it.str("session") != self }
        val present = peers.mapTo(mutableSetOf()) { it.str("session") }
        val sharing = peers.filter { it.str("screen").isNotEmpty() }.mapTo(mutableSetOf()) { it.str("session") }
        val video = if (state.on("direct")) {
            if (state.on("peerCamera")) setOf(state.str("peer")) else emptySet()
        } else {
            state.rows("tracks").filter { it.str("kind") == "video" && it.num("source_mline") == 1L }
                .mapTo(mutableSetOf()) { it.str("session_id") }.intersect(present)
        }
        val before = members
        if (before == null) {
            alerts.room(chat, ChatCue.Join)
        } else {
            if (!before.containsAll(present)) alerts.room(chat, ChatCue.Join)
            if (!present.containsAll(before)) alerts.room(chat, ChatCue.Leave)
            if (!screens.containsAll(sharing)) alerts.room(chat, ChatCue.ScreenOn, remote = true)
            if (screens.any { it in present && it !in sharing }) alerts.room(chat, ChatCue.ScreenOff)
            if (video.any { it in before && it !in cameras }) alerts.room(chat, ChatCue.CameraOn)
            if (cameras.any { it in present && it !in video }) alerts.room(chat, ChatCue.CameraOff)
        }
        members = present
        cameras = video
        screens = sharing
    }

    @Synchronized
    fun local(camera: Boolean, screen: Boolean) {
        if (closed || members == null) return
        if (camera != localCamera) alerts.room(chat, if (camera) ChatCue.CameraOn else ChatCue.CameraOff)
        if (screen != localScreen) alerts.room(chat, if (screen) ChatCue.ScreenOn else ChatCue.ScreenOff)
        localCamera = camera
        localScreen = screen
    }

    @Synchronized
    fun close() {
        if (!closed && members != null) alerts.room(chat, ChatCue.Leave)
        closed = true
    }
}
