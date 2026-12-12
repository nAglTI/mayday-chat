package org.debs.kalog.feature.chat.presentation.media

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.debs.kalog.feature.chat.localization.chatLocalized

object RoomTalkButtons {
    internal val active = AtomicReference<AndroidTalkInput?>()

    fun key(event: KeyEvent): Boolean = active.get()?.key(event) == true
    fun mouse(event: MotionEvent): Boolean = active.get()?.mouse(event) == true
    fun releaseKeys() { active.get()?.releaseKeys() }
}

internal class AndroidTalkInput(context: Context) : RoomTalkInput {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val permission = MutableStateFlow(Settings.canDrawOverlays(app))
    override val overlayPermission = permission.asStateFlow()
    override val keys = buildList {
        add(TalkKey(0, "On-screen button", "Кнопка на экране"))
        add(TalkKey(-MotionEvent.BUTTON_BACK, "Mouse 4 · Back", "Мышь 4 · Назад"))
        add(TalkKey(-MotionEvent.BUTTON_FORWARD, "Mouse 5 · Forward", "Мышь 5 · Вперёд"))
        add(TalkKey(-MotionEvent.BUTTON_TERTIARY, "Middle mouse", "Средняя кнопка мыши"))
        add(TalkKey(KeyEvent.KEYCODE_SHIFT_LEFT, "Left Shift", "Левый Shift"))
        add(TalkKey(KeyEvent.KEYCODE_SHIFT_RIGHT, "Right Shift", "Правый Shift"))
        add(TalkKey(KeyEvent.KEYCODE_CTRL_LEFT, "Left Ctrl", "Левый Ctrl"))
        add(TalkKey(KeyEvent.KEYCODE_CTRL_RIGHT, "Right Ctrl", "Правый Ctrl"))
        add(TalkKey(KeyEvent.KEYCODE_ALT_LEFT, "Left Alt", "Левый Alt"))
        add(TalkKey(KeyEvent.KEYCODE_ALT_RIGHT, "Right Alt", "Правый Alt"))
        add(TalkKey(KeyEvent.KEYCODE_SPACE, "Space", "Пробел"))
        for (i in 0..11) add(TalkKey(KeyEvent.KEYCODE_F1 + i, "F" + (i + 1)))
        for (i in 0..25) add(TalkKey(KeyEvent.KEYCODE_A + i, ('A' + i).toString()))
        for (i in 0..9) add(TalkKey(KeyEvent.KEYCODE_0 + i, i.toString()))
    }

    @Volatile private var selected: Int? = null
    @Volatile private var hardwareHeld = false
    @Volatile private var overlayHeld = false
    @Volatile private var wantOverlay = false
    @Volatile private var closed = false
    private var foreground = true
    private var observingScreen = false
    private var button: TextView? = null
    @Suppress("DEPRECATION")
    private val windowType = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
    private val windowContext by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            app.createDisplayContext(display).createWindowContext(windowType, null)
        } else app
    }
    private val windows get() = windowContext.getSystemService(WindowManager::class.java)
    private fun dp(value: Int) = (value * windowContext.resources.displayMetrics.density).roundToInt()

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) { releaseKeys(); hide() } else refresh()
        }
    }

    fun foreground(value: Boolean) {
        foreground = value
        releaseKeys()
        refresh()
    }

    fun releaseKeys() { hardwareHeld = false }

    fun key(event: KeyEvent): Boolean {
        val code = selected ?: return false
        val match = if (code > 0) event.keyCode == code else event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            ((code == -MotionEvent.BUTTON_BACK && event.keyCode == KeyEvent.KEYCODE_BACK) ||
                (code == -MotionEvent.BUTTON_FORWARD && event.keyCode == KeyEvent.KEYCODE_FORWARD))
        if (!match) return false
        hardwareHeld = !event.isCanceled && event.action == KeyEvent.ACTION_DOWN && (event.repeatCount == 0 || hardwareHeld)
        return true
    }

    fun mouse(event: MotionEvent): Boolean {
        val code = selected ?: return false
        if (code >= 0 || !event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) { releaseKeys(); return false }
        if (event.actionMasked != MotionEvent.ACTION_BUTTON_PRESS && event.actionMasked != MotionEvent.ACTION_BUTTON_RELEASE) return false
        if (event.actionButton != -code) return false
        hardwareHeld = event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS
        return true
    }

    override fun down(code: Int) = !closed && selected == code && (hardwareHeld || overlayHeld)

    override fun monitor(code: Int?, overlay: Boolean) {
        selected = code
        wantOverlay = overlay && code != null
        hardwareHeld = false
        overlayHeld = false
        if (code != null && !closed) RoomTalkButtons.active.set(this) else RoomTalkButtons.active.compareAndSet(this, null)
        main.post { refresh() }
    }

    override fun requestOverlayPermission() {
        val action = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + app.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { app.startActivity(action) }
        catch (_: android.content.ActivityNotFoundException) {
            try { app.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: android.content.ActivityNotFoundException) { }
        }
    }

    private fun refresh() {
        permission.value = Settings.canDrawOverlays(app)
        val watch = wantOverlay && !closed && RoomTalkButtons.active.get() === this && permission.value
        if (watch != observingScreen) {
            if (watch) {
                val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                    addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
                }
                ContextCompat.registerReceiver(app, screen, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            } else app.unregisterReceiver(screen)
            observingScreen = watch
        }
        if (!watch || foreground || !app.getSystemService(PowerManager::class.java).isInteractive ||
            app.getSystemService(KeyguardManager::class.java).isKeyguardLocked) { hide(); return }
        if (button != null) return
        val view = object : TextView(windowContext) {
            override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
                val allowed = super.onFilterTouchEventForSecurity(event)
                if (!allowed) release(this)
                return allowed
            }
            override fun onDetachedFromWindow() { overlayHeld = false; super.onDetachedFromWindow() }
            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                if (visibility != View.VISIBLE) release(this)
            }
        }
        val label = chatLocalized("Talk", "Говорить")
        view.text = label
        view.contentDescription = chatLocalized("Mayday · Hold to talk", "Mayday · Удерживайте, чтобы говорить")
        view.gravity = Gravity.CENTER
        view.minHeight = dp(48)
        view.setPadding(dp(18), 0, dp(18), 0)
        view.setTextColor(Color.WHITE)
        view.textSize = 15f
        view.elevation = dp(4).toFloat()
        view.isClickable = true
        view.filterTouchesWhenObscured = true
        fun background(color: Int) = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(color)
            setStroke(dp(1), Color.rgb(70, 200, 121))
        }
        view.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), background(Color.rgb(33, 122, 70)))
            addState(intArrayOf(), background(Color.rgb(32, 38, 35)))
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    overlayHeld = wantOverlay && !closed && !foreground && button === view
                    view.isPressed = overlayHeld
                }
                MotionEvent.ACTION_MOVE -> if (event.x < 0 || event.y < 0 || event.x >= view.width || event.y >= view.height) release(view)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> release(view)
            }
            true
        }
        val wrap = WindowManager.LayoutParams.WRAP_CONTENT
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE
        val params = WindowManager.LayoutParams(wrap, wrap, windowType, flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(12)
        }
        try { windows.addView(view, params); button = view }
        catch (_: WindowManager.BadTokenException) { permission.value = Settings.canDrawOverlays(app) }
        catch (_: SecurityException) { permission.value = false }
    }

    private fun release(view: View) { overlayHeld = false; view.isPressed = false }
    private fun hide() {
        val view = button ?: return
        button = null
        release(view)
        try { windows.removeViewImmediate(view) } catch (_: IllegalArgumentException) { }
    }

    override fun close() {
        closed = true
        monitor(null, false)
    }
}
