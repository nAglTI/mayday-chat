package org.debs.kalog.feature.chat.presentation.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

internal class RoomAudio(context: Context, private val changed: (Boolean) -> Unit) {
    private val manager = checkNotNull(context.getSystemService(AudioManager::class.java))
    private var closed = false
    private var requested = false
    private var previousMode: Int? = null
    private var assignedOutput = false
    private var routes = emptyList<AudioDeviceInfo>()
    private val listener = AudioManager.OnAudioFocusChangeListener { focus ->
        if (!closed) changed(focus == AudioManager.AUDIOFOCUS_GAIN)
    }
    private val focusRequest = if (Build.VERSION.SDK_INT >= 26) {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
            .build()
    } else null

    @Suppress("DEPRECATION")
    fun activate(): Boolean {
        if (closed) return false
        val result = if (Build.VERSION.SDK_INT >= 26) manager.requestAudioFocus(checkNotNull(focusRequest))
        else manager.requestAudioFocus(listener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        requested = requested || granted
        if (granted && previousMode == null) {
            previousMode = manager.mode
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        changed(granted)
        return granted
    }

    fun outputs(): List<RoomDevice> {
        if (closed || Build.VERSION.SDK_INT < 31) return emptyList()
        routes = manager.availableCommunicationDevices
        return listOf(RoomDevice("", "Системное устройство")) + routes.map { device ->
            val name = when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Разговорный динамик"
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Громкая связь"
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth-гарнитура"
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth-динамик"
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Проводная гарнитура"
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB-аудио"
                else -> "Аудиоустройство"
            }
            device.roomDevice(routes, name)
        }
    }

    fun outputDevice(index: Int): AudioDeviceInfo? =
        if (index == 0) null else routes.getOrNull(index - 1) ?: throw NoSuchElementException()

    fun select(index: Int) {
        check(!closed && Build.VERSION.SDK_INT >= 31)
        if (index == 0) { manager.clearCommunicationDevice(); assignedOutput = false }
        else { check(manager.setCommunicationDevice(routes[index - 1])); assignedOutput = true }
    }

    @Suppress("DEPRECATION")
    fun close() {
        if (closed) return
        closed = true
        if (Build.VERSION.SDK_INT >= 31 && assignedOutput) manager.clearCommunicationDevice()
        if (previousMode != null && manager.mode == AudioManager.MODE_IN_COMMUNICATION) manager.mode = checkNotNull(previousMode)
        if (!requested) return
        if (Build.VERSION.SDK_INT >= 26) manager.abandonAudioFocusRequest(checkNotNull(focusRequest))
        else manager.abandonAudioFocus(listener)
    }
}
