package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun WorkspaceDrawer(
    state: DrawerState,
    members: Boolean,
    canOpenRooms: Boolean,
    canOpenMembers: Boolean,
    width: Dp,
    onOpen: (members: Boolean) -> Unit,
    onClose: () -> Unit,
    panel: @Composable () -> Unit,
    content: @Composable BoxScope.() -> Unit,
) {
    val direction = LocalLayoutDirection.current
    val drawerDirection = if (!members) direction else if (direction == LayoutDirection.Ltr) LayoutDirection.Rtl else LayoutDirection.Ltr
    val visible = state.currentValue == DrawerValue.Open || state.targetValue == DrawerValue.Open || state.isAnimationRunning
    val open by rememberUpdatedState(onOpen)
    CompositionLocalProvider(LocalLayoutDirection provides drawerDirection) {
        ModalNavigationDrawer(
            drawerState = state,
            gesturesEnabled = visible,
            modifier = Modifier.onPreviewKeyEvent {
                if (visible && it.key == Key.Escape && it.type == KeyEventType.KeyDown) {
                    onClose()
                    true
                } else false
            },
            drawerContent = {
                ModalDrawerSheet(Modifier.width(width).fillMaxHeight(), windowInsets = WindowInsets(0)) {
                    CompositionLocalProvider(LocalLayoutDirection provides direction) {
                        if (visible) panel()
                    }
                }
            },
        ) {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                val gestures = Modifier.pointerInput(visible, canOpenRooms, canOpenMembers, direction) {
                    if (visible || (!canOpenRooms && !canOpenMembers)) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.type != PointerType.Touch) return@awaitEachGesture
                        val edge = minOf(24.dp.toPx(), size.width / 3f)
                        val fromLeft = down.position.x <= edge
                        if (!fromLeft && down.position.x < size.width - edge) return@awaitEachGesture
                        val fromMembers = fromLeft == (direction == LayoutDirection.Rtl)
                        if ((fromMembers && !canOpenMembers) || (!fromMembers && !canOpenRooms)) return@awaitEachGesture
                        val threshold = maxOf(20.dp.toPx(), viewConfiguration.touchSlop * 2)
                        do {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed || change.isConsumed) break
                            val delta = change.position - down.position
                            if (abs(delta.y) > viewConfiguration.touchSlop && abs(delta.y) >= abs(delta.x)) break
                            if ((if (fromLeft) delta.x else -delta.x) > threshold) {
                                change.consume()
                                open(fromMembers)
                                break
                            }
                        } while (true)
                    }
                }
                Box(Modifier.fillMaxSize().then(if (visible) Modifier.clearAndSetSemantics {} else gestures), content = content)
            }
        }
    }
}
