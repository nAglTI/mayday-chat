package org.debs.kalog.feature.chat.presentation.components

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import org.jetbrains.compose.resources.decodeToImageBitmap

@Composable
internal actual fun NativeProfilePicture(bytes: ByteArray, modifier: Modifier) {
    remember(bytes) { runCatching { bytes.decodeToImageBitmap() }.getOrNull() }?.let {
        Image(it, null, modifier, contentScale = ContentScale.Crop)
    }
}
