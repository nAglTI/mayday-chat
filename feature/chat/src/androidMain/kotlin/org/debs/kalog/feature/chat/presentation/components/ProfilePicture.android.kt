package org.debs.kalog.feature.chat.presentation.components

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

@Composable
internal actual fun NativeProfilePicture(bytes: ByteArray, modifier: Modifier) {
    val context = LocalContext.current
    val animate = remember(context) { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f }
    if (Build.VERSION.SDK_INT < 28 && bytes.size > 6 && bytes[0] == 71.toByte()) {
        val movie = remember(bytes) { Movie.decodeByteArray(bytes, 0, bytes.size) } ?: return
        val duration = movie.duration().coerceAtLeast(100)
        var elapsed by remember(movie) { mutableIntStateOf(0) }
        LaunchedEffect(movie, animate) {
            if (animate) {
                val start = android.os.SystemClock.uptimeMillis()
                while (isActive) {
                    elapsed = ((android.os.SystemClock.uptimeMillis() - start) % duration).toInt()
                    delay(40)
                }
            }
        }
        Canvas(modifier) {
            drawIntoCanvas {
                val canvas = it.nativeCanvas
                val scale = maxOf(size.width / movie.width(), size.height / movie.height())
                canvas.save()
                canvas.translate((size.width - movie.width() * scale) / 2f, (size.height - movie.height() * scale) / 2f)
                canvas.scale(scale, scale)
                movie.setTime(elapsed)
                movie.draw(canvas, 0f, 0f)
                canvas.restore()
            }
        }
        return
    }
    val drawable by produceState<Drawable?>(null, bytes) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                    val scale = minOf(1f, 256f / maxOf(info.size.width, info.size.height))
                    decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
                } else BitmapDrawable(context.resources, BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            }.getOrNull()
        }
    }
    val image = drawable ?: return
    AndroidView(factory = { ImageView(it).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
        } }, modifier = modifier,
        update = { it.setImageDrawable(image) })
    DisposableEffect(image, animate) {
        if (Build.VERSION.SDK_INT >= 28 && image is AnimatedImageDrawable && animate) image.start()
        onDispose { if (Build.VERSION.SDK_INT >= 28 && image is AnimatedImageDrawable) image.stop() }
    }
}
