package com.xiaoxi.mypush.sdk.internal

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.xiaoxi.mypush.sdk.MyPush

/**
 * Periodic WorkManager fallback worker that pulls unacknowledged messages from
 * `/api/v1/sdk/pull` and posts `/api/v1/sdk/ack`, guaranteeing zero message loss even if
 * an aggressive OEM ROM suspends the foreground WebSocket service during deep Doze.
 */
internal class PullSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (!MyPush.ensureRestored(applicationContext)) {
            return Result.success()
        }
        return runCatching {
            MyPush.pullAndProcessOffline()
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }
}
