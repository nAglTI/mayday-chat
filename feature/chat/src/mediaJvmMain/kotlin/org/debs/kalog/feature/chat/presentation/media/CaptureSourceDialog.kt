package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.debs.kalog.feature.chat.localization.chatLocalized

@Composable
internal fun CaptureSourceDialog(
    picker: CaptureSelection,
    thumbnail: suspend (CaptureChoice, IntSize) -> ImageBitmap?,
    onSelect: (CaptureChoice) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    var windows by remember { mutableStateOf(picker.sources.any { it.isWindow } || picker.sources.isEmpty()) }
    var selected by remember(windows) { mutableStateOf<CaptureChoice?>(null) }
    val choices = picker.sources.filter { it.isWindow == windows }
    val confirmed = selected?.takeIf { it in choices }
    LaunchedEffect(choices) { if (selected !in choices) selected = null }
    var refresh by remember { mutableIntStateOf(0) }
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(chatLocalized("Share your screen", "Демонстрация экрана"), Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineSmall)
                IconButton(onClick = { refresh++; onRefresh() }) { Icon(Icons.Default.Refresh, chatLocalized("Refresh sources", "Обновить список")) }
            }
        },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                PrimaryTabRow(selectedTabIndex = if (windows) 0 else 1) {
                    Tab(selected = windows, onClick = { windows = true }, text = { Text(chatLocalized("Windows", "Окна")) })
                    Tab(selected = !windows, onClick = { windows = false }, text = { Text(chatLocalized("Displays", "Экраны")) })
                }
                if (choices.isEmpty()) Text(
                    if (windows) chatLocalized("No shareable windows", "Нет доступных окон")
                    else chatLocalized("No displays available", "Нет доступных экранов"),
                    Modifier.padding(vertical = 12.dp), color = colors.onSurfaceVariant)
                else LazyVerticalGrid(GridCells.Adaptive(146.dp), Modifier.fillMaxWidth().heightIn(max = 344.dp).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(choices, key = { "${it.isWindow}/${it.id}" }) { source ->
                        CaptureSourceTile(source, source == confirmed, refresh, thumbnail) { selected = source }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { confirmed?.let(onSelect) }, enabled = confirmed != null) {
                Text(if (picker.previousShare == null) chatLocalized("Start sharing", "Начать показ")
                    else chatLocalized("Switch source", "Сменить источник"))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(chatLocalized("Cancel", "Отмена")) } },
    )
}

@Composable
private fun CaptureSourceTile(
    source: CaptureChoice,
    selected: Boolean,
    refresh: Int,
    thumbnail: suspend (CaptureChoice, IntSize) -> ImageBitmap?,
    select: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val fill by animateColorAsState(if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
        tween(140), label = "source selection")
    var preview by remember(source) { mutableStateOf<ImageBitmap?>(null) }
    var attempted by remember(source) { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    if (width > 0) LaunchedEffect(source, refresh) {
        while (isActive) {
            val size = IntSize(width, (width * 9 / 16).coerceAtLeast(1))
            preview = thumbnail(source, size)
            attempted = true
            delay(4_000)
        }
    }

    Column(Modifier.fillMaxWidth().clip(shape).background(fill)
        .border(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant, shape)
        .selectable(selected = selected, role = Role.RadioButton, onClick = select)) {
        Box(Modifier.fillMaxWidth().padding(4.dp).aspectRatio(16f / 9f)
            .onSizeChanged { width = it.width.coerceAtMost(720) }
            .clip(MaterialTheme.shapes.small).background(colors.surfaceContainerLowest), contentAlignment = Alignment.Center) {
            val image = preview
            when {
                image != null -> Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.Medium)
                attempted -> Text(chatLocalized("Preview unavailable", "Нет предпросмотра"), Modifier.padding(4.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                else -> Icon(if (source.isWindow) Icons.Default.WebAsset else Icons.Default.DesktopWindows, null,
                    Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            }
            if (selected) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(24.dp)
                .background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.Check, null, Modifier.size(16.dp), tint = colors.onPrimary)
            }
        }
        Text(source.label, Modifier.padding(start = 10.dp, end = 10.dp, top = 2.dp, bottom = 8.dp),
            color = if (selected) colors.onPrimaryContainer else colors.onSurface, style = MaterialTheme.typography.labelLarge,
            minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
