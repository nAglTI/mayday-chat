package org.debs.kalog.feature.chat.presentation.chatlist

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.debs.kalog.core.network.config.mediaRoomsEnabled
import org.debs.kalog.feature.chat.data.media.MediaRoomCatalog
import org.debs.kalog.feature.chat.data.media.VoiceRoomActivity
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException
import org.koin.compose.koinInject
import mayday_chat.feature.chat.generated.resources.Res
import mayday_chat.feature.chat.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import org.debs.kalog.feature.chat.presentation.components.ChatTypeSelectionDialog
import org.debs.kalog.feature.chat.presentation.components.UuidInputDialog
import org.debs.kalog.feature.chat.presentation.koinLifecycleViewModel

@Composable
fun ChatListRoute(
    viewModelKey: String,
    onChatSelected: (String) -> Unit,
    onSettingsClick: () -> Unit,
) {
    val viewModel = koinLifecycleViewModel<ChatListViewModel>(key = viewModelKey)
    val state by viewModel.state.collectAsState()
    val catalog = if (mediaRoomsEnabled && state.items.isNotEmpty()) koinInject<MediaRoomCatalog>() else null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var activity by remember(viewModelKey) { mutableStateOf(emptyMap<String, List<VoiceRoomActivity>>()) }
    LaunchedEffect(viewModelKey, lifecycle, catalog) {
        activity = emptyMap()
        if (catalog != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                while (isActive) {
                    var refresh = 12_000L
                    try {
                        activity = catalog.activity()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        activity = emptyMap()
                        if (e is MediaHttpException && e.status == 404) refresh = 60_000L
                    }
                    delay(refresh)
                }
            } finally { activity = emptyMap() }
        }
    }
    var isCreateTypeDialogVisible by rememberSaveable { mutableStateOf(false) }
    var isCreatePersonalChatDialogVisible by rememberSaveable { mutableStateOf(false) }
    var targetUserUuid by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(viewModel) {
        viewModel.effect.collect { effect ->
            when (effect) {
                is ChatListEffect.NavigateToChat -> {
                    isCreateTypeDialogVisible = false
                    isCreatePersonalChatDialogVisible = false
                    targetUserUuid = ""
                    onChatSelected(effect.chatId)
                }
            }
        }
    }

    if (isCreateTypeDialogVisible) {
        ChatTypeSelectionDialog(
            onDismiss = { isCreateTypeDialogVisible = false },
            onCreatePersonalChat = {
                isCreateTypeDialogVisible = false
                isCreatePersonalChatDialogVisible = true
            },
            onCreateGroupChat = {
                isCreateTypeDialogVisible = false
                viewModel.onEvent(ChatListEvent.CreateGroupChatClicked)
            },
            isProcessing = state.isCreatingChat,
        )
    }

    if (isCreatePersonalChatDialogVisible) {
        UuidInputDialog(
            title = stringResource(Res.string.create_personal_chat),
            value = targetUserUuid,
            confirmLabel = stringResource(Res.string.create_chat),
            onValueChange = { targetUserUuid = it },
            onDismiss = {
                isCreatePersonalChatDialogVisible = false
                targetUserUuid = ""
            },
            onConfirm = {
                viewModel.onEvent(ChatListEvent.CreateChatConfirmed(targetUserUuid))
            },
            isProcessing = state.isCreatingChat,
        )
    }

    ChatListScreen(
        state = state.copy(items = state.items.map { item ->
            val rooms = activity[item.id]
            if (rooms.isNullOrEmpty()) item else item.copy(activeVoiceRooms = rooms.size,
                voiceParticipants = rooms.sumOf { it.participants }, screenShares = rooms.sumOf { it.screenShares })
        }),
        onChatClick = { chatId ->
            viewModel.onEvent(ChatListEvent.ChatClicked(chatId))
        },
        onCreateChatClick = {
            isCreateTypeDialogVisible = true
        },
        onSettingsClick = onSettingsClick,
    )
}
