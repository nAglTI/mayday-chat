package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.flow.MutableStateFlow
import org.webrtc.*

internal class AndroidVideo(private val track: VideoTrack, private val egl: EglBase.Context): RoomVideo, VideoSink, AutoCloseable {
    private val aspect = MutableStateFlow(16f / 9f)
    private var target: SurfaceViewRenderer? = null
    private var closed = false
    init { track.addSink(this) }

    @Synchronized override fun onFrame(frame: VideoFrame) {
        val surface = target ?: return
        if (frame.rotatedHeight > 0) aspect.value = frame.rotatedWidth.toFloat() / frame.rotatedHeight
        surface.onFrame(frame)
    }
    @Synchronized private fun attach(view: SurfaceViewRenderer?) { if (!closed) target = view }

    @Composable override fun Draw(modifier: Modifier, mirror: Boolean) {
        val ratio by aspect.collectAsState()
        BoxWithConstraints(modifier,contentAlignment = Alignment.Center) {
            val width = minOf(maxWidth,maxHeight * ratio)
            AndroidView(factory = { ctx ->
                SurfaceViewRenderer(ctx).apply {
                    init(egl,null)
                    setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                    setMirror(mirror)
                    attach(this)
                }
            }, modifier = Modifier.size(width, width / ratio), update = { it.setMirror(mirror) },
                onRelease = { view -> synchronized(this@AndroidVideo) { if (target === view) target = null }; view.release() })
        }
    }

    override fun close() {
        synchronized(this) { closed = true; target = null }
        track.removeSink(this)
    }
}
