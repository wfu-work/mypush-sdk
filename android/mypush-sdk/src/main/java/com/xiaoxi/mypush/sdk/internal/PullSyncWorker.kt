package com.xiaoxi.mypush.sdk.internal

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.xiaoxi.mypush.sdk.MyPush
import kotlinx.coroutines.CancellationException

/**
 * Periodic WorkManager fallback worker that pulls unacknowledged messages from
 * `/api/v1/sdk/pull` and posts `/api/v1/sdk/ack`. Each run is bounded. Ask
 * WorkManager for a continuation when the last page still has a backlog.
 */
internal class PullSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!MyPush.ensureRestored(applicationContext)) {
            return Result.success()
        }
        return try {
            if (MyPush.syncOfflinePages().more) Result.retry() else Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
