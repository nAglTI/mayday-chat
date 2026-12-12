package org.debs.kalog.feature.chat.presentation.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.profile.*
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.debs.kalog.feature.chat.presentation.media.WorkspaceAvatar
import org.debs.kalog.feature.chat.presentation.platform.pickFileAttachment
import org.koin.compose.koinInject

@Composable
internal fun ProfileSettings() {
    val store = koinInject<ProfileStore>()
    val exchange = koinInject<ProfileExchange>()
    val avatars = koinInject<AvatarManager>()
    val view by store.view.collectAsState()
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val failed = chatLocalized("Could not save your profile. Check the connection and try again.",
        "Не удалось сохранить профиль. Проверьте соединение и попробуйте ещё раз.")
    val invalidImage = chatLocalized("Choose a JPEG, PNG or GIF up to 4 MB. Animated images can have up to 120 frames.",
        "Выберите JPEG, PNG или GIF до 4 МБ. Для анимации допустимо до 120 кадров.")
    fun save(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: IllegalArgumentException) { problem = invalidImage }
            catch (_: Exception) { problem = failed }
            finally { busy = false }
        }
    }
    LaunchedEffect(view.account) {
        try { store.own(); avatars.recover() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = failed }
    }
    val audiences = mapOf(ProfileAudience.Everyone to chatLocalized("Everyone", "Всем"),
        ProfileAudience.Friends to chatLocalized("Friends", "Друзьям"),
        ProfileAudience.Nobody to chatLocalized("Nobody", "Никому"))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WorkspaceAvatar(view.account, view.own.nickname, 44.dp)
            TextButton(enabled = !busy, onClick = { save { pickFileAttachment()?.let { avatars.replace(it) } } }) {
                Text(chatLocalized("Choose avatar", "Выбрать аватар"))
            }
            if (view.own.avatar != null) TextButton(enabled = !busy, onClick = { save { avatars.replace(null) } }) {
                Text(chatLocalized("Remove", "Удалить"))
            }
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(chatLocalized("Share my nickname and avatar", "Кому показывать ник и аватар"), Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium)
            Box {
                OutlinedButton(enabled = !busy, onClick = { menu = true }) { Text(audiences.getValue(view.audience)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    audiences.forEach { (audience, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; save { exchange.setAudience(audience) } })
                    }
                }
            }
        }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
internal fun ProfileFriendApproval(chat: String) {
    val store = koinInject<ProfileStore>()
    val exchange = koinInject<ProfileExchange>()
    val scope = rememberCoroutineScope()
    var approved by remember(chat) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(chat) { approved = store.own().directChats.containsKey(chat) }
    if (approved == false) TextButton(modifier = Modifier.padding(horizontal = 16.dp), onClick = {
        scope.launch { exchange.approve(chat); approved = store.own().directChats.containsKey(chat) }
    }) { Text(chatLocalized("Confirm this personal chat for profile sharing", "Подтвердить личный чат для обмена профилями")) }
}
