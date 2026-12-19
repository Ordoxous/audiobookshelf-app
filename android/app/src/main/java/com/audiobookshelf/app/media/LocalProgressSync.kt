package com.audiobookshelf.app.media

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.audiobookshelf.app.device.DeviceManager
import com.audiobookshelf.app.managers.DbManager
import com.audiobookshelf.app.plugins.AbsLogger
import com.audiobookshelf.app.server.ApiHandler
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Syncs downloaded-item progress with the server without the app UI: pulls newer server progress
 * into local progress, then sends playback sessions saved while offline (e.g. listening in the car).
 * Used by the player service and by [LocalProgressSyncWorker], which runs once a network is
 * available even when the app is closed.
 */
object LocalProgressSync {
  private const val tag = "LocalProgressSync"
  private const val WORK_NAME = "local-progress-sync"
  private val running = AtomicBoolean(false)

  /** Returns false when saved sessions could not be sent (so the worker retries) */
  suspend fun sync(apiHandler: ApiHandler): Boolean {
    val config = DeviceManager.serverConnectionConfig
      ?: DeviceManager.deviceData.lastServerConnectionConfigId?.let { id ->
        DeviceManager.deviceData.serverConnectionConfigs.find { it.id == id }
      }
      ?: return true // logged out / offline mode: nothing to sync to
    if (DeviceManager.serverConnectionConfig == null) DeviceManager.serverConnectionConfig = config
    if (!running.compareAndSet(false, true)) return true // another sync is running

    try {
      suspendCoroutine { cont -> apiHandler.syncLocalMediaProgressForUser { cont.resume(Unit) } }

      val savedSessions = DeviceManager.dbManager.getPlaybackSessions()
        .filter { it.serverConnectionConfigId == config.id }
      if (savedSessions.isEmpty()) return true

      val sent = suspendCoroutine { cont ->
        apiHandler.sendSyncLocalSessions(savedSessions) { success, errorMsg ->
          if (!success) AbsLogger.error(tag, "sync: Failed to send local sessions ($errorMsg)")
          cont.resume(success)
        }
      }
      if (sent) {
        AbsLogger.info(tag, "sync: Sent ${savedSessions.size} saved local sessions")
        savedSessions.forEach { DeviceManager.dbManager.removePlaybackSession(it.id) }
      }
      return sent
    } finally {
      running.set(false)
    }
  }

  /** Sends unsent sessions once a network is available (kept if already scheduled) */
  fun schedule(context: Context) {
    val request = OneTimeWorkRequestBuilder<LocalProgressSyncWorker>()
      .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
      .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
      .build()
    WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
  }
}

class LocalProgressSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    DbManager.initialize(applicationContext)
    val sent = LocalProgressSync.sync(ApiHandler(applicationContext))
    return when {
      sent -> Result.success()
      runAttemptCount < 8 -> Result.retry() // e.g. on mobile data and the server is only reachable at home
      else -> Result.failure()
    }
  }
}
