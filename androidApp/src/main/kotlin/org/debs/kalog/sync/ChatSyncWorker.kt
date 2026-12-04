package org.debs.kalog.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import org.debs.kalog.feature.chat.data.preferences.ChatPreferencesDataSource
import org.debs.kalog.feature.chat.domain.model.ChatSyncOutcome
import org.debs.kalog.feature.chat.domain.usecase.RunBackgroundChatSyncOnceUseCase
import org.koin.core.context.GlobalContext

class ChatSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        ChatNotificationChannels.ensureCreated(applicationContext)
        return try {
            val koin = GlobalContext.get()
            val preferences = koin.get<ChatPreferencesDataSource>()
            if (!preferences.isAccountOnboardingCompleted()) {
                return Result.success()
            }

            when (val outcome = koin.get<RunBackgroundChatSyncOnceUseCase>().invoke()) {
                is ChatSyncOutcome.Success -> {
                    ChatNotificationPresenter(applicationContext).show(outcome)
                    Result.success()
                }
                ChatSyncOutcome.Offline -> Result.retry()
                ChatSyncOutcome.SecureStorageLocked -> Result.success()
                is ChatSyncOutcome.Failed -> Result.retry()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}
