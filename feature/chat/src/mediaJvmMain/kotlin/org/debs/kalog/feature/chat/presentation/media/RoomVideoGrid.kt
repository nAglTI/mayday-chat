package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.core.animateRectAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.debs.kalog.feature.chat.localization.chatLocalized
import kotlin.math.min
import kotlin.math.roundToInt

@Composable
internal fun RoomVideoGrid(tiles: List<CallTile>, session: RoomSession, localLevel: Float) {
    val feeds by session.videos.collectAsState()
    val focused = tiles.firstOrNull { it.watch && it.focus }
    val shown = if (focused == null) tiles.filter { it.watch } else listOf(focused)
    if (shown.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxSize().padding(4.dp).clipToBounds()) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val columns = (1..shown.size).maxBy { cols ->
            val rows = (shown.size + cols - 1) / cols
            min(width.toFloat() / cols, height.toFloat() / rows * 16f / 9f)
        }
        val rows = (shown.size + columns - 1) / columns
        val gap = minOf(with(LocalDensity.current) { 4.dp.roundToPx() }, width / columns, height / rows)
        val cellWidth = (width - gap * (columns - 1)).toFloat() / columns
        val cellHeight = (height - gap * (rows - 1)).toFloat() / rows
        shown.forEachIndexed { index, tile -> key(tile.id) {
            val row = index / columns
            val rowSize = min(columns, shown.size - row * columns)
            val left = (columns - rowSize) * (cellWidth + gap) / 2f + (index % columns) * (cellWidth + gap)
            val top = row * (cellHeight + gap)
            val bounds = animateRectAsState(Rect(left, top, left + cellWidth, top + cellHeight),
                tween(200), label = "video tile")
            val name = if (tile.own) LocalChatProfile.current.name else org.debs.kalog.feature.chat.presentation.components.profileName(tile.user, tile.name)
            val label = if (tile.kind == "screen") name + " · " + chatLocalized("Screen", "Экран") else name
            val overlay = Color.Black.copy(alpha = .76f)
            val focusLabel = if (tile.focus) chatLocalized("Back to grid", "Вернуться к сетке")
                else chatLocalized("Enlarge", "Развернуть")
            Box(Modifier.offset { IntOffset(bounds.value.left.roundToInt(), bounds.value.top.roundToInt()) }
                .layout { measurable, available ->
                    val rect = bounds.value
                    val w = rect.width.roundToInt().coerceIn(0, available.maxWidth)
                    val h = rect.height.roundToInt().coerceIn(0, available.maxHeight)
                    val child = measurable.measure(Constraints.fixed(w, h))
                    layout(w, h) { child.place(0, 0) }
                }.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerLow)
                .clickable(onClickLabel = focusLabel) { session.focus(tile.id) }) {
                ParticipantVolumeMenu(tile.user, name, enabled = !tile.own, modifier = Modifier.fillMaxSize()) {
                    feeds[tile.id]?.let { feed -> key(feed) { feed.Draw(Modifier.fillMaxSize(), tile.own && tile.kind == "camera") } }
                    Surface(modifier = Modifier.align(Alignment.BottomStart).padding(6.dp),
                        shape = RoundedCornerShape(6.dp), color = overlay, contentColor = Color.White) {
                        Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            WorkspaceAvatar(tile.user, name, 24.dp, if (tile.own) localLevel else tile.voiceLevel)
                            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (shown.size > 1 || tile.focus) IconButton({ session.focus(tile.id) },
                        Modifier.align(Alignment.TopEnd).size(48.dp)) {
                        Box(Modifier.size(32.dp).background(overlay, MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
                            Icon(if (tile.focus) Icons.Default.FullscreenExit else Icons.Default.Fullscreen, focusLabel,
                                Modifier.size(20.dp), tint = Color.White)
                        }
                    }
                }
            }
        } }
    }
}
