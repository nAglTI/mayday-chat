package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.debs.kalog.core.crypto.EncryptionService
import org.debs.kalog.core.preferences.KeyValueStorage
import org.debs.kalog.core.preferences.SecureKeyValueStorage
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.media.*
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.data.remote.api.ChatApiService
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException
import org.debs.kalog.feature.chat.localization.ChatLanguage
import org.debs.kalog.feature.chat.localization.currentChatLanguage
import org.koin.compose.koinInject
import androidx.compose.ui.unit.IntSize
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class RoomSession(private val controller: NativeRoomCall, private val rtc: NativeRtc,
                           private val preferences: KeyValueStorage, private val ru: Boolean,
                           private val volumes: ParticipantVolumes, private val alerts: RoomAlerts) {
    val ui = MutableStateFlow(CallUi())
    val attendees = MutableStateFlow(emptyList<VoiceAttendee>())
    val videos = MutableStateFlow(emptyMap<String,RoomVideo>())
    val screenChoices = MutableStateFlow<CaptureSelection?>(null)
    val canChooseSource get() = rtc.hasSourceList
    val microphoneLevel get() = rtc.microphone.level
    val talk get() = rtc.microphone.talk
    private val talkPreference get() = rtc.microphonePreferenceKey + ".pushToTalk"
    private val noisePreference get() = rtc.microphonePreferenceKey + ".noiseMode"
    private val echoPreference get() = rtc.microphonePreferenceKey + ".echoCancellation"
    val expand = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reconnect = CompletableDeferred<Unit>()
    private val frames = RoomFrames()
    private val transport = RoomTransport(rtc,frames,controller,volumes)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serial = Mutex()
    private val closed = AtomicBoolean()
    private var state = JsonObject(emptyMap())
    private var installed = -1L
    private var notice = ""
    private var devices = emptyList<List<RoomDevice>>()
    private var deviceNames = emptyList<List<String>>()
    private val deviceIds = arrayOfNulls<String>(3)
    private var preferredOutput: String? = null
    private var outputNotice = ""
    private var microphoneNotice = ""
    @Volatile private var microphoneCheck: CompletableDeferred<Unit>? = null
    private var ownScreen: String? = null
    private val selected = mutableSetOf<String>()
    private var focusId: String? = null
    private val preview = booleanArrayOf(false,true,true)
    private var consentChoice: DirectChoice? = null
    private data class AudioSample(val stat: String, val energy: Double, val duration: Double)
    private val audioSamples = mutableMapOf<String, AudioSample>()
    private data class VoiceSample(val level: Float, val time: Long)
    private val lastVoice = mutableMapOf<String, VoiceSample>()
    private var metrics = emptyList<String>()
    @Volatile var diagnosticsVisible = false
    private var lastHealth = 0L
    private var lastRejected = 0L
    private var warning = false
    private var operation = false
    private var waitingForRelaySince: Long? = null

    private fun tr(en: String, russian: String) = if (ru) russian else en

    fun start() {
        controller.onMediaInvalidated = frames::invalidate
        rtc.onCaptureEnded = { slot ->
            val generation = rtc.microphone.generation
            action {
                if (slot == 0) {
                    if (generation != rtc.microphone.generation) return@action
                    microphoneNotice = tr("Microphone disconnected.", "Связь с микрофоном прервалась.")
                    val check = microphoneCheck
                    if (check != null) { check.complete(Unit); return@action }
                }
                transport.detach(slot)
                rtc.stop(slot)
                if (slot == 2) ownScreen = null
                refreshMedia()
            }
        }
        scope.launch {
            try {
                try { talk.restore(preferences.getStringOrNull(talkPreference)) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { talk.configure(TalkMode(true, 0, false)) }
                volumes.restore()
                controller.request("open",buildJsonObject {})
                serial.withLock {
                    if (!closed.get() && deviceIds[0] == null) {
                        try { deviceIds[0] = preferences.getStringOrNull(rtc.microphonePreferenceKey) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            microphoneNotice = tr("Could not read the microphone preference.", "Не удалось прочитать выбор микрофона.")
                        }
                    }
                    try {
                        val saved = preferences.getStringOrNull(noisePreference)
                        val mode = NoiseMode.entries.firstOrNull { it.name == saved }
                            ?: if (preferences.getBoolean(rtc.microphonePreferenceKey + ".noiseSuppression", true))
                                NoiseMode.SIMPLE else NoiseMode.OFF
                        rtc.microphone.filters = MicrophoneFilters(mode, preferences.getBoolean(echoPreference, true))
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        microphoneNotice = tr("Could not read microphone settings.", "Не удалось прочитать настройки микрофона.")
                    }
                    val key = rtc.outputPreferenceKey
                    if (!closed.get() && key != null && deviceIds[2] == null) {
                        try {
                            preferredOutput = preferences.getStringOrNull(key)
                            if (preferredOutput != null) refreshDevices()
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            outputNotice = tr("Could not restore the audio output.", "Не удалось восстановить выбор устройства вывода.")
                        }
                    }
                }
                var failures = 0L
                while (isActive) {
                    try {
                        val at = System.nanoTime()
                        val wall = System.currentTimeMillis()
                        val retrySoon = transport.retryingRelay && !ui.value.mediaUnavailable
                        val next = controller.request("poll",buildJsonObject { put("drain",true); put("wait",ui.value.ready && !retrySoon) })
                        serial.withLock { apply(next,at,wall) }
                        failures = 0
                        if (transport.retryingRelay) delay(2000)
                        else if (!next.on("ready")) delay(if (next.rows("trust").isEmpty()) 400 else 1200)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (e !is IOException && e !is TimeoutCancellationException &&
                            !(e is MediaHttpException && (e.status in listOf(208,401,409,425,429) || e.status >= 500))) throw e
                        if (failures == 0L) failures = System.nanoTime()
                        if (System.nanoTime() - failures > 60_000_000_000L) throw e
                        frames.pause()
                        controller.interruptDirect()
                        serial.withLock {
                            notice = tr("Reconnecting…","Восстанавливаем соединение…")
                            render()
                        }
                        delay(if (e is MediaHttpException && e.status == 409) 350 else 1250)
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val status = (e as? MediaHttpException)?.status
                val message = when {
                    status == 410 -> tr("The room session expired or moved to another device.","Сессия комнаты истекла или перешла на другое устройство.")
                    status == 403 -> tr("Room access was denied.","Сервер отклонил доступ к комнате.")
                    status == 404 -> tr("The room is unavailable.","Комната недоступна на сервере.")
                    status == 401 -> tr("Could not verify the session.","Не удалось подтвердить сессию.")
                    e is IOException || e is TimeoutCancellationException -> tr("Lost contact with the server.","Нет связи с сервером.")
                    controller.joinStep == RoomJoinStep.ADMISSION -> tr("Could not join this room.","Не удалось получить допуск в комнату.")
                    controller.joinStep == RoomJoinStep.CHAT_KEYS -> tr("Could not verify this chat’s keys.","Не удалось подтвердить ключи чата.")
                    controller.joinStep == RoomJoinStep.GROUP_KEYS || e is MediaResyncRequired ->
                        tr("Could not establish call keys.","Не удалось согласовать ключи разговора.")
                    else -> tr("Lost the room connection.","Связь с комнатой прервана.")
                }
                end(message)
                if (e is MediaResyncRequired) reconnect.complete(Unit)
            }
        }
        scope.launch {
            while (isActive) {
                delay(250)
                if (!frames.active()) controller.interruptDirect()
            }
        }
        scope.launch {
            volumes.levels.collect {
                serial.withLock { if (!closed.get()) transport.refreshVolumes(state) }
            }
        }
        scope.launch {
            while (isActive) {
                delay(180)
                serial.withLock {
                    if (closed.get() || state.isEmpty()) return@withLock
                    if (state.on("direct") && transport.directFailed()) ui.value.consent?.let { revoke(it) }
                    val diagnostics = System.nanoTime() - lastHealth >= 2_000_000_000L
                    val monitorVoice = lastVoice.isNotEmpty() || state.on("direct") ||
                        state.rows("tracks").any { it.str("kind") == "audio" }
                    if (monitorVoice || diagnostics) {
                        health(diagnostics)
                        render()
                    }
                }
            }
        }
    }

    private suspend fun apply(next: JsonObject, at: Long, wall: Long) {
        if (closed.get() || next.num("generation") < state.num("generation") ||
            next.num("revision") < state.num("revision") || next.num("version") < state.num("version")) return
        if (next.num("generation") != state.num("generation") || next.num("revision") != state.num("revision") ||
            next.on("direct") != state.on("direct") || !next.on("ready")) {
            audioSamples.clear()
            lastVoice.clear()
        }
        state = next
        notice = ""
        if (!frames.active()) controller.interruptDirect()
        if (next.on("ready")) {
            if (installed != next.num("revision")) {
                controller.installFrameKeys(frames,next.num("generation"),next.num("revision"))
                installed = next.num("revision")
            }
            frames.renew(next.num("generation"),installed,at,wall)
        } else frames.invalidate(next.num("generation"),next.num("revision"))
        if (frames.active() && next.on("ready")) alerts.update(next)
        if (!frames.active()) screenChoices.value = null
        if (!frames.active() || !controller.canRequestDirect || pair() != consentChoice) consentChoice = null
        refreshMedia()
    }

    private fun pair(): DirectChoice? {
        if (!state.on("pair")) return null
        val peer = state.str("peer")
        val name = state.rows("members").firstOrNull { it.str("session") == peer }?.str("name") ?: return null
        return DirectChoice(peer,state.num("revision"),state.num("round"),name)
    }

    private fun screenId(id: String, screen: String) = "$id/screen/$screen"
    private fun visibleScreen(member: JsonObject): String =
        if (member.str("session") == state.str("session")) ownScreen?.takeIf { preview[2] }.orEmpty()
        else member.str("screen")

    private fun watchMap(): Map<String,String> {
        val members = state.rows("members")
        if (focusId != null && members.none {
            val id = it.str("session")
            focusId == id || focusId == screenId(id,visibleScreen(it))
        }) focusId = null
        return members.mapNotNull { m ->
            val id = m.str("session")
            val screen = m.str("screen")
            val key = screenId(id,screen)
            if (id != state.str("session") && screen.isNotEmpty() && key in selected && (focusId == null || focusId == key))
                id to screen else null
        }.toMap()
    }

    private fun deviceIndex(slot: Int): Int {
        val id = deviceIds[slot] ?: return 0
        return devices.getOrNull(slot).orEmpty().indexOfFirst { it.id == id }
    }

    private suspend fun changeOutput(index: Int) {
        val device = devices[2][index]
        if (device.id == (deviceIds[2] ?: "") && rtc.outputPreferenceKey != null) return
        transport.pauseOutput()
        try {
            rtc.output(index)
            deviceIds[2] = device.id
        } finally {
            transport.refreshBindings(state)
        }
    }

    private suspend fun refreshDevices() {
        devices = rtc.devices()
        deviceNames = devices.map { choices -> choices.map(RoomDevice::name) }
        if (rtc.outputPreferenceKey == null) return
        val outputs = devices.getOrNull(2).orEmpty()
        if (outputs.isEmpty()) return
        val index = outputs.indexOfFirst { it.id == preferredOutput }.coerceAtLeast(0)
        if (outputs[index].id == (deviceIds[2] ?: "")) return
        try {
            changeOutput(index)
            outputNotice = ""
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            outputNotice = tr("Could not switch audio output.", "Не удалось переключить устройство вывода.")
        }
    }

    private suspend fun chooseOutput(index: Int) {
        try {
            changeOutput(index)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            outputNotice = tr("Could not switch audio output.", "Не удалось переключить устройство вывода.")
            return
        }
        outputNotice = ""
        val key = rtc.outputPreferenceKey ?: return
        val id = devices[2][index].id
        deviceIds[2] = id
        preferredOutput = id.ifEmpty { null }
        try {
            if (id.isEmpty()) preferences.remove(key) else preferences.putString(key, id)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            outputNotice = tr("Output changed for this call. Could not save the choice.",
                "Устройство выбрано для этого звонка. Не удалось сохранить выбор.")
        }
    }

    private suspend fun refreshMedia() {
        frames.watches = watchMap()
        try {
            transport.update(state,ownScreen,::render)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val choice = pair()
            if (choice == null || !state.on("direct") || !frames.active() || e is MediaHttpException) throw e
            revoke(choice)
        }
        render()
    }

    private suspend fun health(diagnostics: Boolean = true) {
        val now = System.nanoTime()
        if (diagnostics) {
            lastHealth = now
            warning = frames.rejected - lastRejected >= 8
            lastRejected = frames.rejected
        }
        if (!frames.active()) {
            lastVoice.clear()
            audioSamples.clear()
            metrics = emptyList()
            return
        }
        val stats = try { withTimeoutOrNull(450) { transport.reports() }.orEmpty() }
        catch (e: Exception) { currentCoroutineContext().ensureActive(); emptyList() }
        val sources = mutableSetOf<String>()
        for (stat in stats) {
            if ((stat["kind"] ?: stat["mediaType"]) != "audio") continue
            if (stat["type"] != "inbound-rtp") continue
            val source = stat["maydaySession"] as? String ?: continue
            sources += source
            val energy = (stat["totalAudioEnergy"] as? Number)?.toDouble()
            val duration = (stat["totalSamplesDuration"] as? Number)?.toDouble()
            val level = (stat["audioLevel"] as? Number)?.toDouble() ?: 0.0
            var meanSquare = 0.0
            if (energy != null && duration != null) {
                val sample = AudioSample(stat["statId"].toString(), energy, duration)
                val previous = audioSamples.put(source, sample)
                if (previous != null && previous.stat == sample.stat && duration >= previous.duration && energy >= previous.energy) {
                    if (duration == previous.duration) continue
                    meanSquare = (energy - previous.energy) / (duration - previous.duration)
                }
            }
            val intensity = voiceIntensity(maxOf(level, kotlin.math.sqrt(meanSquare)))
            if (intensity > 0f) lastVoice[source] = VoiceSample(intensity, now) else lastVoice.remove(source)
        }
        audioSamples.keys.retainAll(sources)
        lastVoice.entries.removeAll { (source, sample) -> source !in sources || now - sample.time >= 420_000_000L }
        if (!diagnostics || !diagnosticsVisible) return
        fun sum(field: String) = stats.mapNotNull { (it[field] as? Number)?.toLong() }.takeIf { it.isNotEmpty() }?.sum()?.toString() ?: "—"
        val rtt = stats.firstNotNullOfOrNull { (it["currentRoundTripTime"] as? Number)?.toDouble() }
        metrics = listOf(rtt?.let { "${(it * 1000).toInt()} ms" } ?: "—",sum("framesRendered"),sum("freezeCount"),sum("synthesizedSamplesEvents"))
    }

    private fun render() {
        if (closed.get()) return
        val session = state.str("session")
        val people = state.rows("members")
        val active = state.on("ready") && frames.active()
        if (!operation) alerts.local(rtc.capturing(1), rtc.capturing(2))
        fun voiceLevel(id: String) = if (id != session && active) lastVoice[id]?.level ?: 0f else 0f
        attendees.value = people.map { VoiceAttendee(it.str("user"),it.str("name"),voiceLevel(it.str("session")),it.str("screen").isNotEmpty()) }
        val participants = mutableListOf<CallTile>()
        val screens = mutableListOf<CallTile>()
        val feeds = mutableMapOf<String,RoomVideo>()
        for (m in people) {
            val id = m.str("session")
            val user = m.str("user")
            val name = m.str("name")
            val own = id == session
            val level = voiceLevel(id)
            val camera = if (own) rtc.preview(1).takeIf { preview[1] } else transport.remoteVideo[MediaSource(id,1)].takeIf { active }
            val kind = if (camera == null) "voice" else "camera"
            participants += CallTile(id,name,kind,own,true,focusId == id,level,user)
            if (camera != null) feeds[id] = camera

            val screen = visibleScreen(m)
            if (screen.isEmpty()) continue
            val key = screenId(id,screen)
            val watching = own || key in selected
            screens += CallTile(key,name,"screen",own,watching,focusId == key,level,user)
            val video = when {
                own -> rtc.preview(2)
                active && watching -> transport.remoteVideo[MediaSource(id,2,screen)]
                else -> null
            }
            if (video != null) feeds[key] = video
        }
        selected.retainAll(screens.filterNot { it.own }.map { it.id }.toSet())
        val tiles = screens + participants
        videos.value = feeds
        val states = transport.states()
        val trust = state.rows("trust").firstOrNull()?.let { ContactChoice(it.str("user"),it.str("name"),it.str("fingerprint"),state.num("revision")) }
        val connected = active && transport.connected(state,ownScreen,states)
        val now = System.nanoTime()
        if (connected || state.on("direct") || people.size < 2) waitingForRelaySince = null
        else if (active && waitingForRelaySince == null) waitingForRelaySince = now
        val unavailable = active && waitingForRelaySince?.let { now - it >= 30_000_000_000L } == true
        val label = when {
            trust != null -> tr("Participant’s chat key changed","Ключ участника изменился")
            !active -> tr("Establishing call keys…","Согласование ключей разговора…")
            unavailable -> tr("Could not connect to the media server", "Не удалось подключиться к медиасерверу")
            transport.retryingRelay -> tr("Reconnecting media…","Восстанавливаем медиасвязь…")
            !connected -> tr("Connecting media…","Подключаем медиасвязь…")
            states.first.isEmpty() && states.second.isEmpty() -> tr("In the room","Вы в комнате")
            state.on("direct") -> tr("Connected directly","Прямое соединение")
            else -> tr("Connected via the server","Соединение через сервер")
        }
        ui.value = CallUi(available = true, status = label, notice = notice.ifEmpty { microphoneNotice.ifEmpty { outputNotice } }, ready = active, connected = connected, mediaUnavailable = unavailable,
            mic = rtc.capturing(0), camera = rtc.capturing(1), screen = rtc.capturing(2), playback = transport.playbackEnabled,
            micAllowed = !operation && microphoneCheck == null && (active || rtc.capturing(0)), cameraAllowed = !operation && (active || rtc.capturing(1)),
            screenAllowed = !operation && (active || rtc.capturing(2)), pair = state.on("pair") && controller.canRequestDirect,
            consent = pair()?.takeIf { controller.directConsent(it.peer,it.revision,it.round) != null },
            pendingConsent = consentChoice, trust = trust, fingerprint = state.str("selfFingerprint"),
            self = people.firstOrNull { it.str("session") == session }?.str("user").orEmpty(), canRekey = active,
            warning = active && warning, tiles = tiles, devices = deviceNames, deviceChoices = devices,
            outputNotice = outputNotice, microphoneNotice = microphoneNotice, checkingMicrophone = microphoneCheck != null,
            microphoneFilters = rtc.microphone.filters.takeIf { state.isNotEmpty() },
            rawMicrophoneCheck = microphoneCheck != null && rtc.microphone.monitoring && rtc.noiseSuppressionOnSend,
            selectedDevices = deviceIds.indices.map(::deviceIndex), stats = if (diagnosticsVisible) listOf(states.first.ifEmpty { "—" }, states.second.ifEmpty { "—" },
                if (active) installed.toString() else "—", frames.accepted.toString(), frames.rejected.toString()) + metrics else emptyList())
    }

    fun withdraw(choice: DirectChoice) {
        val grant = controller.directConsent(choice.peer,choice.revision,choice.round) ?: return
        grant.lifetime.cancel()
        action { revoke(choice) }
    }

    private suspend fun revoke(choice: DirectChoice) {
        controller.directConsent(choice.peer,choice.revision,choice.round)?.lifetime?.cancel()
        try { controller.request("consent",buildJsonObject {
            put("peer",choice.peer); put("revision",choice.revision); put("round",choice.round); put("allow",false)
        }) } catch (e: CancellationException) { throw e } catch (_: Exception) {
            notice = tr("Withdrawing P2P consent…","Отзываем согласие на P2P…")
        }
    }

    private fun action(block: suspend () -> Unit) {
        if (closed.get()) return
        scope.launch { serial.withLock {
            if (closed.get()) return@withLock
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (e is Error && e.javaClass != Error::class.java) throw e
                notice = tr("Action unavailable. Please try again.","Не удалось выполнить действие. Повторите ещё раз.")
            }
            render()
        } }
    }

    fun setTalkMode(mode: TalkMode) {
        if (closed.get()) return
        talk.configure(mode)
        action {
            try { preferences.putString(talkPreference, talk.mode.value.encode()) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { microphoneNotice = tr("Could not save talk mode.", "Не удалось сохранить режим микрофона.") }
        }
    }

    fun setNoiseMode(mode: NoiseMode) = changeFilters { it.copy(noise = mode) }

    fun setEchoCancellation(enabled: Boolean) = changeFilters { it.copy(echoCancellation = enabled) }

    private fun changeFilters(change: (MicrophoneFilters) -> MicrophoneFilters) = action {
        val before = rtc.microphone.filters
        val next = change(before)
        if (state.isEmpty() || before == next) return@action
        rtc.microphone.filters = next
        microphoneNotice = ""
        try {
            if (next.noise != before.noise) preferences.putString(noisePreference, next.noise.name)
            if (next.echoCancellation != before.echoCancellation) preferences.putBoolean(echoPreference, next.echoCancellation)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            microphoneNotice = tr("Could not save microphone settings.", "Не удалось сохранить настройки микрофона.")
        }

        val check = microphoneCheck
        if (check != null) {
            if (rtc.microphone.monitoring && !check.isCompleted) {
                rtc.stop(0)
                if (closed.get() || check.isCompleted) return@action
                try { rtc.startMicrophoneCheck(deviceIndex(0), deviceIndex(2)) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { microphoneNotice = microphoneError(e); check.complete(Unit) }
            }
        } else if (rtc.capturing(0)) {
            restartCapture(0, deviceIndex(0))
            refreshMedia()
        }
    }

    private suspend fun restartCapture(slot: Int, index: Int) {
        transport.detach(slot)
        rtc.stop(slot)
        if (!frames.active()) return
        try { rtc.start(slot, index, null, preview[slot]) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (slot != 0) throw e
            microphoneNotice = microphoneError(e)
        }
    }

    fun focus(id: String) = command("focus",buildJsonObject { put("id",id) })
    fun toggleWatch(tile: CallTile) = command("watch",buildJsonObject { put("id",tile.id); put("watch",!tile.watch) })
    fun cancelPicker() { screenChoices.value = null }

    fun changeScreen() = action {
        if (canChooseSource && frames.active() && !operation && rtc.capturing(2)) {
            screenChoices.value = CaptureSelection(ownScreen, rtc.screens())
        }
    }

    suspend fun sourceThumbnail(choice: CaptureChoice, size: IntSize) =
        if (!closed.get() && choice in screenChoices.value?.sources.orEmpty()) rtc.sourceThumbnail(choice, size) else null

    fun refreshScreens() = action {
        val picker = screenChoices.value ?: return@action
        screenChoices.compareAndSet(picker, picker.copy(sources = rtc.screens()))
    }

    fun selectScreen(choice: CaptureChoice) {
        val picker = screenChoices.value ?: return
        if (choice in picker.sources && screenChoices.compareAndSet(picker, null)) {
            toggle(2, choice, picker.previousShare)
        }
    }

    private fun toggle(slot: Int, pick: CaptureChoice? = null, previousShare: String? = null) = action {
        if (operation || (slot == 0 && microphoneCheck != null) || (pick != null && ownScreen != previousShare)) return@action
        if (slot == 0) microphoneNotice = ""
        if (rtc.capturing(slot) && pick == null) {
            if (slot == 2) ownScreen = null
            transport.detach(slot)
            rtc.stop(slot)
            refreshMedia()
            return@action
        }
        if (!frames.active()) return@action
        if (slot == 2 && pick == null && canChooseSource) {
            screenChoices.value = CaptureSelection(null, rtc.screens())
            return@action
        }
        val gen = state.num("generation")
        operation = true
        scope.launch {
            try {
                rtc.authorize(slot)
                serial.withLock {
                    if (closed.get() || !frames.active() || gen != state.num("generation")) return@withLock
                    if (pick != null) {
                        if (ownScreen != previousShare) return@withLock
                        val currentSources = rtc.screens()
                        if (pick !in currentSources) {
                            screenChoices.value = CaptureSelection(ownScreen, currentSources)
                            return@withLock
                        }
                        if (rtc.capturing(2)) {
                            ownScreen = null
                            transport.detach(2)
                            rtc.stop(2)
                            refreshMedia()
                        }
                    }
                    if (!frames.active()) return@withLock
                    if (slot != 2) refreshDevices()
                    val device = if (slot == 2) 0 else deviceIndex(slot)
                    if (device < 0) throw NoSuchElementException()
                    rtc.start(slot,device,pick,preview[slot])
                    if (slot == 2 && rtc.capturing(2)) ownScreen = UUID.randomUUID().toString()
                    render()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (e is Error && e.javaClass != Error::class.java) throw e
                serial.withLock {
                    if (slot == 0) microphoneNotice = microphoneError(e)
                    else notice = tr("Device or permission unavailable","Устройство или разрешение недоступно")
                }
                return@launch
            } finally {
                withContext(NonCancellable) {
                    serial.withLock { rtc.clearAuthorization(); operation = false; render() }
                }
            }
            action { refreshMedia() }
        }
    }

    suspend fun checkMicrophone() = withContext(Dispatchers.IO) {
        val finished = CompletableDeferred<Unit>()
        var resume = false
        try {
            serial.withLock {
                if (closed.get() || operation || microphoneCheck != null || !state.on("ready")) return@withContext
                microphoneCheck = finished
                transport.checkingMicrophone = true
                microphoneNotice = ""
                resume = rtc.capturing(0)
                transport.detach(0)
                if (resume) rtc.stop(0)
                transport.refreshBindings(state)
                render()
            }
            rtc.authorize(0)
            serial.withLock {
                ensureActive()
                if (closed.get() || finished.isCompleted) return@withContext
                refreshDevices()
                val input = deviceIndex(0)
                if (input < 0) throw NoSuchElementException()
                val output = deviceIndex(2)
                if (output < 0 || (preferredOutput != null && devices[2].none { it.id == preferredOutput })) {
                    throw IllegalStateException("Output unavailable")
                }
                rtc.startMicrophoneCheck(input, output)
                render()
            }
            finished.await()
            resume = false
        } catch (e: CancellationException) { throw e }
        catch (e: Throwable) {
            if (e is Error && e.javaClass != Error::class.java) throw e
            resume = false
            serial.withLock {
                microphoneNotice = tr("Could not listen to the microphone. Check the selected input and output.",
                    "Не удалось запустить проверку. Проверьте выбранные микрофон и устройство вывода.")
            }
        } finally {
            if (microphoneCheck === finished) rtc.microphone.requestStop()
            withContext(NonCancellable) {
                serial.withLock {
                    if (microphoneCheck === finished) {
                        try {
                            if (!closed.get()) {
                                rtc.stop(0)
                                if (resume && !finished.isCompleted && frames.active()) {
                                    val index = deviceIndex(0)
                                    if (index < 0) throw NoSuchElementException()
                                    rtc.start(0, index, null, false)
                                }
                            }
                        } catch (e: Exception) { microphoneNotice = microphoneError(e) }
                        finally {
                            microphoneCheck = null
                            transport.checkingMicrophone = false
                            render()
                        }
                        if (!closed.get()) action { refreshMedia() }
                    }
                }
            }
        }
    }

    private fun microphoneError(e: Throwable) = when (e) {
        is NoiseModelUnavailable -> tr("AI filter unavailable. Select basic noise suppression.",
            "Фильтр с ИИ недоступен. Выберите простое шумоподавление.")
        is NoSuchElementException, is IllegalArgumentException -> tr("Selected microphone unavailable. Choose an available input in call settings.",
            "Выбранный микрофон недоступен. Выберите другой в настройках звонка.")
        is SecurityException -> tr("Microphone access was denied by the system.", "Система запретила доступ к микрофону.")
        else -> tr("Could not open the microphone. Check the selected input and microphone access in system settings.",
            "Не удалось открыть микрофон. Проверьте выбранное устройство и доступ к микрофону в настройках системы.")
    }

    fun command(op: String, args: JsonObject = buildJsonObject {}) {
        when (op) {
            "mic" -> { toggle(0); return }
            "camera" -> { toggle(1); return }
            "screen" -> { toggle(2); return }
        }
        action {
            val id = args.str("id")
            val tile = ui.value.tiles.find { it.id == id }
            when (op) {
                "playback" -> {
                    transport.playbackEnabled = !transport.playbackEnabled
                    transport.refreshBindings(state)
                    return@action
                }
                "previews" -> { preview[1] = args.on("camera"); preview[2] = args.on("screen") }
                "devices" -> { refreshDevices(); return@action }
                "input" -> {
                    val slot = args.num("slot").toInt()
                    val id = args["device"]?.jsonPrimitive?.content ?: return@action
                    val index = devices.getOrNull(slot).orEmpty().indexOfFirst { it.id == id }
                    if (index < 0 || slot !in deviceIds.indices || (slot != 1 && microphoneCheck != null)) return@action
                    if (slot == 2) {
                        chooseOutput(index)
                        return@action
                    }
                    if (slot == 0) microphoneNotice = ""
                    if (deviceIds[slot] == id) return@action
                    deviceIds[slot] = id
                    if (slot == 0) {
                        try {
                            if (id.isEmpty()) preferences.remove(rtc.microphonePreferenceKey)
                            else preferences.putString(rtc.microphonePreferenceKey, id)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            microphoneNotice = tr("Microphone selected for this call. Could not save the choice.",
                                "Микрофон выбран для этого звонка. Не удалось сохранить выбор.")
                        }
                    }
                    if (rtc.capturing(slot)) restartCapture(slot, index)
                }
                "trust" -> {
                    state = controller.request("trust",args)
                    render()
                    return@action
                }
                "cancelDirect" -> { consentChoice = null; return@action }
                "direct" -> { if (frames.active() && controller.canRequestDirect) consentChoice = pair(); return@action }
                "allowDirect" -> {
                    val choice = Json.decodeFromJsonElement<DirectChoice>(args)
                    if (consentChoice == choice && pair() == choice && frames.active() && controller.canRequestDirect) {
                        consentChoice = null
                        controller.request("consent",buildJsonObject { args.forEach { (k,v) -> put(k,v) }; put("allow",true) })
                    }
                    return@action
                }
                "rekey" -> { controller.request("rekey",buildJsonObject { put("revision",state.num("revision")) }); return@action }
                "grid" -> focusId = null
                "all" -> { focusId = null; selected.addAll(ui.value.tiles.filter { !it.own && it.kind == "screen" }.map { it.id }) }
                "watch" -> if (tile != null && !tile.own && tile.kind == "screen") {
                    if (args.on("watch")) selected.add(id) else selected.remove(id)
                    focusId = null
                }
                "focus" -> if (tile != null && tile.watch) {
                    focusId = if (focusId == id) null else id
                }
                else -> return@action
            }
            if (op in listOf("all","watch","focus")) expand.tryEmit(Unit)
            render()
            if (state.isNotEmpty()) refreshMedia()
        }
    }

    private val released = CompletableDeferred<Unit>()

    fun close(): Deferred<Unit> {
        end("")
        return released
    }
    private fun end(message: String) {
        if (!closed.compareAndSet(false,true)) return
        alerts.close()
        frames.close()
        rtc.microphone.requestStop()
        microphoneCheck?.complete(Unit)
        controller.interruptDirect()
        scope.cancel()
        screenChoices.value = null
        videos.value = emptyMap()
        attendees.value = emptyList()
        ui.value = CallUi(ended = true, status = message)
        CoroutineScope(Dispatchers.IO).launch {
            val leaving = launch { runCatching { controller.close() } }
            try {
                serial.withLock { runCatching { transport.close() }; runCatching { rtc.close() } }
            } finally {
                leaving.join()
                released.complete(Unit)
            }
        }
    }
}

internal fun JsonObject.num(name: String) = this[name]?.jsonPrimitive?.longOrNull ?: 0L

@Composable
internal fun NativeRoomPanel(chat: String, room: VoiceRoom, rtc: NativeRtc, onLeave: () -> Unit,
                            onRoster: (List<VoiceAttendee>) -> Unit, onExpand: () -> Unit, onReconnect: (Boolean) -> Unit) {
    val api = koinInject<ChatApiService>()
    val keys = koinInject<ChatKeyStore>()
    val cipher = koinInject<EncryptionService>()
    val vault = koinInject<SecureKeyValueStorage>()
    val preferences = koinInject<KeyValueStorage>()
    val russian = currentChatLanguage() == ChatLanguage.Russian
    val volumes = LocalVoiceNavigation.current.volumes
    val alerts = koinInject<ChatAlerts>()
    val session = remember(chat,room.id,rtc,volumes,alerts) {
        RoomSession(NativeRoomCall(chat,room.id,api,keys,cipher,vault),rtc,preferences,russian,volumes,RoomAlerts(chat,alerts))
    }
    val roster by rememberUpdatedState(onRoster)
    val expand by rememberUpdatedState(onExpand)
    val retry by rememberUpdatedState(onReconnect)
    val call = LocalJoinedVoiceRoom.current
    DisposableEffect(call, session) {
        val stop = session::close
        call.stop = stop
        session.start()
        onDispose { session.close(); if (call.stop === stop) call.stop = null }
    }
    val roomUi by session.ui.collectAsState()
    val rosterEntries by session.attendees.collectAsState()
    val micLevel by rtc.microphone.level.collectAsState()
    val localLevel = if (rtc.microphone.capturingForRoom && !roomUi.ended) micLevel else 0f
    val name = LocalChatProfile.current.name
    val people = remember(rosterEntries, roomUi.self, localLevel, name) {
        rosterEntries.map { if (it.user == roomUi.self) it.copy(name = name, voiceLevel = localLevel) else it }
    }
    LaunchedEffect(people) { roster(people) }
    LaunchedEffect(session) { session.expand.collect { expand() } }
    LaunchedEffect(session) { session.reconnect.await(); retry(true) }
    VoiceRoomContent { compact ->
        if (compact) RoomQuickControls(session, roomUi)
        else RoomCallPanel(session, localLevel, onLeave) { retry(false) }
    }
}
