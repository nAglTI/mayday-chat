package org.debs.kalog.feature.chat.presentation.media

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID

internal class AndroidRtc(private val context: Context, private val permission: suspend (Int) -> Unit,
                          private val screenGrant: suspend () -> Intent?): NativeRtc {
    companion object {
        @Volatile private var initialized = false
        @Synchronized private fun initialize(context: Context) {
            if (initialized) return
            System.loadLibrary("mayday_frames")
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false).setInjectableLogger({ _, _, _ -> },Logging.Severity.LS_NONE).createInitializationOptions())
            initialized = true
        }
    }
    init { initialize(context) }
    val egl = EglBase.create()
    override val microphonePreferenceKey = "media.android.audio.input"
    override val outputPreferenceKey = "media.android.audio.output"
    val talkInput = AndroidTalkInput(context)
    override val microphone = LocalMicrophone(talkInput)
    private val outgoing = AndroidRoomMicrophoneFrames()
    @Volatile private var echoCancellationOnSend = false
    @Volatile override var noiseSuppressionOnSend = false
        private set

    fun publishingMicrophone(route: FrameRoute, enabled: Boolean) {
        val active = enabled && microphone.capturingForRoom
        if (active && tracks[0] == null) {
            val source = factory.createAudioSource(MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", echoCancellationOnSend.toString()))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", noiseSuppressionOnSend.toString()))
                if (microphone.filters.noise == NoiseMode.AI) {
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
                }
            })
            val track = try { factory.createAudioTrack(UUID.randomUUID().toString(), source) }
            catch (e: Throwable) { source.dispose(); throw e }
            sources[0] = source
            tracks[0] = track
        }
        outgoing.publish(route, active)
    }

    private val adm = JavaAudioDeviceModule.builder(context)
        .setInputSampleRate(microphoneRate).setUseStereoInput(false)
        .setUseHardwareAcousticEchoCanceler(false).setUseHardwareNoiseSuppressor(false)
        .setAudioBufferCallback { buffer, encoding, channels, rate, _, _ -> outgoing.supply(buffer, encoding, channels, rate, microphone.talk::permitsAudio) }
        .createAudioDeviceModule().apply { setAudioRecordEnabled(false) }
    val factory: PeerConnectionFactory = PeerConnectionFactory.builder().setAudioDeviceModule(adm)
        .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext,false,false))
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext)).createPeerConnectionFactory()
    private val manager = context.getSystemService(AudioManager::class.java)
    private val camera: CameraEnumerator = if (Camera2Enumerator.isSupported(context)) Camera2Enumerator(context) else Camera1Enumerator(true)
    private val owner = RoomCaptureOwner(context.applicationContext)
    private val tracks = arrayOfNulls<MediaStreamTrack>(3)
    private val sources = arrayOfNulls<MediaSource>(3)
    private val capture = arrayOfNulls<VideoCapturer>(3)
    private val textures = arrayOfNulls<SurfaceTextureHelper>(3)
    private val previews = arrayOfNulls<AndroidVideo>(3)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var closing = false
    override var onCaptureEnded: (Int) -> Unit = {}
    private val audio = RoomAudio(context) { allowed ->
        adm.setSpeakerMute(!allowed)
        if (!allowed && !closing) onCaptureEnded(0)
    }
    init { handler.post { if (!closing) audio.activate() } }
    private var inputs = emptyList<Pair<AudioDeviceInfo, String>>()
    private var cameras = emptyList<String>()

    private fun cameraName(id: String): String {
        val facing = if (camera is Camera2Enumerator) {
            try {
                context.getSystemService(CameraManager::class.java).getCameraCharacteristics(id)[CameraCharacteristics.LENS_FACING]
            } catch (_: CameraAccessException) { null }
            catch (_: IllegalArgumentException) { null }
            catch (_: SecurityException) { null }
        } else when {
            camera.isFrontFacing(id) -> CameraCharacteristics.LENS_FACING_FRONT
            camera.isBackFacing(id) -> CameraCharacteristics.LENS_FACING_BACK
            else -> null
        }
        return when (facing) {
            CameraCharacteristics.LENS_FACING_FRONT -> chatLocalized("Front camera", "Передняя камера")
            CameraCharacteristics.LENS_FACING_BACK -> chatLocalized("Rear camera", "Задняя камера")
            CameraCharacteristics.LENS_FACING_EXTERNAL -> chatLocalized("External camera", "Внешняя камера")
            else -> chatLocalized("Camera", "Камера")
        }
    }

    override fun devices(): List<List<RoomDevice>> {
        val allInputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        inputs = allInputs.mapNotNull { device -> device.microphoneName()?.let { device to it } }
        cameras = camera.deviceNames.toList()
        val microphones = listOf(RoomDevice("", chatLocalized("System default", "Системное устройство"))) +
            inputs.map { (device, name) -> device.roomDevice(allInputs, name) }
        val cameraDevices = cameras.map { RoomDevice(it, cameraName(it)) }
        val groups = cameraDevices.groupBy { it.name }
        val named = cameraDevices.map { device ->
            val group = groups.getValue(device.name)
            if (group.size == 1) device else device.copy(name = "${device.name} ${group.indexOf(device) + 1}")
        }
        return listOf(microphones, named, audio.outputs())
    }
    override suspend fun output(index: Int) { withContext(Dispatchers.Main.immediate) { audio.select(index) } }
    override fun screens() = emptyList<CaptureChoice>()

    private suspend fun activateMicrophone() {
        withContext(Dispatchers.Main.immediate) { owner.enable(0); check(audio.activate()) }
    }

    private fun microphoneInput(index: Int): () -> MicrophoneInput {
        val device = if (index == 0) null else inputs.getOrNull(index - 1)?.first ?: throw NoSuchElementException()
        val filters = microphone.filters
        return {
            AndroidMicrophone(device, filters).also {
                echoCancellationOnSend = filters.echoCancellation && !it.echoCancelled
                noiseSuppressionOnSend = filters.noise == NoiseMode.SIMPLE && !it.noiseSuppressed
            }
        }
    }

    override suspend fun startMicrophoneCheck(input: Int, output: Int) {
        try {
            activateMicrophone()
            val device = audio.outputDevice(output)
            microphone.start(microphoneInput(input), { AndroidMicrophonePlayback(device) }, null) { onCaptureEnded(0) }
        } catch (e: Throwable) { stop(0); throw e }
    }

    private var grant: Intent? = null
    override suspend fun authorize(slot: Int) {
        if (slot == 2) grant = requireNotNull(screenGrant()) else permission(slot)
    }
    override fun clearAuthorization() { grant = null }
    override suspend fun start(slot: Int, device: Int, source: CaptureChoice?, previewEnabled: Boolean) {
        try {
            if (slot == 0) {
                activateMicrophone()
                microphone.start(microphoneInput(device), null, outgoing::offer) { onCaptureEnded(0) }
                return
            }
            withContext(Dispatchers.Main.immediate) { owner.enable(slot) }
            val cap = if (slot == 2) {
                ScreenCapturerAndroid(requireNotNull(grant),object : MediaProjection.Callback() {
                    override fun onStop() { if (capture[slot] != null && !closing) onCaptureEnded(slot) }
                })
            } else requireNotNull(camera.createCapturer(cameras[device],object : CameraVideoCapturer.CameraEventsHandler {
                override fun onCameraError(error: String) { if (!closing) onCaptureEnded(slot) }
                override fun onCameraDisconnected() { if (!closing) onCaptureEnded(slot) }
                override fun onCameraFreezed(error: String) { if (!closing) onCaptureEnded(slot) }
                override fun onCameraOpening(name: String) {}
                override fun onFirstFrameAvailable() {}
                override fun onCameraClosed() {}
            }))
            capture[slot] = cap
            val src = factory.createVideoSource(slot == 2)
            sources[slot] = src
            val texture = requireNotNull(SurfaceTextureHelper.create("Mayday capture $slot",egl.eglBaseContext))
            textures[slot] = texture
            cap.initialize(texture,context.applicationContext,src.capturerObserver)
            val display = context.resources.displayMetrics
            val scale = minOf(1f,1920f / maxOf(display.widthPixels,display.heightPixels))
            cap.startCapture(if (slot == 2) (display.widthPixels*scale).toInt().coerceAtLeast(2) else 1280,
                if (slot == 2) (display.heightPixels*scale).toInt().coerceAtLeast(2) else 720, if (slot == 2) 24 else 30)
            val track = factory.createVideoTrack(UUID.randomUUID().toString(),src)
            tracks[slot] = track
            previews[slot] = AndroidVideo(track,egl.eglBaseContext)
        } catch (e: Throwable) { stop(slot); throw e }
    }

    override fun stop(slot: Int) {
        if (slot == 0) {
            outgoing.clear()
            microphone.close()
            echoCancellationOnSend = false
            noiseSuppressionOnSend = false
        }
        tracks[slot]?.setEnabled(false)
        previews[slot]?.close(); previews[slot] = null
        val cap = capture[slot]
        capture[slot] = null
        if (cap != null) { try { cap.stopCapture() } finally { cap.dispose() } }
        tracks[slot]?.dispose(); tracks[slot] = null
        sources[slot]?.dispose(); sources[slot] = null
        textures[slot]?.dispose(); textures[slot] = null
        owner.disable(slot)
    }
    fun track(slot: Int) = tracks[slot]
    override fun capturing(slot: Int) = if (slot == 0) microphone.capturingForRoom else tracks[slot] != null
    override fun preview(slot: Int) = previews[slot]
    override fun peer(route: FrameRoute, stun: String?) = AndroidPeer(this,route,stun)
    override fun close() {
        closing = true
        clearAuthorization()
        (0..2).forEach(::stop)
        owner.close()
        talkInput.close()
        handler.post { audio.close() }
        factory.dispose(); adm.release(); egl.release()
    }
}
