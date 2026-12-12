package org.debs.kalog.feature.chat.presentation.components

import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

@Composable
internal actual fun NativeProfilePicture(bytes: ByteArray, modifier: Modifier) {
    val frame by produceState<ImageBitmap?>(null, bytes) {
        try {
            withContext(Dispatchers.Default) {
                Data.makeFromBytes(bytes).use { data ->
                    Codec.makeFromData(data).use { codec ->
                        val count = codec.frameCount.coerceAtLeast(1)
                        if (count > 120 || codec.width !in 1..1024 || codec.height !in 1..1024) return@withContext
                        var index = 0
                        while (isActive) {
                            Bitmap().use { bitmap ->
                                bitmap.allocPixels(ImageInfo.makeN32Premul(codec.width, codec.height))
                                codec.readPixels(bitmap, index)
                                bitmap.setImmutable()
                                value = Image.makeFromBitmap(bitmap).use { it.toComposeImageBitmap() }
                            }
                            if (count == 1 || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) break
                            delay(codec.getFrameInfo(index).duration.coerceAtLeast(40).toLong())
                            index = (index + 1) % count
                        }
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { }
    }
    frame?.let { Image(it, null, modifier, contentScale = ContentScale.Crop) }
}
