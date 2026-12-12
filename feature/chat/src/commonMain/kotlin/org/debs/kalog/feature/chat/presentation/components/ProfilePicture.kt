package org.debs.kalog.feature.chat.presentation.components

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.profile.AvatarFiles
import org.debs.kalog.feature.chat.data.profile.ProfileStore
import org.debs.kalog.feature.chat.localization.chatLocalized
import org.koin.compose.koinInject

@Composable
internal fun profileName(user: String, fallback: String): String {
    val directory = koinInject<ProfileStore>()
    val view by directory.view.collectAsState()
    return if (view.account == user) view.own.nickname.ifBlank { fallback }
    else view.contacts[user]?.name ?: fallback.ifBlank { user }
}

@Composable
internal fun ProfilePicture(user: String, modifier: Modifier) {
    val directory = koinInject<ProfileStore>()
    val files = koinInject<AvatarFiles>()
    val view by directory.view.collectAsState()
    val ref = (if (view.account == user) view.own.avatar else view.contacts[user]?.avatar) ?: return
    key(ref) {
        val bytes by produceState<ByteArray?>(null, ref) {
            try { value = files.load(ref) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
        bytes?.let { NativeProfilePicture(it, modifier) }
    }
}

@Composable
internal expect fun NativeProfilePicture(bytes: ByteArray, modifier: Modifier)

@Composable
internal fun AliasDialog(user: String, close: () -> Unit) {
    val store = koinInject<ProfileStore>()
    val scope = rememberCoroutineScope()
    var name by remember(user) { mutableStateOf(store.view.value.contacts[user]?.alias.orEmpty()) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text(chatLocalized("Local name", "Локальное имя")) },
        text = {
            OutlinedTextField(value = name, onValueChange = { name = it.take(80) }, singleLine = true,
                label = { Text(chatLocalized("Only visible to you", "Видно только вам")) },
                isError = error, supportingText = if (error) ({ Text(chatLocalized("Could not save", "Не удалось сохранить")) }) else null)
        }, confirmButton = {
            TextButton(onClick = { scope.launch {
                try { store.alias(user, name); close() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = true }
            } }) { Text(chatLocalized("Save", "Сохранить")) }
        }, dismissButton = { TextButton(onClick = close) { Text(chatLocalized("Cancel", "Отмена")) } })
}
