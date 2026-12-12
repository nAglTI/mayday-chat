package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.asComposeImageBitmap
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.video.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ImageInfo
import kotlin.math.min
import kotlin.math.roundToInt

internal class DesktopVideo(private val track: VideoTrack) : RoomVideo, AutoCloseable {
    private data class Picture(val image: ImageBitmap, val rotation: Int)
    private val picture = MutableStateFlow<Picture?>(null)
    @Volatile private var extent = IntSize(640, 360)
    private val sink = VideoTrackSink { frame ->
        try {
            val image = frame.toRoomImage(extent) ?: return@VideoTrackSink
            picture.value = Picture(image, frame.rotation)
        } finally { frame.release() }
    }

    private val firstFrame = object : VideoTrackSink {
        override fun onVideoFrame(frame: VideoFrame) {
            try {
                val image = frame.toRoomImage(extent) ?: return
                picture.compareAndSet(null, Picture(image, frame.rotation))
            } finally {
                frame.release()
                track.removeSink(this)
            }
        }
    }

    fun captureFirstFrame() { track.addSink(firstFrame, VideoFrameAccess.SHARED) }

    private var attached = false
    private var closed = false
    @Synchronized private fun observe(on: Boolean) {
        if (on && !attached && !closed) { track.addSink(sink,VideoFrameAccess.SHARED); attached = true }
        if (!on && attached) { track.removeSink(sink); attached = false; picture.value = null }
    }
    @Synchronized override fun close() {
        closed = true
        track.removeSink(firstFrame)
        observe(false)
        picture.value = null
    }

    @Composable override fun Draw(modifier: Modifier, mirror: Boolean) {
        DisposableEffect(this) { observe(true); onDispose { observe(false) } }
        val frame by picture.collectAsState()
        Canvas(modifier.onSizeChanged { if (it.width > 0 && it.height > 0) extent = it }) {
            val current = frame ?: return@Canvas
            val img = current.image
            val rotated = current.rotation % 180 != 0
            val ratio = min(size.width / (if (rotated) img.height else img.width),
                size.height / (if (rotated) img.width else img.height))
            val width = (img.width * ratio).roundToInt()
            val height = (img.height * ratio).roundToInt()
            if (width == 0 || height == 0) return@Canvas
            val displayWidth = if (rotated) height else width
            val displayHeight = if (rotated) width else height
            val left = (size.width.roundToInt() - displayWidth) / 2
            val top = (size.height.roundToInt() - displayHeight) / 2
            withTransform({
                translate(left + displayWidth / 2f, top + displayHeight / 2f)
                if (mirror) scale(-1f, 1f, Offset.Zero)
                rotate(current.rotation.toFloat(), Offset.Zero)
                translate(-width / 2f, -height / 2f)
            }) { drawImage(img, dstSize = IntSize(width, height)) }
        }
    }
}

internal fun VideoFrame.toRoomImage(size: IntSize): ImageBitmap? {
    val source = buffer
    if (size.width <= 0 || size.height <= 0 || source.width !in 1..8192 || source.height !in 1..8192) return null
    val rotated = rotation % 180 != 0
    val ratio = minOf(1f, (if (rotated) size.height else size.width).toFloat() / source.width,
        (if (rotated) size.width else size.height).toFloat() / source.height)
    val width = (source.width * ratio).toInt().coerceAtLeast(1)
    val height = (source.height * ratio).toInt().coerceAtLeast(1)
    if (width.toLong() * height > 8_294_400) return null
    val scaled = if (width != source.width || height != source.height) source.cropAndScale(0, 0, source.width, source.height, width, height) else null
    val pixels = ByteArray(width * height * 4)
    try { VideoBufferConverter.convertFromI420(scaled ?: source, pixels, FourCC.ARGB) } finally { scaled?.release() }
    val bitmap = Bitmap()
    if (!bitmap.installPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, width * 4)) {
        bitmap.close()
        return null
    }
    return bitmap.setImmutable().asComposeImageBitmap()
}
