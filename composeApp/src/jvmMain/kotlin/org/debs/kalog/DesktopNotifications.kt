package org.debs.kalog

import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.TrayState
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.debs.kalog.feature.chat.data.notifications.AlertAudio
import org.debs.kalog.feature.chat.data.notifications.ChatAlert
import org.debs.kalog.feature.chat.data.notifications.ChatCue

internal class DesktopNotifications(
    private val window: Window,
    private val tray: TrayState,
    private val scope: CoroutineScope,
) {
    private val playing = Mutex()
    private var silent: SilentBalloon? = null

    fun show(alert: ChatAlert) {
        scope.launch {
            val text = alert.text
            if (text != null) {
                if (alert.sound && !window.isFocused && alert.cue != ChatCue.ScreenOn) {
                    tray.sendNotification(Notification("Mayday Chat", text))
                    return@launch
                }
                if (Platform.isWindows()) {
                    val delivered = runCatching {
                        val balloon = silent ?: SilentBalloon(window).also { silent = it }
                        balloon.show(text)
                    }.getOrDefault(false)
                    if (!delivered && alert.sound) {
                        tray.sendNotification(Notification("Mayday Chat", text))
                        return@launch
                    }
                } else {
                    tray.sendNotification(Notification("Mayday Chat", text))
                }
            }
            if (alert.sound) play(alert.cue)
        }
    }

    private fun play(cue: ChatCue) {
        if (!playing.tryLock()) return
        scope.launch(Dispatchers.IO) {
            try {
                val samples = AlertAudio.samples(cue)
                val bytes = ByteArray(samples.size * 2)
                samples.forEachIndexed { index, sample ->
                    bytes[2 * index] = sample.toByte()
                    bytes[2 * index + 1] = (sample.toInt() shr 8).toByte()
                }
                val format = AudioFormat(AlertAudio.SAMPLE_RATE.toFloat(), 16, 1, true, false)
                AudioSystem.getSourceDataLine(format).use { line ->
                    line.open(format)
                    line.start()
                    line.write(bytes, 0, bytes.size)
                    line.drain()
                }
            } catch (_: Exception) {
                return@launch
            } finally {
                playing.unlock()
            }
        }
    }

    fun close() {
        silent?.close()
        silent = null
    }
}

private interface NotificationShell : StdCallLibrary {
    fun Shell_NotifyIconW(action: Int, data: BalloonData): Boolean
}

@Structure.FieldOrder("cbSize", "hWnd", "id", "flags", "callback", "icon", "tip", "state", "stateMask",
    "info", "timeout", "title", "infoFlags", "guid", "balloonIcon")
internal class BalloonData : Structure() {
    @JvmField var cbSize = 0
    @JvmField var hWnd: Pointer? = null
    @JvmField var id = 1001
    @JvmField var flags = 0
    @JvmField var callback = 0
    @JvmField var icon: Pointer? = null
    @JvmField var tip = CharArray(128)
    @JvmField var state = 0
    @JvmField var stateMask = 0
    @JvmField var info = CharArray(256)
    @JvmField var timeout = 0
    @JvmField var title = CharArray(64)
    @JvmField var infoFlags = 0
    @JvmField var guid = ByteArray(16)
    @JvmField var balloonIcon: Pointer? = null
}

private class SilentBalloon(window: Window) {
    private val shell = Native.load("shell32", NotificationShell::class.java)
    private val data = BalloonData().apply {
        cbSize = size()
        hWnd = Native.getWindowPointer(window)
        state = NIS_HIDDEN
        stateMask = NIS_HIDDEN
        infoFlags = NIIF_NOSOUND or NIIF_RESPECT_QUIET_TIME
        "Mayday Chat".toCharArray().copyInto(title)
    }

    fun show(text: String): Boolean {
        data.info.fill(0.toChar())
        text.take(data.info.size - 1).toCharArray().copyInto(data.info)
        data.flags = NIF_INFO
        if (shell.Shell_NotifyIconW(NIM_MODIFY, data)) return true
        data.flags = NIF_STATE
        if (!shell.Shell_NotifyIconW(NIM_ADD, data)) return false
        data.flags = NIF_INFO
        return shell.Shell_NotifyIconW(NIM_MODIFY, data)
    }

    fun close() {
        shell.Shell_NotifyIconW(NIM_DELETE, data)
    }

    private companion object {
        const val NIM_ADD = 0
        const val NIM_MODIFY = 1
        const val NIM_DELETE = 2
        const val NIF_STATE = 8
        const val NIF_INFO = 16
        const val NIS_HIDDEN = 1
        const val NIIF_NOSOUND = 16
        const val NIIF_RESPECT_QUIET_TIME = 128
    }
}
