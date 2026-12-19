package org.debs.kalog.feature.chat.presentation.media

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
internal data class CallUi(
    val available: Boolean = false,
    val status: String = "",
    val notice: String = "",
    val ready: Boolean = false,
    val connected: Boolean = false,
    val mediaUnavailable: Boolean = false,
    val ended: Boolean = false,
    val mic: Boolean = false,
    val playback: Boolean = true,
    val camera: Boolean = false,
    val screen: Boolean = false,
    val micAllowed: Boolean = false,
    val cameraAllowed: Boolean = false,
    val screenAllowed: Boolean = false,
    val pair: Boolean = false,
    val consent: DirectChoice? = null,
    val pendingConsent: DirectChoice? = null,
    val trust: ContactChoice? = null,
    val fingerprint: String = "",
    val self: String = "",
    val canRekey: Boolean = false,
    val warning: Boolean = false,
    val tiles: List<CallTile> = emptyList(),
    val devices: List<List<String>> = emptyList(),
    @Transient val deviceChoices: List<List<RoomDevice>> = emptyList(),
    @Transient val outputNotice: String = "",
    @Transient val microphoneNotice: String = "",
    @Transient val checkingMicrophone: Boolean = false,
    @Transient val microphoneFilters: MicrophoneFilters? = null,
    @Transient val rawMicrophoneCheck: Boolean = false,
    val selectedDevices: List<Int> = emptyList(),
    val stats: List<String> = emptyList(),
)

@Serializable
internal data class CallTile(
    val id: String,
    val name: String,
    val kind: String,
    val own: Boolean,
    val watch: Boolean,
    val focus: Boolean,
    val voiceLevel: Float,
    val user: String,
)

@Serializable
internal data class DirectChoice(val peer: String, val revision: Long, val round: Long, val name: String)

@Serializable
internal data class ContactChoice(val user: String, val name: String, val fingerprint: String, val revision: Long)
