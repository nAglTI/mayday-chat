package org.debs.kalog.feature.chat.data.preferences

import kotlinx.coroutines.flow.Flow

interface ChatPreferencesDataSource {
    fun observeLastOpenedChatId(): Flow<String?>

    suspend fun currentOpenedChatId(): String?

    suspend fun saveLastOpenedChatId(chatId: String)

    suspend fun clearLastOpenedChatId()

    suspend fun getLastPollTimestamp(): String?

    suspend fun saveLastPollTimestamp(timestamp: String)

    suspend fun clearLastPollTimestamp()

    fun observeNickname(): Flow<String>

    suspend fun getNickname(): String

    suspend fun saveNickname(nickname: String)

    suspend fun getUserNickname(userId: String): String?

    suspend fun saveUserNickname(userId: String, nickname: String)

    suspend fun getChatTitle(chatId: String): String?

    suspend fun saveChatTitle(chatId: String, title: String)

    suspend fun clearAll()

    suspend fun isDebugModeEnabled(): Boolean

    suspend fun setDebugModeEnabled(enabled: Boolean)

    suspend fun getMediaCacheRetentionDays(): Int

    suspend fun saveMediaCacheRetentionDays(days: Int)

    fun observeThemeMode(): Flow<AppThemeMode>

    suspend fun getThemeMode(): AppThemeMode

    suspend fun saveThemeMode(themeMode: AppThemeMode)

    fun observeDesktopAutostartEnabled(): Flow<Boolean>

    suspend fun isDesktopAutostartEnabled(): Boolean

    suspend fun setDesktopAutostartEnabled(enabled: Boolean)

    suspend fun isAccountCreationPending(): Boolean = false

    suspend fun markAccountCreationPending() = setAccountOnboardingCompleted(false)

    suspend fun isAccountOnboardingCompleted(): Boolean

    suspend fun setAccountOnboardingCompleted(completed: Boolean)
}
