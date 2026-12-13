package org.debs.kalog

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberTrayState
import java.awt.GraphicsEnvironment
import java.awt.Taskbar
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.imageio.ImageIO
import org.debs.kalog.di.initKoin
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.koin.core.context.GlobalContext

fun main() {
    val startupUnlock = JvmStartupAppLock.unlockOrExit()
    if (!startupUnlock.allowed) return

    initKoin()
    configureDesktopAppIcon()

    application {
        val trayState = rememberTrayState()
        val notifications = remember { GlobalContext.get().get<ChatAlerts>() }
        val appScope = rememberCoroutineScope()
        val appIcon = painterResource(desktopIconResourcePath())
        var isWindowVisible by remember { mutableStateOf(true) }
        var trayNotificationShown by remember { mutableStateOf(false) }
        var reducedProtectionWarningShown by remember { mutableStateOf(false) }

        Tray(
            icon = appIcon,
            state = trayState,
            tooltip = "Mayday Chat",
            onAction = { isWindowVisible = true },
        ) {
            Item(
                text = "Open Mayday Chat",
                onClick = { isWindowVisible = true },
            )
            Item(
                text = "Exit",
                onClick = ::exitApplication,
            )
        }

        Window(
            visible = isWindowVisible,
            onCloseRequest = {
                notifications.foreground.value = false
                isWindowVisible = false
                if (!trayNotificationShown) {
                    trayNotificationShown = true
                    trayState.sendNotification(
                        Notification(
                            title = "Mayday Chat",
                            message = "Mayday Chat is still running in the system tray.",
                        ),
                    )
                }
            },
            title = "Mayday Chat",
            icon = appIcon,
        ) {
            DisposableEffect(window, trayState) {
                val presenter = DesktopNotifications(window, trayState, appScope)
                notifications.install(android = false, show = presenter::show)
                val focus = object : WindowAdapter() {
                    override fun windowGainedFocus(event: WindowEvent) { notifications.foreground.value = true }
                    override fun windowLostFocus(event: WindowEvent) { notifications.foreground.value = false }
                }
                notifications.foreground.value = window.isFocused
                window.addWindowFocusListener(focus)
                onDispose {
                    window.removeWindowFocusListener(focus)
                    notifications.detachPresenter()
                    presenter.close()
                }
            }
            if (startupUnlock.showReducedProtectionWarning && !reducedProtectionWarningShown) {
                LaunchedEffect(Unit) {
                    reducedProtectionWarningShown = true
                    JvmStartupAppLock.showReducedProtectionWarning()
                }
            }
            App(protectedDeviceLockAvailable = true)
        }
    }
}

private fun configureDesktopAppIcon() {
    if (GraphicsEnvironment.isHeadless()) return
    runCatching {
        if (!Taskbar.isTaskbarSupported()) return
        val taskbar = Taskbar.getTaskbar()
        if (!taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) return
        val iconUrl = Thread.currentThread()
            .contextClassLoader
            .getResource(desktopIconResourcePath())
            ?: return
        taskbar.iconImage = ImageIO.read(iconUrl)
    }
}

private fun desktopIconResourcePath(): String {
    return if (System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)) {
        "icons/mayday-chat-macos.png"
    } else {
        "icons/mayday-chat.png"
    }
}
