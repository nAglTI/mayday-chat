package org.debs.kalog.feature.chat.presentation.media

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.awaitCancellation
import org.debs.kalog.feature.chat.data.notifications.ChatAlerts
import org.debs.kalog.feature.chat.domain.repository.ChatRepository
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.debs.kalog.core.network.config.mediaRoomsEnabled
import org.debs.kalog.feature.chat.data.media.ChannelDirectory
import org.debs.kalog.feature.chat.data.media.MediaRoomCatalog
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.domain.model.ChatParticipant
import org.debs.kalog.feature.chat.domain.usecase.GetChatParticipantsUseCase
import org.debs.kalog.feature.chat.data.media.VoiceRoom
import org.debs.kalog.feature.chat.data.remote.api.MediaHttpException
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.koin.compose.koinInject

@Composable
private fun ReadingChat(chatId: String) {
    if (!LocalWindowInfo.current.isWindowFocused) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val alerts = koinInject<ChatAlerts>()
    val chats = koinInject<ChatRepository>()
    LaunchedEffect(chatId, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            alerts.reading.value = chatId
            try {
                try {
                    chats.markRead(chatId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@repeatOnLifecycle
                }
                awaitCancellation()
            } finally {
                alerts.reading.compareAndSet(chatId, null)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ChatRoomWorkspace(
    chatId: String,
    title: String,
    available: Boolean,
    onBackToChats: () -> Unit,
    messages: @Composable (onRooms: (() -> Unit)?, onMembers: (() -> Unit)?) -> Unit,
) {
    if (!available) {
        messages(null, null)
        return
    }
    key(chatId) {
        val catalog = koinInject<MediaRoomCatalog>()
        val directory = koinInject<GetChatParticipantsUseCase>()
        val keys = koinInject<ChatKeyStore>()
        var people by remember { mutableStateOf<List<ChatParticipant>?>(null) }
        var rosterUnavailable by remember { mutableStateOf(false) }
        val voice = LocalVoiceNavigation.current
        val call = voice.joined?.takeIf { it.chat == chatId }
        val attendees = call?.attendees.orEmpty()
        DisposableEffect(voice, chatId) {
            voice.workspace = chatId
            onDispose { if (voice.workspace == chatId) voice.workspace = null }
        }
        var snapshot by remember { mutableStateOf<ChannelDirectory?>(null) }
        var fresh by remember { mutableStateOf(false) }
        var denied by remember { mutableStateOf(false) }
        var keyRevision by remember { mutableStateOf<String?>(null) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val rooms = snapshot?.rooms.orEmpty()
        val online = snapshot?.online?.takeIf { fresh }
        val profile = LocalChatProfile.current
        val profileDirectory = koinInject<org.debs.kalog.feature.chat.data.profile.ProfileStore>()
        val directoryView by profileDirectory.view.collectAsState()
        val known = remember(people) { people.orEmpty().associateBy { it.userId } }
        val members = remember(snapshot?.members, known, online, denied) {
            if (denied) emptyList() else (snapshot?.members?.map { id ->
                known[id] ?: ChatParticipant(id, id.take(8), false)
            } ?: people)?.sortedWith(compareByDescending<ChatParticipant> { online?.contains(it.userId) == true }
                .thenBy { it.displayName.lowercase() })
        }
        val active = call?.room
        var error by remember { mutableStateOf<String?>(null) }
        var loading by remember { mutableStateOf(true) }
        val disabled = denied || !mediaRoomsEnabled || snapshot?.mediaEnabled == false
        var revision by remember { mutableIntStateOf(0) }
        val drawer = rememberDrawerState(DrawerValue.Closed)
        var membersPanel by rememberSaveable { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val focus = LocalFocusManager.current
        fun openPanel(members: Boolean) {
            focus.clearFocus()
            membersPanel = members
            scope.launch { drawer.open() }
        }
        fun closePanel() {
            if (drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed || drawer.isAnimationRunning) {
                scope.launch { drawer.close() }
            }
        }
        val expanded = call?.expanded == true
        var create by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var name by remember { mutableStateOf("") }
        val drawerVisible = drawer.currentValue == DrawerValue.Open || drawer.targetValue == DrawerValue.Open || drawer.isAnimationRunning
        if (!drawerVisible && !expanded) ReadingChat(chatId)
        BackHandler(enabled = drawerVisible || (expanded && active != null)) {
            if (drawerVisible) closePanel() else call?.expanded = false
        }
        val loadError = chatLocalized("Could not load rooms", "Не удалось загрузить комнаты")
        val createError = chatLocalized("Could not create the room", "Не удалось создать комнату")
        LaunchedEffect(chatId, keys, revision) {
            keys.observeKeyRevision().collect { updated ->
                keyRevision = updated
                try {
                    people = directory(chatId).sortedBy { it.displayName.lowercase() }
                    rosterUnavailable = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    people = null
                    rosterUnavailable = true
                }
            }
        }
        LaunchedEffect(chatId, revision, keyRevision, lifecycle) {
            if (keyRevision == null) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                var cursor: String? = null
                try {
                    while (isActive) {
                        try {
                            val next = catalog.pollDirectory(chatId, cursor) ?: continue
                            snapshot = next
                            cursor = next.cursor
                            fresh = true
                            denied = false
                            error = null
                            loading = false
                            if (!next.mediaEnabled) create = false
                            voice.joined?.takeIf { joined -> joined.chat == chatId &&
                                (!next.mediaEnabled || next.rooms.none { it.id == joined.room.id }) }?.let(voice::leave)
                            continue
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (e is MediaHttpException && e.status == 403) {
                                denied = true
                                snapshot = null
                                voice.joined?.takeIf { it.chat == chatId }?.let(voice::leave)
                                create = false
                            }
                            error = loadError
                            loading = false
                            fresh = false
                            cursor = null
                        }
                        delay(if (denied) 25_000 else 3_000)
                    }
                } finally {
                    fresh = false
                }
            }
        }
        LaunchedEffect(chatId, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                snapshotFlow { snapshot?.takeIf { fresh && it.mediaEnabled }?.let { it.cursor to keyRevision } }
                    .filterNotNull().collect {
                        while (fresh) {
                            try {
                                catalog.shareDescriptions(chatId)
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                delay(25_000)
                            }
                        }
                    }
            }
        }
        val roomRosters = remember(rooms, known, active?.id, attendees, fresh, denied, profile, directoryView) {
            val local = attendees.associateBy { it.user }
            rooms.associate { room ->
                val roster = if (fresh) room.occupants.map { occupant ->
                    val peer = local[occupant.user]?.takeIf { active?.id == room.id }
                    val name = if (occupant.user == profile.id) profile.name else
                        directoryView.contacts[occupant.user]?.name ?: known[occupant.user]?.displayName?.takeIf { it.isNotBlank() } ?: peer?.name ?: occupant.user
                    VoiceAttendee(occupant.user, name, peer?.voiceLevel ?: 0f, occupant.sharing)
                } else if (active?.id == room.id && !denied) attendees else emptyList()
                room.id to roster.sortedBy { it.name.lowercase() }
            }
        }
        val inVoice = remember(roomRosters) {
            roomRosters.values.flatten().associateBy { it.user }
        }
        val join: (VoiceRoom) -> Unit = { room ->
            voice.join(chatId, title, room)
            focus.clearFocus()
            closePanel()
        }
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
            val workspaceWidth = maxWidth
            val workspaceHeight = maxHeight
            val wide = maxWidth >= 740.dp && maxHeight >= 480.dp
            val right = wide && maxWidth >= 960.dp && !expanded
            val sidebar = 208.dp
            val memberWidth = 196.dp
            val docked = wide && !expanded
            val compactHeight = minOf(if (wide) 202.dp else 120.dp, maxHeight)
            val drawerWidth = if (maxWidth <= 480.dp) maxWidth else minOf(360.dp, maxWidth)
            LaunchedEffect(wide, right, membersPanel) {
                if (if (membersPanel) right else wide) drawer.snapTo(DrawerValue.Closed)
            }
            val panel: @Composable (Modifier, Boolean) -> Unit = { modifier, modal ->
                Column(modifier.background(MaterialTheme.colorScheme.background)
                    .padding(horizontal = 10.dp, vertical = if (modal) 8.dp else 16.dp)) {
                    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onBackToChats) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, chatLocalized("Back to chats", "К списку чатов"))
                        }
                        Text(title, modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (modal) IconButton(onClick = ::closePanel) {
                            Icon(Icons.Default.Close, chatLocalized("Close channels", "Закрыть список каналов"))
                        }
                    }
                    Text(chatLocalized("Text channel", "Текстовый канал"), Modifier.padding(start = 9.dp),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp).clip(MaterialTheme.shapes.small)
                        .background(if (!expanded) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                        .clickable(role = Role.Button) { closePanel(); call?.expanded = false }
                        .heightIn(min = if (modal) 48.dp else 0.dp).padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
                        val ink = if (!expanded) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onBackground
                        Icon(Icons.Default.Tag, null, Modifier.size(19.dp), tint = ink)
                        Spacer(Modifier.width(9.dp))
                        Text(chatLocalized("General chat", "Общий чат"), color = ink, fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth().padding(start = 9.dp, top = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(chatLocalized("Voice rooms", "Голосовые комнаты"), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        IconButton({ name = ""; error = null; create = true }, enabled = !disabled && fresh) {
                            Icon(Icons.Default.Add, chatLocalized("Create voice room", "Создать голосовую комнату"), Modifier.size(18.dp))
                        }
                    }
                    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(rooms, key = { it.id }) { room ->
                            val selected = active?.id == room.id
                            val rowColor by animateColorAsState(
                                if (selected && expanded) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                                tween(160), label = "active room")
                            Column(Modifier.fillMaxWidth().animateContentSize(tween(160))) {
                                Row(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                                    .background(rowColor)
                                    .clickable(role = Role.Button) { join(room) }
                                    .heightIn(min = if (modal) 48.dp else 0.dp).padding(horizontal = 9.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.AutoMirrored.Filled.VolumeUp, null, Modifier.size(18.dp),
                                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(Modifier.width(9.dp))
                                    Text(room.title ?: (chatLocalized("Room ", "Комната ") + room.id.take(8)),
                                        Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (selected && expanded) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onBackground)
                                    if (fresh && room.screenShares > 0 && !selected) LiveScreenBadge()
                                    if (fresh && room.participants > 0) Text(room.participants.toString(),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                roomRosters[room.id].orEmpty().forEach { person ->
                                    ParticipantVolumeMenu(person.user, person.name, enabled = known[person.user]?.isCurrentUser != true) {
                                        Row(Modifier.fillMaxWidth().padding(start = 32.dp, top = 2.dp, bottom = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically) {
                                            WorkspaceAvatar(person.user,person.name,20.dp,person.voiceLevel)
                                            Spacer(Modifier.width(3.dp))
                                            Box(Modifier.weight(1f)) {
                                                Text(person.name, Modifier.padding(horizontal = 5.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium,
                                                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            if (person.sharing) LiveScreenBadge()
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else if (error == null && (disabled || rooms.isEmpty())) Text(
                                if (disabled) chatLocalized("Voice rooms are disabled", "Голосовые комнаты отключены")
                                else chatLocalized("No voice rooms yet", "Голосовых комнат пока нет"),
                                Modifier.padding(9.dp), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            error?.let { reason ->
                                Text(reason, Modifier.padding(horizontal = 9.dp), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                                TextButton({ revision++ }) { Text(chatLocalized("Retry", "Повторить")) }
                            }
                        }
                    }
                    if (docked && active != null) Spacer(Modifier.height(compactHeight))
                }
            }
            WorkspaceDrawer(drawer, membersPanel, !wide, !right, drawerWidth, ::openPanel, ::closePanel, panel = {
                if (membersPanel) ChannelMembers(members, online, inVoice, denied || (members == null && rosterUnavailable), { revision++ }, Modifier.fillMaxSize(), ::closePanel)
                else panel(Modifier.fillMaxSize(), true)
            }) {
                Row(Modifier.fillMaxSize()) {
                    if (wide) {
                        panel(Modifier.width(sidebar).fillMaxHeight(), false)
                        VerticalDivider()
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (active != null && !wide) Spacer(Modifier.height(compactHeight))
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            messages(if (wide) null else ({ openPanel(members = false) }),
                                if (right) null else ({ openPanel(members = true) }))
                        }
                    }
                    if (right) {
                        VerticalDivider()
                        ChannelMembers(members, online, inVoice, denied || (members == null && rosterUnavailable), { revision++ }, Modifier.width(memberWidth).fillMaxHeight())
                    }
                }
                call?.let { joined ->
                    val room = joined.room
                    val expansion by animateFloatAsState(if (expanded) 1f else 0f, tween(200), label = "voice panel")
                    val fullStart = if (wide) sidebar else 0.dp
                    val x = fullStart * expansion
                    val y = lerp(if (wide) workspaceHeight - compactHeight else 0.dp, 0.dp, expansion)
                    val width = lerp(if (wide) sidebar else workspaceWidth, workspaceWidth - fullStart, expansion)
                    Column(Modifier.align(Alignment.TopStart).offset(x, y).size(width, lerp(compactHeight, workspaceHeight, expansion))
                        .clipToBounds().background(MaterialTheme.colorScheme.surface).pointerInput(Unit) {}) {
                        Row(Modifier.fillMaxWidth().height(lerp(40.dp, 56.dp, expansion))
                            .padding(horizontal = lerp(6.dp, 10.dp, expansion)),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (expanded && !wide) IconButton({ openPanel(members = false) }) {
                                Icon(Icons.Default.Menu, chatLocalized("Channels", "Каналы чата"))
                            } else Icon(Icons.AutoMirrored.Filled.VolumeUp, null, Modifier.size(if (expanded) 22.dp else 16.dp),
                                tint = MaterialTheme.colorScheme.primary)
                            Text(room.title ?: chatLocalized("Voice room", "Голосовая комната"), Modifier.weight(1f), maxLines = 1,
                                color = MaterialTheme.colorScheme.onSurface, overflow = TextOverflow.Ellipsis,
                                style = if (expanded) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge)
                            if (expanded) {
                                IconButton({ openPanel(members = true) }) {
                                    Icon(Icons.Default.Groups, chatLocalized("Channel members", "Участники канала"))
                                }
                                if (wide) TextButton({ joined.expanded = false }) {
                                    Icon(Icons.Default.Tag, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(chatLocalized("Chat", "Чат"))
                                } else IconButton({ joined.expanded = false }) {
                                    Icon(Icons.Default.Tag, chatLocalized("General chat", "Общий чат"))
                                }
                            } else IconButton({ focus.clearFocus(); joined.expanded = true }, Modifier.size(36.dp)) {
                                Icon(Icons.Default.OpenInFull, chatLocalized("Expand call", "Развернуть звонок"), Modifier.size(16.dp))
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Box(Modifier.fillMaxWidth().weight(1f)) {
                            joined.panel?.invoke(false)
                        }
                    }
                }
            }
        }
        if (create) AlertDialog(
            onDismissRequest = { if (!saving) create = false },
            title = { Text(chatLocalized("Create voice room", "Создать голосовую комнату")) },
            text = { OutlinedTextField(name, { if (it.encodeToByteArray().size <= 96) name = it }, singleLine = true,
                label = { Text(chatLocalized("Room name", "Название комнаты")) }, enabled = !saving) },
            confirmButton = { TextButton(enabled = name.isNotBlank() && !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        catalog.create(chatId, name)
                        create = false
                        revision++
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { create = false; error = createError }
                    finally { saving = false }
                }
            }) { Text(chatLocalized("Create", "Создать")) } },
            dismissButton = { TextButton({ create = false }, enabled = !saving) { Text(chatLocalized("Cancel", "Отмена")) } },
        )
    }
}
