package org.debs.kalog

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.Network
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.sync.ChatNotificationPresenter
import org.koin.core.context.GlobalContext
import org.debs.kalog.di.initKoin
import org.debs.kalog.sync.ChatNotificationChannels
import org.koin.android.ext.koin.androidContext

class KalogApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ChatNotificationChannels.ensureCreated(this)
        configureSharedPlatform(
            (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
        initKoin {
            androidContext(this@KalogApplication)
        }
        val alerts = GlobalContext.get().get<ChatAlerts>()
        alerts.install(android = true, show = ChatNotificationPresenter(this)::show)
        val network = getSystemService(ConnectivityManager::class.java)
        alerts.networkRevision.value = null
        network.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var active: Network? = null
            private var revision = 0L

            override fun onAvailable(current: Network) {
                if (active == current) return
                active = current
                alerts.networkRevision.value = ++revision
            }

            override fun onLost(current: Network) {
                if (active != current) return
                active = null
                alerts.networkRevision.value = null
            }
        })
    }
}
