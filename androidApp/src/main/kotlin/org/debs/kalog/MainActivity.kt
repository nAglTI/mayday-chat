package org.debs.kalog

import android.Manifest
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.view.KeyEvent
import android.view.MotionEvent
import org.debs.kalog.feature.chat.presentation.media.RoomTalkButtons
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.debs.kalog.feature.chat.presentation.platform.AndroidChatPlatformBridge
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.sync.ChatDeliveryService
import org.debs.kalog.sync.ChatSyncScheduler
import org.koin.core.context.GlobalContext

class MainActivity : FragmentActivity() {
    private lateinit var deviceCredentialLauncher: ActivityResultLauncher<Intent>
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>
    private val alerts by lazy { GlobalContext.get().get<ChatAlerts>() }
    private var contentShown = false
    private var protectedDeviceContentShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                scrim = android.graphics.Color.TRANSPARENT,
                darkScrim = android.graphics.Color.TRANSPARENT,
            ),
            navigationBarStyle = SystemBarStyle.light(
                scrim = android.graphics.Color.TRANSPARENT,
                darkScrim = android.graphics.Color.argb(0x80, 0x1B, 0x1B, 0x1B),
            ),
        )
        super.onCreate(savedInstanceState)
        AndroidChatPlatformBridge.register(this)

        notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // The worker remains best-effort even when notification permission is denied.
        }
        deviceCredentialLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                showAppContent(protectedDeviceLockAvailable = true)
            } else {
                finish()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(alerts.accountReady, alerts.options) { ready, options ->
                    ready && options?.background == true
                }.distinctUntilChanged().collect { enabled ->
                    if (enabled) ChatDeliveryService.start(this@MainActivity, alerts)
                }
            }
        }
        requestStartupUnlock()
    }

    override fun onStart() {
        super.onStart()
        alerts.foreground.value = contentShown && protectedDeviceContentShown
    }

    override fun onStop() {
        alerts.foreground.value = false
        super.onStop()
    }

    override fun dispatchKeyEvent(event: KeyEvent) = RoomTalkButtons.key(event) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent) = RoomTalkButtons.mouse(event) || super.dispatchGenericMotionEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) RoomTalkButtons.releaseKeys()
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onResume() {
        super.onResume()
        if (contentShown && !protectedDeviceContentShown && isDeviceSecure()) {
            contentShown = false
            requestStartupUnlock()
        }
    }

    private fun requestStartupUnlock() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            requestBiometricOrDeviceCredentialUnlock()
        } else {
            requestLegacyDeviceCredentialUnlock()
        }
    }

    private fun requestBiometricOrDeviceCredentialUnlock() {
        if (!isDeviceSecure()) {
            showAppContent(
                protectedDeviceLockAvailable = false,
                showReducedProtectionWarning = true,
            )
            return
        }

        val authenticators = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        val biometricManager = BiometricManager.from(this)
        if (biometricManager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            requestLegacyDeviceCredentialUnlock()
            return
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(appLockTitle())
            .setSubtitle(appLockSubtitle())
            .setAllowedAuthenticators(authenticators)
            .build()
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    showAppContent(protectedDeviceLockAvailable = true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!contentShown) finish()
                }
            },
        )
        prompt.authenticate(promptInfo)
    }

    private fun requestLegacyDeviceCredentialUnlock() {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!keyguardManager.isDeviceSecure) {
            showAppContent(
                protectedDeviceLockAvailable = false,
                showReducedProtectionWarning = true,
            )
            return
        }
        val intent = keyguardManager.createConfirmDeviceCredentialIntent(
            appLockTitle(),
            appLockSubtitle(),
        )
        if (intent == null) {
            Toast.makeText(this, appLockUnavailableMessage(), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        deviceCredentialLauncher.launch(intent)
    }

    private fun showAppContent(
        protectedDeviceLockAvailable: Boolean,
        showReducedProtectionWarning: Boolean = false,
    ) {
        if (contentShown) return
        contentShown = true
        protectedDeviceContentShown = protectedDeviceLockAvailable
        alerts.foreground.value = protectedDeviceLockAvailable && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        setContent {
            App(protectedDeviceLockAvailable = protectedDeviceLockAvailable)
        }
        requestNotificationPermissionIfNeeded()
        ChatSyncScheduler.schedule(this)
        if (showReducedProtectionWarning) {
            window.decorView.post {
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this)
                        .setTitle(reducedProtectionTitle())
                        .setMessage(reducedProtectionMessage())
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private fun isDeviceSecure(): Boolean {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return keyguardManager.isDeviceSecure
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun appLockTitle(): String = getString(R.string.app_lock_title)

    private fun appLockSubtitle(): String = getString(R.string.app_lock_subtitle)

    private fun appLockUnavailableMessage(): String = getString(R.string.app_lock_unavailable_message)

    private fun reducedProtectionTitle(): String = getString(R.string.reduced_protection_title)

    private fun reducedProtectionMessage(): String = getString(R.string.reduced_protection_message)
}
