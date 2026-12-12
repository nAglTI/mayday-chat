package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import dev.onvoid.webrtc.media.video.desktop.DesktopCapturer
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal suspend fun captureSourceThumbnail(choice: CaptureChoice, size: IntSize): ImageBitmap? = runInterruptible(Dispatchers.IO) {
    val result = CompletableFuture<ImageBitmap?>()
    try {
        val capture = if (choice.isWindow) WindowCapturer() else ScreenCapturer()
        try {
            val source = capture.desktopSources.firstOrNull { it.id == choice.id && (it.title.isNullOrBlank() || it.title == choice.label) }
                ?: return@runInterruptible null
            capture.setFocusSelectedSource(false)
            capture.selectSource(source)
            capture.start { status, frame ->
                try {
                    if (!result.isDone && status != DesktopCapturer.Result.ERROR_TEMPORARY) {
                        result.complete(if (status == DesktopCapturer.Result.SUCCESS) frame?.toRoomImage(size) else null)
                    }
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                } finally { frame?.release() }
            }
            val started = System.nanoTime()
            while (System.nanoTime() - started < 2_500_000_000L) {
                if (Thread.interrupted()) throw InterruptedException()
                capture.captureFrame()
                try { return@runInterruptible result.get(100, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { }
            }
            null
        } finally {
            result.cancel(false)
            capture.dispose()
        }
    } catch (e: InterruptedException) {
        throw e
    } catch (e: Exception) {
        null
    } catch (e: Error) {
        if (e.javaClass != Error::class.java) throw e
        null
    }
}
