package org.debs.kalog.feature.chat.presentation.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.log10
import kotlin.math.sqrt

internal const val microphoneRate = 48_000
internal const val microphoneFrames = microphoneRate / 100
internal const val microphoneBytes = microphoneFrames * 2

private const val voiceFloorDbfs = -50.0
private const val voiceFullDbfs = -36.0

internal fun voiceIntensity(rms: Double): Float {
    if (!rms.isFinite() || rms <= 0.0) return 0f
    val dbfs = 20 * log10(rms)
    val level = ((dbfs - voiceFloorDbfs) / (voiceFullDbfs - voiceFloorDbfs)).coerceIn(0.0, 1.0).toFloat()
    return level * level * (3f - 2f * level)
}

internal interface MicrophoneInput : AutoCloseable {
    fun read(frame: ByteArray, offset: Int): Int
    fun discardQueued()
    fun processFrame(frame: ByteArray) {}
}

internal interface MicrophoneOutput : AutoCloseable {
    fun write(frame: ByteArray)
}

internal class LocalMicrophone(input: RoomTalkInput) : AutoCloseable {
    val talk = PushToTalk(input)
    private val voice = MutableStateFlow(0f)
    val level = voice.asStateFlow()
    var filters = MicrophoneFilters()
    @Volatile private var running = false
    val monitoring get() = running && !capturingForRoom
    @Volatile var capturingForRoom = false
        private set
    @Volatile var generation = 0L
        private set
    private var thread: Thread? = null

    suspend fun start(input: () -> MicrophoneInput, output: (() -> MicrophoneOutput)?,
                      publish: ((ByteArray) -> Unit)?, ended: () -> Unit) {
        check(thread == null && (output == null) != (publish == null))
        generation++
        capturingForRoom = publish != null
        running = true
        talk.arm(capturingForRoom)
        val opened = CompletableDeferred<Unit>()
        val noise = filters.noise
        thread = Thread({
            val frame = ByteArray(microphoneBytes)
            var speech: SpeechFilter? = null
            try {
                if (noise != NoiseMode.OFF) speech = SpeechFilter(noise)
                input().use { source ->
                    output?.invoke().use { monitor ->
                        opened.complete(Unit)
                        var offset = 0
                        var lastRead = System.nanoTime()
                        var lastMeter = lastRead
                        var peakEnergy = 0L
                        var previouslyOpen = monitor != null || !talk.mode.value.enabled
                        while (running) {
                            val open = monitor != null || talk.permitsAudio()
                            if (open && !previouslyOpen) {
                                speech?.reset()
                                source.discardQueued()
                                offset = 0
                                lastRead = System.nanoTime()
                            }
                            previouslyOpen = open
                            if (!open) {
                                peakEnergy = 0L
                                voice.value = 0f
                                offset = 0
                            }
                            val count = source.read(frame, offset)
                            check(count in 0..(frame.size - offset))
                            val now = System.nanoTime()
                            if (count == 0) {
                                if (now - lastRead >= 120_000_000L) {
                                    peakEnergy = 0L
                                    voice.value = 0f
                                }
                                check(now - lastRead < 2_000_000_000L)
                                Thread.sleep(3)
                                continue
                            }
                            lastRead = now
                            if (!open || (monitor == null && !talk.permitsAudio())) {
                                previouslyOpen = false
                                offset = 0
                                peakEnergy = 0L
                                voice.value = 0f
                                continue
                            }
                            offset += count
                            if (offset != frame.size || !running) continue
                            offset = 0
                            source.processFrame(frame)
                            speech?.process(frame)
                            var energy = 0L
                            for (i in frame.indices step 2) {
                                val pcm = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
                                energy += pcm.toLong() * pcm
                            }
                            peakEnergy = maxOf(peakEnergy, energy)
                            if (now - lastMeter >= 50_000_000L) {
                                voice.value = voiceIntensity(sqrt(peakEnergy.toDouble() / microphoneFrames) / 32768)
                                peakEnergy = 0L
                                lastMeter = now
                            }
                            if (monitor != null) monitor.write(frame)
                            else if (running && talk.permitsAudio()) publish!!(frame)
                        }
                    }
                }
            } catch (e: Throwable) {
                val started = !opened.completeExceptionally(e)
                if (running && started) ended()
                if (e is Error && e.javaClass != Error::class.java) throw e
            } finally {
                running = false
                capturingForRoom = false
                talk.arm(false)
                frame.fill(0)
                voice.value = 0f
                speech?.close()
            }
        }, "Mayday microphone").apply { isDaemon = true }
        try {
            thread!!.start()
            opened.await()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    fun requestStop() {
        running = false
        capturingForRoom = false
        talk.arm(false)
        voice.value = 0f
    }

    override fun close() {
        requestStop()
        thread?.join()
        thread = null
        voice.value = 0f
    }
}
