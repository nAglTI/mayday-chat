package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.core.animateRectAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.debs.kalog.feature.chat.data.repository.buildAvatarAccent
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.debs.kalog.feature.chat.presentation.components.palette
import org.debs.kalog.feature.chat.presentation.components.profileName
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun RoomVideoGrid(ui: CallUi, session: RoomSession, localLevel: Float) {
    val feeds by session.videos.collectAsState()
    val focused = ui.tiles.firstOrNull { it.watch && it.focus }
    val shown = if (focused == null) ui.tiles else listOf(focused)
    if (shown.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val density = LocalDensity.current
        val compact = maxWidth < 300.dp || maxHeight < 150.dp
        val gap = with(density) { (if (compact) 4.dp else 8.dp).roundToPx() }
        val inset = if (focused == null) gap else 0
        val width = constraints.maxWidth - inset * 2
        val height = constraints.maxHeight - inset * 2
        if (width <= 0 || height <= 0) return@BoxWithConstraints

        val minWidthPx = with(density) { (if (compact) 88.dp else 136.dp).roundToPx() }
        val minHeightPx = with(density) { (if (compact) 52.dp else 96.dp).roundToPx() }.coerceAtMost(height)
        val maxColumns = ((width + gap) / (minWidthPx + gap)).coerceIn(1, shown.size)
        val maxRows = (height + gap) / (minHeightPx + gap)
        val minColumns = ((shown.size + maxRows - 1) / maxRows).coerceAtMost(maxColumns)
        val aspect = if (shown.size == 2) 1f else 16f / 9f
        val columns = (minColumns..maxColumns).maxBy { cols ->
            val rows = (shown.size + cols - 1) / cols
            min((width + gap).toFloat() / cols - gap, ((height + gap).toFloat() / rows - gap) * aspect)
        }
        val rows = (shown.size + columns - 1) / columns
        val gridHeight = maxOf(height, rows * (minHeightPx + gap) - gap)
        val cellWidth = (width + gap).toFloat() / columns - gap
        val cellHeight = (gridHeight + gap).toFloat() / rows - gap
        val contentHeight = with(density) { (gridHeight + inset * 2).toDp() }
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).height(contentHeight)) {
            shown.forEachIndexed { index, tile -> key(tile.id) {
                val row = index / columns
                val rowSize = min(columns, shown.size - row * columns)
                val left = inset + ((columns - rowSize) / 2f + index % columns) * (cellWidth + gap)
                val top = inset + row * (cellHeight + gap)
                val bounds = animateRectAsState(Rect(left, top, left + cellWidth, top + cellHeight),
                    tween(200), label = "call tile")
                val modifier = Modifier.offset { IntOffset(bounds.value.left.roundToInt(), bounds.value.top.roundToInt()) }
                    .layout { measurable, available ->
                        val rect = bounds.value
                        val w = rect.width.roundToInt().coerceIn(0, available.maxWidth)
                        val h = rect.height.roundToInt().coerceIn(0, available.maxHeight)
                        val child = measurable.measure(Constraints.fixed(w, h))
                        layout(w, h) { child.place(0, 0) }
                    }
                RoomTile(tile, feeds[tile.id], session, ui.ready, shown.size > 1, if (tile.own) localLevel else tile.voiceLevel, modifier)
            } }
        }
    }
}

@Composable
private fun RoomTile(
    tile: CallTile, feed: RoomVideo?, session: RoomSession, ready: Boolean, multiple: Boolean,
    level: Float, modifier: Modifier,
) {
    val name = if (tile.own) LocalChatProfile.current.name else profileName(tile.user, tile.name)
    val screen = tile.kind == "screen"
    val portrait = !screen && feed == null
    val canFocus = tile.watch && (multiple || tile.focus)
    val focusLabel = if (tile.focus) chatLocalized("Back to grid", "Вернуться к сетке")
        else chatLocalized("Enlarge", "Развернуть")
    val colors = MaterialTheme.colorScheme
    val background = when {
        portrait -> buildAvatarAccent(tile.user).palette().second.copy(alpha = .16f).compositeOver(colors.surfaceContainerLow)
        !tile.watch -> colors.surfaceContainer
        else -> Color.Black
    }
    val focus = if (canFocus) Modifier.clickable(onClickLabel = focusLabel) { session.focus(tile.id) } else Modifier
    BoxWithConstraints(modifier.clip(MaterialTheme.shapes.medium).background(background).then(focus)) {
        val tiny = maxHeight < 84.dp
        val width = maxWidth
        val captionSpace = if (!tiny && maxHeight < 116.dp) 28.dp else 0.dp
        val narrow = maxWidth < 150.dp
        val size = minOf(108.dp, maxWidth * .5f, maxHeight * (if (tiny) .74f else .42f))
        ParticipantVolumeMenu(tile.user, name, enabled = !tile.own, modifier = Modifier.fillMaxSize()) {
            when {
                portrait -> Column(Modifier.align(Alignment.Center).padding(horizontal = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    WorkspaceAvatar(tile.user, name, size, level)
                    if (!tiny) Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurface,
                        style = if (narrow) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleMedium)
                }
                !tile.watch -> WatchStreamButton(name, ready, width, Modifier.align(Alignment.Center)
                    .padding(bottom = captionSpace)) { session.toggleWatch(tile) }
                feed != null -> key(feed) { feed.Draw(Modifier.fillMaxSize(), tile.own && !screen) }
                else -> CircularProgressIndicator(Modifier.align(Alignment.Center).size(28.dp), strokeWidth = 2.dp)
            }
            if (!portrait && !tiny) {
                MediaCaption(tile, name, level, Modifier.align(Alignment.BottomStart).padding(if (narrow) 4.dp else 8.dp))
            }
            if (tile.watch && (!portrait || tile.focus)) {
                Row(Modifier.align(Alignment.TopEnd)) {
                    if (screen && !tile.own) TileAction(Icons.Default.VisibilityOff,
                        chatLocalized("Stop watching", "Прекратить просмотр")) { session.toggleWatch(tile) }
                    if (canFocus && (!tiny || tile.focus)) TileAction(
                        if (tile.focus) Icons.Default.FullscreenExit else Icons.Default.Fullscreen, focusLabel
                    ) { session.focus(tile.id) }
                }
            }
        }
    }
}

@Composable
private fun WatchStreamButton(name: String, enabled: Boolean, width: Dp, modifier: Modifier, onClick: () -> Unit) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val label = when {
        width >= 176.dp * fontScale -> chatLocalized("Watch stream", "Смотреть стрим")
        width >= 122.dp * fontScale -> chatLocalized("Watch", "Смотреть")
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    OutlinedButton(onClick, modifier, enabled = enabled, shape = MaterialTheme.shapes.small,
        colors = ButtonDefaults.outlinedButtonColors(containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurface),
        border = BorderStroke(1.dp, colors.onSurface.copy(alpha = .14f)),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        Icon(Icons.Default.PlayArrow, chatLocalized("Watch $name’s screen", "Смотреть экран $name"), Modifier.size(18.dp))
        if (label != null) {
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun MediaCaption(tile: CallTile, name: String, level: Float, modifier: Modifier) {
    Surface(modifier, shape = MaterialTheme.shapes.small, color = Color.Black.copy(alpha = .68f), contentColor = Color.White) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tile.kind == "screen") Icon(Icons.Default.DesktopWindows, chatLocalized("Screen", "Экран"), Modifier.size(16.dp))
            else WorkspaceAvatar(tile.user, name, 24.dp, level)
            Text(name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TileAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp)) {
        Box(Modifier.size(32.dp).background(Color.Black.copy(alpha = .68f), MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(20.dp), tint = Color.White)
        }
    }
}
