package org.debs.kalog.core.network.config

val mediaRoomsEnabled: Boolean get() = NetworkBuildKonfig.MEDIA_ROOMS_ENABLED

internal fun configuredNetworkEnvironment(): NetworkEnvironment {
    return NetworkEnvironment.Default.copy(
        baseUrl = NetworkBuildKonfig.NETWORK_BASE_URL,
    )
}
