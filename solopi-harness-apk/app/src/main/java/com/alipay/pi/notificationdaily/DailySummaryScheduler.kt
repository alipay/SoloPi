package com.alipay.pi.notificationdaily

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class DailySummaryScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: DailyNotificationSettingsRepository,
) {
    private val mutex = Mutex()

    suspend fun reschedule() = withContext(Dispatchers.IO) { mutex.withLock {
            val work = WorkManager.getInstance(context)
            if (!settings.ensureEnabledSince().enabled) {
                work.cancelUniqueWork(PERIODIC).result.get()
                work.cancelUniqueWork(MAINTENANCE).result.get()
                return@withLock
            }
            val periodic = PeriodicWorkRequestBuilder<DailySummaryWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().build()).build()
            work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic).result.get()
            work.enqueueUniqueWork(MAINTENANCE, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<DailySummaryWorker>().build()).result.get()
    } }

    fun requestNow() = enqueueDate(LocalDate.now().toString())

    fun retry(date: String) {
        val parsed = runCatching { LocalDate.parse(date) }.getOrNull() ?: return
        enqueueDate(parsed.toString())
    }

    private fun enqueueDate(date: String) {
        WorkManager.getInstance(context).enqueueUniqueWork("daily-summary-$date", ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<DailySummaryWorker>().setInputData(workDataOf("date" to date)).build())
    }

    companion object {
        private const val PERIODIC = "daily-summary-periodic"
        private const val MAINTENANCE = "daily-summary-maintenance"
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DailySummaryEntryPoint {
    fun dailySummaryService(): DailySummaryService
    fun dailySummaryScheduler(): DailySummaryScheduler
}

class DailySummaryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val service = EntryPointAccessors.fromApplication(applicationContext, DailySummaryEntryPoint::class.java)
            .dailySummaryService()
        return try {
            service.run(inputData.getString("date"))
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }
}

class DailySummaryClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                EntryPointAccessors.fromApplication(context.applicationContext, DailySummaryEntryPoint::class.java)
                    .dailySummaryScheduler().reschedule()
            } finally { pending.finish() }
        }
    }
}
