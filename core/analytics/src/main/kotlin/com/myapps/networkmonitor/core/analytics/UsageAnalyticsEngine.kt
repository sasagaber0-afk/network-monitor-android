package com.myapps.networkmonitor.core.analytics

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.myapps.networkmonitor.core.database.HourlyBucketSumRow
import com.myapps.networkmonitor.core.database.HourlyUsageDelta
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.model.AnalyticsTimeRange
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkTransportType
import dagger.Module
import dagger.Provides
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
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

data class HourlyUsagePoint(
    val hourStartEpochSec: Long,
    val hourLabel: String,
    val bytesIn: Long,
    val bytesOut: Long,
) {
    val totalBytes: Long get() = bytesIn + bytesOut
}

data class NetworkBreakdownItem(
    val networkId: String,
    val displayName: String,
    val connectionType: ConnectionType,
    val bytesIn: Long,
    val bytesOut: Long,
    val sharePct: Double,
) {
    val totalBytes: Long get() = bytesIn + bytesOut
}

data class AnalyticsQuery(
    val timeRange: AnalyticsTimeRange = AnalyticsTimeRange.TODAY,
    val networkId: String? = null, // null = All Networks
    val connectionType: ConnectionType? = null,
    val customStartEpochSec: Long? = null,
    val customEndEpochSec: Long? = null,
)

data class ResolvedTimeBounds(
    val startEpochSec: Long,
    val endEpochSec: Long,
    val prevStartEpochSec: Long?,
    val prevEndEpochSec: Long?,
    val preferHourlyGranularity: Boolean,
)

data class AnalyticsPeriodReport(
    val query: AnalyticsQuery,
    val startEpochSec: Long,
    val endEpochSec: Long,
    val totalBytesIn: Long,
    val totalBytesOut: Long,
    val previousPeriodTotalBytes: Long?,
    val deltaVsPreviousBytes: Long?,
    val deltaVsPreviousPct: Double?,
    val dailyAverageBytes: Double,
    val dailySeries: List<DailyUsagePoint>,
    val hourlySeries: List<HourlyUsagePoint>,
    val networkBreakdown: List<NetworkBreakdownItem>,
    val peakDay: DailyUsagePoint?,
    val peakHour: HourlyUsagePoint?,
    val measurementQuality: MeasurementQuality,
    val preferHourlyGranularity: Boolean,
) {
    val totalBytes: Long get() = totalBytesIn + totalBytesOut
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

    suspend fun queryReport(
        query: AnalyticsQuery,
        uncommittedDeltas: List<HourlyUsageDelta> = emptyList(),
        nowEpochSec: Long = Instant.now().epochSecond,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): AnalyticsPeriodReport = withContext(Dispatchers.IO) {
        val earliestEpoch = if (query.timeRange == AnalyticsTimeRange.ALL_TIME) {
            val minDaily = repository.db.networkUsageDailyDao().earliestDayEpoch(query.networkId)
            val minNet = repository.db.networkDao().getAll()
                .filter { query.networkId == null || it.id == query.networkId }
                .minOfOrNull { it.firstSeen } ?: nowEpochSec
            listOf(minDaily, minNet).filter { it > 0L }.minOrNull() ?: nowEpochSec
        } else {
            null
        }

        val bounds = resolveTimeBounds(
            range = query.timeRange,
            nowEpochSec = nowEpochSec,
            zoneId = zoneId,
            customStartEpochSec = query.customStartEpochSec,
            customEndEpochSec = query.customEndEpochSec,
            earliestRecordedEpochSec = earliestEpoch,
        )
        val connFilter = query.connectionType?.wireValue

        val hourlyRowsRaw = repository.db.usageHourlyDao().queryBuckets(
            networkId = query.networkId,
            sinceEpochSec = bounds.startEpochSec,
            untilEpochSec = bounds.endEpochSec,
            connectionType = connFilter,
        )
        val matchingUncommitted = uncommittedDeltas.filter { delta ->
            (query.networkId == null || delta.networkId == query.networkId) &&
                (connFilter == null || delta.connectionType == connFilter) &&
                delta.bucketStartEpochSec in bounds.startEpochSec..bounds.endEpochSec
        }

        val mergedHourly = mergeHourlyWithUncommitted(hourlyRowsRaw, matchingUncommitted)
        val hourlySeries = aggregateHourly(mergedHourly, zoneId)

        val sinceDayStart = Instant.ofEpochSecond(bounds.startEpochSec).atZone(zoneId).toLocalDate()
            .atStartOfDay(zoneId).toEpochSecond()
        val untilDayStart = Instant.ofEpochSecond(bounds.endEpochSec).atZone(zoneId).toLocalDate()
            .atStartOfDay(zoneId).toEpochSecond()
        val dailyRowsRaw = repository.db.networkUsageDailyDao().queryDaily(
            networkId = query.networkId,
            connectionType = connFilter,
            sinceDayStartEpoch = sinceDayStart,
            untilDayStartEpoch = untilDayStart,
        )
        val dailySeries = mergeDailyWithUncommitted(dailyRowsRaw, matchingUncommitted, zoneId)

        val hourlySum = repository.db.usageHourlyDao().sumRange(
            networkId = query.networkId,
            connectionType = connFilter,
            sinceEpochSec = bounds.startEpochSec,
            untilEpochSec = bounds.endEpochSec,
        )
        val uncommIn = matchingUncommitted.sumOf { it.bytesIn }
        val uncommOut = matchingUncommitted.sumOf { it.bytesOut }
        val dailyTableSum = repository.db.networkUsageDailyDao().sumDailyRange(
            networkId = query.networkId,
            connectionType = connFilter,
            sinceDayStartEpoch = sinceDayStart,
            untilDayStartEpoch = untilDayStart,
        )
        // Prefer daily table for daily-bounded ranges when daily has >90d unpruned totals or connectionType filtering
        val useDailyTotals = bounds.startEpochSec == sinceDayStart && (
            (dailyTableSum.totalIn + dailyTableSum.totalOut) > (hourlySum.totalIn + hourlySum.totalOut) ||
                connFilter != null
            )
        val totalIn = (if (useDailyTotals) dailyTableSum.totalIn else hourlySum.totalIn) + uncommIn
        val totalOut = (if (useDailyTotals) dailyTableSum.totalOut else hourlySum.totalOut) + uncommOut
        val totalBytes = totalIn + totalOut

        val prevTotalBytes: Long? = if (bounds.prevStartEpochSec != null && bounds.prevEndEpochSec != null) {
            val prevHourly = repository.db.usageHourlyDao().sumRange(
                networkId = query.networkId,
                connectionType = connFilter,
                sinceEpochSec = bounds.prevStartEpochSec,
                untilEpochSec = bounds.prevEndEpochSec,
            )
            val prevDaySince = Instant.ofEpochSecond(bounds.prevStartEpochSec).atZone(zoneId).toLocalDate()
                .atStartOfDay(zoneId).toEpochSecond()
            val prevDayUntil = Instant.ofEpochSecond(bounds.prevEndEpochSec).atZone(zoneId).toLocalDate()
                .atStartOfDay(zoneId).toEpochSecond()
            val prevDaily = repository.db.networkUsageDailyDao().sumDailyRange(
                networkId = query.networkId,
                connectionType = connFilter,
                sinceDayStartEpoch = prevDaySince,
                untilDayStartEpoch = prevDayUntil,
            )
            maxOf(prevHourly.totalIn + prevHourly.totalOut, prevDaily.totalIn + prevDaily.totalOut)
        } else {
            null
        }

        val deltaBytes = prevTotalBytes?.let { totalBytes - it }
        val deltaPct = if (prevTotalBytes != null && prevTotalBytes > 0L) {
            ((totalBytes - prevTotalBytes).toDouble() / prevTotalBytes.toDouble()) * 100.0
        } else {
            null
        }

        val breakdown = computeNetworkBreakdown(
            query = query,
            startEpochSec = bounds.startEpochSec,
            endEpochSec = bounds.endEpochSec,
            sinceDayStartEpoch = sinceDayStart,
            untilDayStartEpoch = untilDayStart,
            uncommittedDeltas = matchingUncommitted,
        )

        val spanDays = ((bounds.endEpochSec - bounds.startEpochSec).coerceAtLeast(86_400L) / 86_400.0)
        val quality = inferReportQuality(mergedHourly)

        AnalyticsPeriodReport(
            query = query,
            startEpochSec = bounds.startEpochSec,
            endEpochSec = bounds.endEpochSec,
            totalBytesIn = totalIn,
            totalBytesOut = totalOut,
            previousPeriodTotalBytes = prevTotalBytes,
            deltaVsPreviousBytes = deltaBytes,
            deltaVsPreviousPct = deltaPct,
            dailyAverageBytes = totalBytes.toDouble() / spanDays,
            dailySeries = dailySeries,
            hourlySeries = hourlySeries,
            networkBreakdown = breakdown,
            peakDay = dailySeries.maxByOrNull { it.totalBytes },
            peakHour = hourlySeries.maxByOrNull { it.totalBytes },
            measurementQuality = quality,
            preferHourlyGranularity = bounds.preferHourlyGranularity,
        )
    }

    private suspend fun computeNetworkBreakdown(
        query: AnalyticsQuery,
        startEpochSec: Long,
        endEpochSec: Long,
        sinceDayStartEpoch: Long,
        untilDayStartEpoch: Long,
        uncommittedDeltas: List<HourlyUsageDelta>,
    ): List<NetworkBreakdownItem> {
        val networks = repository.db.networkDao().getAll()
            .filter { query.networkId == null || it.id == query.networkId }
        val connFilter = query.connectionType?.wireValue
        val rawItems = mutableListOf<NetworkBreakdownItem>()
        for (net in networks) {
            val netSum = repository.db.usageHourlyDao().sumRange(net.id, connFilter, startEpochSec, endEpochSec)
            val dailySum = if (startEpochSec == sinceDayStartEpoch) {
                repository.db.networkUsageDailyDao().sumDailyRange(net.id, connFilter, sinceDayStartEpoch, untilDayStartEpoch)
            } else {
                null
            }
            val useDaily = dailySum != null && (
                (dailySum.totalIn + dailySum.totalOut) > (netSum.totalIn + netSum.totalOut) || connFilter != null
                )
            val baseIn = if (useDaily) dailySum!!.totalIn else netSum.totalIn
            val baseOut = if (useDaily) dailySum!!.totalOut else netSum.totalOut
            val unIn = uncommittedDeltas.filter { it.networkId == net.id }.sumOf { it.bytesIn }
            val unOut = uncommittedDeltas.filter { it.networkId == net.id }.sumOf { it.bytesOut }
            val totalIn = baseIn + unIn
            val totalOut = baseOut + unOut
            if (totalIn + totalOut <= 0L) continue
            val transport = NetworkTransportType.entries.firstOrNull { it.wireValue == net.transportType }
                ?: NetworkTransportType.OTHER
            val resolvedConn = ConnectionType.fromTransport(transport, isHotspotClient = net.isHotspot)
            val name = NetworkDisplayNameResolver.resolveForStored(
                userFriendlyName = net.userFriendlyName,
                ssid = net.ssid,
                transportWireValue = net.transportType,
                isHotspot = net.isHotspot,
                carrierName = net.carrierName,
            )
            rawItems += NetworkBreakdownItem(
                networkId = net.id,
                displayName = name,
                connectionType = resolvedConn,
                bytesIn = totalIn,
                bytesOut = totalOut,
                sharePct = 0.0,
            )
        }
        val grandTotal = rawItems.sumOf { it.totalBytes }.coerceAtLeast(1L)
        return rawItems
            .sortedByDescending { it.totalBytes }
            .map { item ->
                item.copy(sharePct = (item.totalBytes.toDouble() / grandTotal.toDouble()) * 100.0)
            }
    }

    private fun inferReportQuality(rows: List<HourlyBucketSumRow>): MeasurementQuality {
        if (rows.isEmpty()) return MeasurementQuality.MEASURED
        val qualities = rows.map { row ->
            MeasurementQuality.entries.firstOrNull { it.wireValue == row.measurementQuality } ?: MeasurementQuality.MEASURED
        }.toSet()
        return when {
            MeasurementQuality.PERMISSION_RESTRICTED in qualities -> MeasurementQuality.PERMISSION_RESTRICTED
            MeasurementQuality.ESTIMATED in qualities -> MeasurementQuality.ESTIMATED
            MeasurementQuality.MEASURED in qualities -> MeasurementQuality.MEASURED
            else -> MeasurementQuality.MEASURED
        }
    }

    private fun mergeHourlyWithUncommitted(
        dbRows: List<HourlyBucketSumRow>,
        uncommitted: List<HourlyUsageDelta>,
    ): List<HourlyBucketSumRow> {
        if (uncommitted.isEmpty()) return dbRows
        val merged = linkedMapOf<Long, HourlyBucketSumRow>()
        for (row in dbRows) {
            merged[row.bucketStart] = row
        }
        for (delta in uncommitted) {
            val prev = merged[delta.bucketStartEpochSec]
            if (prev == null) {
                merged[delta.bucketStartEpochSec] = HourlyBucketSumRow(
                    bucketStart = delta.bucketStartEpochSec,
                    bytesIn = delta.bytesIn,
                    bytesOut = delta.bytesOut,
                    connectionType = delta.connectionType,
                    measurementQuality = delta.measurementQuality,
                )
            } else {
                merged[delta.bucketStartEpochSec] = prev.copy(
                    bytesIn = prev.bytesIn + delta.bytesIn,
                    bytesOut = prev.bytesOut + delta.bytesOut,
                )
            }
        }
        return merged.values.sortedBy { it.bucketStart }
    }

    private fun mergeDailyWithUncommitted(
        dbRows: List<com.myapps.networkmonitor.core.database.DailyBucketSumRow>,
        uncommitted: List<HourlyUsageDelta>,
        zoneId: ZoneId,
    ): List<DailyUsagePoint> {
        val grouped = linkedMapOf<String, Pair<Long, Long>>()
        for (row in dbRows) {
            val prev = grouped[row.dayKey] ?: (0L to 0L)
            grouped[row.dayKey] = (prev.first + row.bytesIn) to (prev.second + row.bytesOut)
        }
        for (delta in uncommitted) {
            val dayKey = Instant.ofEpochSecond(delta.bucketStartEpochSec).atZone(zoneId).toLocalDate().toString()
            val prev = grouped[dayKey] ?: (0L to 0L)
            grouped[dayKey] = (prev.first + delta.bytesIn) to (prev.second + delta.bytesOut)
        }
        return grouped.entries.sortedBy { it.key }.map { (day, pair) ->
            DailyUsagePoint(dayLabel = day, bytesIn = pair.first, bytesOut = pair.second)
        }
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
        fun resolveTimeBounds(
            range: AnalyticsTimeRange,
            nowEpochSec: Long = Instant.now().epochSecond,
            zoneId: ZoneId = ZoneId.systemDefault(),
            customStartEpochSec: Long? = null,
            customEndEpochSec: Long? = null,
            earliestRecordedEpochSec: Long? = null,
        ): ResolvedTimeBounds {
            val nowZdt = Instant.ofEpochSecond(nowEpochSec).atZone(zoneId)
            val today = nowZdt.toLocalDate()
            val todayStart = today.atStartOfDay(zoneId).toEpochSecond()

            return when (range) {
                AnalyticsTimeRange.TODAY -> {
                    val yestStart = today.minusDays(1).atStartOfDay(zoneId).toEpochSecond()
                    val yestEnd = todayStart - 1L
                    ResolvedTimeBounds(todayStart, nowEpochSec, yestStart, yestEnd, preferHourlyGranularity = true)
                }
                AnalyticsTimeRange.YESTERDAY -> {
                    val yestStart = today.minusDays(1).atStartOfDay(zoneId).toEpochSecond()
                    val yestEnd = todayStart - 1L
                    val prevStart = today.minusDays(2).atStartOfDay(zoneId).toEpochSecond()
                    val prevEnd = yestStart - 1L
                    ResolvedTimeBounds(yestStart, yestEnd, prevStart, prevEnd, preferHourlyGranularity = true)
                }
                AnalyticsTimeRange.CURRENT_WEEK -> {
                    val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .atStartOfDay(zoneId).toEpochSecond()
                    val prevWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                        .minusWeeks(1).atStartOfDay(zoneId).toEpochSecond()
                    val prevWeekEnd = weekStart - 1L
                    ResolvedTimeBounds(weekStart, nowEpochSec, prevWeekStart, prevWeekEnd, preferHourlyGranularity = false)
                }
                AnalyticsTimeRange.PREVIOUS_WEEK -> {
                    val thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
                    val prevStart = thisWeekStart.minusWeeks(1).atStartOfDay(zoneId).toEpochSecond()
                    val prevEnd = thisWeekStart.atStartOfDay(zoneId).toEpochSecond() - 1L
                    val twoWeeksAgoStart = thisWeekStart.minusWeeks(2).atStartOfDay(zoneId).toEpochSecond()
                    ResolvedTimeBounds(prevStart, prevEnd, twoWeeksAgoStart, prevStart - 1L, preferHourlyGranularity = false)
                }
                AnalyticsTimeRange.CURRENT_MONTH -> {
                    val monthStart = today.withDayOfMonth(1).atStartOfDay(zoneId).toEpochSecond()
                    val prevMonthDate = today.minusMonths(1).withDayOfMonth(1)
                    val prevStart = prevMonthDate.atStartOfDay(zoneId).toEpochSecond()
                    val prevEnd = monthStart - 1L
                    ResolvedTimeBounds(monthStart, nowEpochSec, prevStart, prevEnd, preferHourlyGranularity = false)
                }
                AnalyticsTimeRange.PREVIOUS_MONTH -> {
                    val thisMonthStart = today.withDayOfMonth(1)
                    val prevMonthDate = thisMonthStart.minusMonths(1)
                    val prevStart = prevMonthDate.atStartOfDay(zoneId).toEpochSecond()
                    val prevEnd = thisMonthStart.atStartOfDay(zoneId).toEpochSecond() - 1L
                    val twoMonthsAgo = thisMonthStart.minusMonths(2).atStartOfDay(zoneId).toEpochSecond()
                    ResolvedTimeBounds(prevStart, prevEnd, twoMonthsAgo, prevStart - 1L, preferHourlyGranularity = false)
                }
                AnalyticsTimeRange.CUSTOM -> {
                    val rawStart = customStartEpochSec ?: todayStart
                    val rawEnd = customEndEpochSec ?: nowEpochSec
                    val start = minOf(rawStart, rawEnd)
                    val end = maxOf(rawStart, rawEnd)
                    val span = (end - start).coerceAtLeast(1L)
                    ResolvedTimeBounds(
                        startEpochSec = start,
                        endEpochSec = end,
                        prevStartEpochSec = (start - span - 1L).coerceAtLeast(0L),
                        prevEndEpochSec = (start - 1L).coerceAtLeast(0L),
                        preferHourlyGranularity = span <= 172_800L,
                    )
                }
                AnalyticsTimeRange.ALL_TIME -> {
                    val rawEarliest = (earliestRecordedEpochSec ?: 0L).coerceAtMost(todayStart)
                    val alignedStart = if (rawEarliest > 0L) {
                        Instant.ofEpochSecond(rawEarliest).atZone(zoneId).toLocalDate()
                            .atStartOfDay(zoneId).toEpochSecond()
                    } else {
                        0L
                    }
                    ResolvedTimeBounds(alignedStart, nowEpochSec, null, null, preferHourlyGranularity = false)
                }
            }
        }

        fun aggregateHourly(
            rows: List<HourlyBucketSumRow>,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): List<HourlyUsagePoint> {
            val fmt = DateTimeFormatter.ofPattern("MM-dd HH:00").withZone(zoneId)
            val grouped = linkedMapOf<Long, Pair<Long, Long>>()
            for (r in rows.sortedBy { it.bucketStart }) {
                val hourBucket = (r.bucketStart / 3600L) * 3600L
                val prev = grouped[hourBucket] ?: (0L to 0L)
                grouped[hourBucket] = (prev.first + r.bytesIn) to (prev.second + r.bytesOut)
            }
            return grouped.map { (bucket, pair) ->
                HourlyUsagePoint(
                    hourStartEpochSec = bucket,
                    hourLabel = fmt.format(Instant.ofEpochSecond(bucket)),
                    bytesIn = pair.first,
                    bytesOut = pair.second,
                )
            }
        }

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
