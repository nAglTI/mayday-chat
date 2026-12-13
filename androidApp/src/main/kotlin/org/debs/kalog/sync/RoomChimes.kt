package org.debs.kalog.sync

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.debs.kalog.feature.chat.data.notifications.AlertAudio
import org.debs.kalog.feature.chat.data.notifications.ChatCue

internal class RoomChimes(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playing = Mutex()

    fun play(cue: ChatCue) {
        if (!playing.tryLock()) return
        scope.launch {
            try {
                if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
                    manager.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return@launch
                val samples = AlertAudio.samples(cue)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(AlertAudio.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(samples.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                try {
                    if (track.write(samples, 0, samples.size) != samples.size) return@launch
                    track.play()
                    delay(samples.size * 1000L / AlertAudio.SAMPLE_RATE + 120)
                } finally {
                    track.release()
                }
            } catch (_: RuntimeException) {
                return@launch
            } finally {
                playing.unlock()
            }
        }
    }
}
