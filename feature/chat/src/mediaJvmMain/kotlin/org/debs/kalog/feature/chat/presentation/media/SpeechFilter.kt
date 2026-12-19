package org.debs.kalog.feature.chat.presentation.media

import cn.enaium.rnnoise.createRnnoise
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class NoiseMode { OFF, SIMPLE, AI }

internal data class MicrophoneFilters(
    val noise: NoiseMode = NoiseMode.SIMPLE,
    val echoCancellation: Boolean = true,
)

internal class NoiseModelUnavailable(cause: Throwable) : Exception(cause)

internal class SpeechFilter(private val mode: NoiseMode) : AutoCloseable {
    private val samples = FloatArray(microphoneFrames)
    private val clean = FloatArray(microphoneFrames)
    private val highPass = exp(-2.0 * Math.PI * 80 / microphoneRate).toFloat()
    private var lastInput = 0f
    private var lastOutput = 0f
    private var noiseFloor = 0.0006f
    private var holdFrames = 0
    private var gain = 0f
    private var model = openModel()

    private fun openModel() = if (mode != NoiseMode.AI) null else try {
        createRnnoise().also {
            if (it.frameSize != microphoneFrames) {
                it.close()
                error("Unsupported RNNoise frame size")
            }
        }
    } catch (e: LinkageError) {
        throw NoiseModelUnavailable(e)
    } catch (e: Exception) {
        throw NoiseModelUnavailable(e)
    }

    fun reset() {
        close()
        model = openModel()
        lastInput = 0f
        lastOutput = 0f
        noiseFloor = 0.0006f
        holdFrames = 0
        gain = 0f
    }

    fun process(frame: ByteArray) {
        var energy = 0f
        for (i in samples.indices) {
            val offset = i * 2
            val sample = ((frame[offset].toInt() and 255) or (frame[offset + 1].toInt() shl 8)) / 32768f
            lastOutput = highPass * (lastOutput + sample - lastInput)
            lastInput = sample
            samples[i] = lastOutput
            energy += lastOutput * lastOutput
        }

        val denoiser = model
        val voiced = if (denoiser != null) {
            val probability = denoiser.processFrame(samples, clean)
            probability >= if (holdFrames > 0) 0.35f else 0.6f
        } else {
            val rms = sqrt(energy / samples.size)
            val threshold = noiseFloor * if (holdFrames > 0) 1.8f else 3.2f
            if (holdFrames == 0 || rms < noiseFloor) {
                noiseFloor += (rms - noiseFloor) * if (rms < noiseFloor) 0.08f else 0.005f
                noiseFloor = noiseFloor.coerceIn(0.0002f, 0.002f)
            }
            rms >= threshold
        }
        holdFrames = if (voiced) 15 else (holdFrames - 1).coerceAtLeast(0)
        val target = when {
            holdFrames > 0 -> 1f
            denoiser != null -> 0.003f
            else -> 0.12f
        }
        val rampSamples = if (target > gain) microphoneRate * 2 / 1000 else microphoneFrames * 4
        val step = (target - gain) / rampSamples
        val output = if (denoiser != null) clean else samples
        for (i in output.indices) {
            gain = if (step > 0) minOf(target, gain + step) else maxOf(target, gain + step)
            val pcm = (output[i] * gain * 32768f).roundToInt().coerceIn(-32768, 32767)
            frame[i * 2] = pcm.toByte()
            frame[i * 2 + 1] = (pcm shr 8).toByte()
        }
    }

    override fun close() {
        samples.fill(0f)
        clean.fill(0f)
        val active = model
        model = null
        active?.close()
    }
}
