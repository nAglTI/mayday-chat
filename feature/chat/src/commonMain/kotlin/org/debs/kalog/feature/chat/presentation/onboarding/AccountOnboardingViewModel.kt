package org.debs.kalog.feature.chat.presentation.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.debs.kalog.feature.chat.data.account.AccountBackupManager
import org.debs.kalog.feature.chat.data.crypto.ChatKeyStore
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.debs.kalog.feature.chat.domain.usecase.ClearAllChatDataUseCase
import org.debs.kalog.feature.chat.domain.usecase.EnsureSelfChatUseCase
import org.debs.kalog.feature.chat.domain.usecase.GetCurrentUserIdUseCase
import org.debs.kalog.feature.chat.presentation.text.uiText
import mayday_chat.feature.chat.generated.resources.Res
import mayday_chat.feature.chat.generated.resources.*

class AccountOnboardingViewModel(
    private val chatPreferencesDataSource: ChatPreferencesDataSource,
    private val accountBackupManager: AccountBackupManager,
    private val clearAllChatDataUseCase: ClearAllChatDataUseCase,
    private val getCurrentUserIdUseCase: GetCurrentUserIdUseCase,
    private val ensureSelfChatUseCase: EnsureSelfChatUseCase,
    private val chatKeyStore: ChatKeyStore,
) : ViewModel() {
    private val _state = MutableStateFlow(AccountOnboardingUiState())
    val state = _state.asStateFlow()

    init {
        checkAccount()
    }

    fun onEvent(event: AccountOnboardingEvent) {
        when (event) {
            AccountOnboardingEvent.CreateNewAccountClicked -> createNewAccount()
            AccountOnboardingEvent.ImportBackupClicked -> importBackup()
            is AccountOnboardingEvent.ImportPasswordChanged -> {
                _state.update {
                    it.copy(
                        importPassword = event.password,
                        error = null,
                        message = null,
                    )
                }
            }
        }
    }

    private fun checkAccount() {
        viewModelScope.launch {
            try {
                val completed = chatPreferencesDataSource.isAccountOnboardingCompleted()
                val hasLocalAccount = completed && hasLocalAccount()
                if (completed && !hasLocalAccount) {
                    chatPreferencesDataSource.setAccountOnboardingCompleted(false)
                }
                val pending = chatPreferencesDataSource.isAccountCreationPending()
                _state.update {
                    it.copy(
                        creationPending = pending,
                        isChecking = false,
                        isReady = completed && hasLocalAccount,
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _state.update { it.copy(isChecking = false, isReady = false) }
            }
        }
    }

    private fun createNewAccount() {
        val current = state.value
        if (current.isChecking || current.isReady || current.isCreating || current.isImporting) return
        _state.update { it.copy(isCreating = true, error = null, message = null) }

        viewModelScope.launch {
            try {
                if (!chatPreferencesDataSource.isAccountCreationPending()) {
                    clearAllChatDataUseCase()
                    chatPreferencesDataSource.markAccountCreationPending()
                    _state.update { it.copy(creationPending = true) }
                }
                check(!getCurrentUserIdUseCase().isNullOrBlank() && hasLocalAccount())
                ensureSelfChatUseCase()
                chatPreferencesDataSource.setAccountOnboardingCompleted(true)
                _state.update { it.copy(isCreating = false, creationPending = false, isReady = true) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                val message = creationFailureMessage()
                _state.update { it.copy(isCreating = false, error = message) }
            }
        }
    }

    private suspend fun creationFailureMessage() = try {
        when {
            !state.value.creationPending -> uiText(Res.string.could_not_prepare_new_account)
            !hasAccountKeys() -> uiText(Res.string.could_not_prepare_account_keys)
            chatKeyStore.currentUserId().isNullOrBlank() || chatKeyStore.serverPublicKey().isNullOrBlank() ->
                uiText(Res.string.account_registration_unconfirmed)
            else -> uiText(Res.string.could_not_finish_personal_chat)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        uiText(Res.string.could_not_prepare_account_keys)
    }

    private fun importBackup() {
        val current = state.value
        val password = current.importPassword
        if (password.isBlank() || current.isChecking || current.isReady || current.isImporting || current.isCreating) return
        _state.update { it.copy(isImporting = true, error = null, message = null) }

        viewModelScope.launch {
            try {
                val result = accountBackupManager.importAccountFromPicker(password)
                if (result == null) {
                    _state.update {
                        it.copy(
                            isImporting = false,
                            message = uiText(Res.string.import_cancelled),
                        )
                    }
                    return@launch
                }
                chatPreferencesDataSource.setAccountOnboardingCompleted(true)
                _state.update {
                    it.copy(
                        isImporting = false,
                        isReady = true,
                        message = if (result.deviceBoundPrivateKeyCount > 0) {
                            uiText(Res.string.imported_account_with_device_bound_warning, result.userId)
                        } else {
                            uiText(Res.string.imported_account, result.userId)
                        },
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                _state.update {
                    it.copy(
                        isImporting = false,
                        error = importBackupFailedMessage(),
                    )
                }
            }
        }
    }

    private suspend fun hasLocalAccount(): Boolean =
        !chatKeyStore.currentUserId().isNullOrBlank() && !chatKeyStore.serverPublicKey().isNullOrBlank() && hasAccountKeys()

    private suspend fun hasAccountKeys(): Boolean =
        !chatKeyStore.currentUserPublicKey().isNullOrBlank() && !chatKeyStore.currentUserPrivateKeyRef()?.serialize().isNullOrBlank()

    private companion object {
        private fun importBackupFailedMessage() = uiText(Res.string.could_not_import_backup)
    }
}
