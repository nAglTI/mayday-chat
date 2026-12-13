package org.debs.kalog.feature.chat.data.notifications

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

object AlertAudio {
    const val SAMPLE_RATE = 24000

    fun samples(cue: ChatCue): ShortArray {
        val notes = when (cue) {
            ChatCue.Message -> intArrayOf(880, 1175)
            ChatCue.Invitation -> intArrayOf(659, 880, 1319)
            ChatCue.Join -> intArrayOf(523, 784)
            ChatCue.Leave -> intArrayOf(659, 440)
            ChatCue.CameraOn -> intArrayOf(740, 988)
            ChatCue.CameraOff -> intArrayOf(740, 554)
            ChatCue.ScreenOn -> intArrayOf(587, 880, 1175)
            ChatCue.ScreenOff -> intArrayOf(880, 659, 440)
        }
        val step = SAMPLE_RATE * 75 / 1000
        val length = SAMPLE_RATE / 5
        val pcm = ShortArray((notes.size - 1) * step + length)
        for ((index, frequency) in notes.withIndex()) {
            for (i in 0 until length) {
                val time = i.toDouble() / SAMPLE_RATE
                val phase = 2 * PI * frequency * time
                val envelope = minOf(time * 180, 1.0, (length - i) / 300.0) * exp(-16 * time)
                val point = (sin(phase) + 0.12 * sin(phase * 2)) * envelope
                val offset = index * step + i
                pcm[offset] = (pcm[offset] + 5200 * point).toInt().toShort()
            }
        }
        return pcm
    }
}
