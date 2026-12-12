package org.debs.kalog.feature.chat.presentation.media

import androidx.annotation.Keep
import org.debs.kalog.feature.chat.data.media.FrameRoute
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender

@Keep
internal class AndroidFrameTransform(private val route: FrameRoute, private val slot: Int?, private val receiver: String?) {
    fun apply(bytes: ByteArray): ByteArray? = try { route.transform(slot,receiver,bytes) } finally { bytes.fill(0) }
    private external fun create(sending: Boolean): Long
    private external fun release(address: Long)

    fun attach(sender: RtpSender) {
        val ptr = create(true)
        check(ptr != 0L)
        try { sender.setFrameEncryptor { ptr } } finally { release(ptr) }
    }
    fun attach(target: RtpReceiver) {
        val ptr = create(false)
        check(ptr != 0L)
        try { target.setFrameDecryptor { ptr } } finally { release(ptr) }
    }
}
