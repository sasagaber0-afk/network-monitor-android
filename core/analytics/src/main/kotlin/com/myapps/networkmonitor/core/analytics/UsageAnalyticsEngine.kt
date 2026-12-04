package com.myapps.networkmonitor.core.analytics

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.myapps.networkmonitor.core.database.HourlyBucketSumRow
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import dagger.Module
import dagger.Provides
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

data class DailyUsagePoint(
    val dayLabel: String,
    val bytesIn: Long,
    val bytesOut: Long,
) {
    val totalBytes: Long get() = bytesIn + bytesOut
}

data class QuotaForecastSummary(
    val usedBytes: Long,
    val limitBytes: Long,
    val dailyAverageBytes: Double,
    val projectedCycleEndBytes: Long,
    val estimatedDaysUntilExhaustion: Double?,
    val willExceedQuota: Boolean,
)

@Singleton
class UsageAnalyticsEngine @Inject constructor(
    private val repository: NetworkDatabaseRepository,
) {
    suspend fun buildDailyUsageSeries(
        networkId: String?,
        daysBack: Int = 30,
        nowEpochSec: Long = Instant.now().epochSecond,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<DailyUsagePoint> = withContext(Dispatchers.IO) {
        val startSec = nowEpochSec - daysBack.coerceAtLeast(1) * 86_400L
        val rows = repository.queryHourlyBuckets(networkId, startSec, nowEpochSec)
        aggregateDaily(rows, zoneId)
    }

    suspend fun exportCsvReport(
        destFile: File,
        nowEpochSec: Long = Instant.now().epochSecond,
    ): Boolean = withContext(Dispatchers.IO) {
        destFile.outputStream().use { out ->
            repository.exportUsageCsv(out, nowEpochSec)
        }
        destFile.exists() && destFile.length() > 0L
    }

    suspend fun backupSqliteDatabase(context: Context, destFile: File): Boolean = withContext(Dispatchers.IO) {
        destFile.outputStream().use { out ->
            repository.backupSqlite(context, out)
        }
    }

    companion object {
        fun aggregateDaily(
            rows: List<HourlyBucketSumRow>,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): List<DailyUsagePoint> {
            val fmt = DateTimeFormatter.ISO_LOCAL_DATE.withZone(zoneId)
            val grouped = linkedMapOf<String, Pair<Long, Long>>()
            for (r in rows.sortedBy { it.bucketStart }) {
                val day = fmt.format(Instant.ofEpochSecond(r.bucketStart))
                val prev = grouped[day] ?: (0L to 0L)
                grouped[day] = (prev.first + r.bytesIn) to (prev.second + r.bytesOut)
            }
            return grouped.map { (day, pair) -> DailyUsagePoint(day, pair.first, pair.second) }
        }

        fun forecastCycle(
            usedBytes: Long,
            limitBytes: Long,
            elapsedCycleSeconds: Long,
            totalCycleSeconds: Long,
        ): QuotaForecastSummary {
            val elapsedDays = (elapsedCycleSeconds.coerceAtLeast(60L)) / 86_400.0
            val totalDays = (totalCycleSeconds.coerceAtLeast(86_400L)) / 86_400.0
            val avgDaily = usedBytes.toDouble() / elapsedDays
            val projected = (avgDaily * totalDays).roundToLong()
            val remainingBytes = (limitBytes - usedBytes).coerceAtLeast(0L)
            val daysUntilEmpty = if (avgDaily > 1.0 && limitBytes > 0L) remainingBytes / avgDaily else null
            return QuotaForecastSummary(
                usedBytes = usedBytes,
                limitBytes = limitBytes,
                dailyAverageBytes = avgDaily,
                projectedCycleEndBytes = projected,
                estimatedDaysUntilExhaustion = daysUntilEmpty,
                willExceedQuota = limitBytes > 0L && projected > limitBytes,
            )
        }
    }
}

@HiltWorker
class DatabasePruneWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val repository: NetworkDatabaseRepository,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result = runCatching {
        val retentionDays = inputData.getInt(KEY_RETENTION_DAYS, 90).coerceAtLeast(7)
        val cutoffSec = Instant.now().epochSecond - retentionDays * 86_400L
        repository.pruneOldData(cutoffSec)
        Result.success()
    }.getOrElse { Result.retry() }

    companion object {
        const val KEY_RETENTION_DAYS = "retention_days"
        const val WORK_NAME = "nm_database_prune"
    }
}

@Module
@InstallIn(SingletonComponent::class)
object AnalyticsModule {
    @Provides
    @Singleton
    fun provideUsageAnalyticsEngine(
        repository: NetworkDatabaseRepository,
    ): UsageAnalyticsEngine = UsageAnalyticsEngine(repository)
}
