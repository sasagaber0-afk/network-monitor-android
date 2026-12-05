package com.myapps.networkmonitor.core.analytics

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.database.HourlyBucketSumRow
import com.myapps.networkmonitor.core.database.HourlyUsageDelta
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.UsageStoreDatabase
import com.myapps.networkmonitor.core.model.AnalyticsTimeRange
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.MeasurementSource
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
class UsageAnalyticsTests {
    @Test
    fun `aggregateDaily merges hourly buckets by UTC day cleanly`() {
        val day1H1 = HourlyBucketSumRow(bucketStart = 1_700_006_400L, bytesIn = 1000L, bytesOut = 200L) // 2023-11-15
        val day1H2 = HourlyBucketSumRow(bucketStart = 1_700_010_000L, bytesIn = 2000L, bytesOut = 300L)
        val day2H1 = HourlyBucketSumRow(bucketStart = 1_700_092_800L, bytesIn = 5000L, bytesOut = 500L) // 2023-11-16
        val series = UsageAnalyticsEngine.aggregateDaily(listOf(day2H1, day1H2, day1H1), ZoneOffset.UTC)
        assertEquals(2, series.size)
        assertEquals("2023-11-15", series[0].dayLabel)
        assertEquals(3500L, series[0].totalBytes)
        assertEquals("2023-11-16", series[1].dayLabel)
        assertEquals(5500L, series[1].totalBytes)
    }

    @Test
    fun `forecastCycle predicts quota exceedance accurately`() {
        val highBurn = UsageAnalyticsEngine.forecastCycle(
            usedBytes = 50_000_000_000L,
            limitBytes = 100_000_000_000L,
            elapsedCycleSeconds = 10L * 86_400L,
            totalCycleSeconds = 30L * 86_400L,
        )
        assertTrue(highBurn.willExceedQuota)
        assertEquals(150_000_000_000L, highBurn.projectedCycleEndBytes)
        assertNotNull(highBurn.estimatedDaysUntilExhaustion)
        assertEquals(10.0, highBurn.estimatedDaysUntilExhaustion!!, 0.01)

        val safeBurn = UsageAnalyticsEngine.forecastCycle(
            usedBytes = 20_000_000_000L,
            limitBytes = 100_000_000_000L,
            elapsedCycleSeconds = 15L * 86_400L,
            totalCycleSeconds = 30L * 86_400L,
        )
        assertFalse(safeBurn.willExceedQuota)
    }

    @Test
    fun `resolveTimeBounds handles all 8 ranges and DST transitions accurately`() {
        val nyZone = ZoneId.of("America/New_York")
        // 2026-03-09 12:00 EDT (Monday, day after spring-forward DST shift on 2026-03-08)
        val nowSec = ZonedDateTime.of(2026, 3, 9, 12, 0, 0, 0, nyZone).toEpochSecond()

        val today = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.TODAY, nowSec, nyZone)
        assertTrue(today.preferHourlyGranularity)
        assertEquals(ZonedDateTime.of(2026, 3, 9, 0, 0, 0, 0, nyZone).toEpochSecond(), today.startEpochSec)

        // Yesterday (2026-03-08) had 23 hours due to spring forward!
        val yesterday = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.YESTERDAY, nowSec, nyZone)
        assertTrue(yesterday.preferHourlyGranularity)
        assertEquals(23L * 3600L - 1L, yesterday.endEpochSec - yesterday.startEpochSec)

        val curWeek = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.CURRENT_WEEK, nowSec, nyZone)
        assertFalse(curWeek.preferHourlyGranularity)
        assertEquals(ZonedDateTime.of(2026, 3, 9, 0, 0, 0, 0, nyZone).toEpochSecond(), curWeek.startEpochSec)

        val prevWeek = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.PREVIOUS_WEEK, nowSec, nyZone)
        assertEquals(ZonedDateTime.of(2026, 3, 2, 0, 0, 0, 0, nyZone).toEpochSecond(), prevWeek.startEpochSec)

        val curMonth = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.CURRENT_MONTH, nowSec, nyZone)
        assertEquals(ZonedDateTime.of(2026, 3, 1, 0, 0, 0, 0, nyZone).toEpochSecond(), curMonth.startEpochSec)

        val prevMonth = UsageAnalyticsEngine.resolveTimeBounds(AnalyticsTimeRange.PREVIOUS_MONTH, nowSec, nyZone)
        assertEquals(ZonedDateTime.of(2026, 2, 1, 0, 0, 0, 0, nyZone).toEpochSecond(), prevMonth.startEpochSec)

        // Swapped custom bounds auto-order safely
        val custom = UsageAnalyticsEngine.resolveTimeBounds(
            range = AnalyticsTimeRange.CUSTOM,
            nowEpochSec = nowSec,
            zoneId = nyZone,
            customStartEpochSec = nowSec - 100L,
            customEndEpochSec = nowSec - 5000L,
        )
        assertEquals(nowSec - 5000L, custom.startEpochSec)
        assertEquals(nowSec - 100L, custom.endEpochSec)
        assertTrue(custom.preferHourlyGranularity)

        val earliest = nowSec - 90L * 86_400L
        val expectedAlignedStart = java.time.Instant.ofEpochSecond(earliest).atZone(nyZone).toLocalDate()
            .atStartOfDay(nyZone).toEpochSecond()
        val allTime = UsageAnalyticsEngine.resolveTimeBounds(
            range = AnalyticsTimeRange.ALL_TIME,
            nowEpochSec = nowSec,
            zoneId = nyZone,
            earliestRecordedEpochSec = earliest,
        )
        assertNull(allTime.prevStartEpochSec)
        assertEquals(expectedAlignedStart, allTime.startEpochSec)
    }

    @Test
    fun `queryReport isolates histories per network, aggregates All Networks, filters ConnectionType, and merges RAM deltas`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, UsageStoreDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = NetworkDatabaseRepository(db, InMemorySecretVault())
            val engine = UsageAnalyticsEngine(repo)
            val zone = ZoneOffset.UTC
            val nowSec = ZonedDateTime.of(2026, 12, 5, 14, 30, 0, 0, zone).toEpochSecond()
            val todayHour = ZonedDateTime.of(2026, 12, 5, 10, 0, 0, 0, zone).toEpochSecond()
            val yestHour = ZonedDateTime.of(2026, 12, 4, 10, 0, 0, 0, zone).toEpochSecond()

            val homeWifi = NetworkIdentity("net_home", interfaceName = "wlan0", transportType = NetworkTransportType.WIFI, ssid = "Home", isHotspot = false, confidence = HotspotConfidence.UNMETERED, score = 0)
            val mobileData = NetworkIdentity("net_vodafone", interfaceName = "rmnet0", transportType = NetworkTransportType.CELLULAR, carrierName = "Vodafone EG", isHotspot = true, confidence = HotspotConfidence.CONFIRMED, score = 80)
            repo.ensureNetwork(homeWifi, yestHour)
            repo.ensureNetwork(mobileData, yestHour)

            repo.flushHourlyBuckets(
                listOf(
                    HourlyUsageDelta("net_home", yestHour, 1_000L, 200L, ConnectionType.WIFI.wireValue, MeasurementSource.TRAFFIC_STATS_TOTAL.wireValue, MeasurementQuality.MEASURED.wireValue),
                    HourlyUsageDelta("net_home", todayHour, 4_000L, 1_000L, ConnectionType.WIFI.wireValue, MeasurementSource.TRAFFIC_STATS_TOTAL.wireValue, MeasurementQuality.MEASURED.wireValue),
                    HourlyUsageDelta("net_vodafone", todayHour, 2_000L, 500L, ConnectionType.MOBILE_DATA.wireValue, MeasurementSource.TRAFFIC_STATS_MOBILE.wireValue, MeasurementQuality.MEASURED.wireValue),
                ),
                nowSec,
            )

            // Uncommitted RAM delta on Home Wi-Fi Today
            val ramDeltas = listOf(
                HourlyUsageDelta("net_home", todayHour + 3600L, 500L, 100L, ConnectionType.WIFI.wireValue, MeasurementSource.TRAFFIC_STATS_TOTAL.wireValue, MeasurementQuality.MEASURED.wireValue),
            )

            // 1. All Networks Today: Home (4000+1000 + 500+100) + Vodafone (2000+500) = 8100 total; Yesterday = 1200
            val allToday = engine.queryReport(AnalyticsQuery(AnalyticsTimeRange.TODAY), ramDeltas, nowSec, zone)
            assertEquals(6_500L, allToday.totalBytesIn)
            assertEquals(1_600L, allToday.totalBytesOut)
            assertEquals(8_100L, allToday.totalBytes)
            assertEquals(1_200L, allToday.previousPeriodTotalBytes)
            assertEquals(6_900L, allToday.deltaVsPreviousBytes)
            assertEquals(2, allToday.networkBreakdown.size)
            assertEquals("net_home", allToday.networkBreakdown.first().networkId)

            // 2. Single Network Filter (Mobile Data only) -> zero from Home Wi-Fi
            val mobileToday = engine.queryReport(AnalyticsQuery(AnalyticsTimeRange.TODAY, networkId = "net_vodafone"), ramDeltas, nowSec, zone)
            assertEquals(2_500L, mobileToday.totalBytes)
            assertEquals(ConnectionType.MOBILE_DATA, mobileToday.networkBreakdown.first().connectionType)

            // 3. ConnectionType Filter (MOBILE_DATA across All Networks)
            val mobileTypeToday = engine.queryReport(AnalyticsQuery(AnalyticsTimeRange.TODAY, connectionType = ConnectionType.MOBILE_DATA), ramDeltas, nowSec, zone)
            assertEquals(2_500L, mobileTypeToday.totalBytes)

            // 4. Simulated >90d pruning: delete usage_hourly while preserving network_usage_daily -> ALL_TIME still reports unpruned daily totals & breakdown!
            db.usageHourlyDao().pruneOlderThan(Long.MAX_VALUE)
            val allTimeAfterPrune = engine.queryReport(AnalyticsQuery(AnalyticsTimeRange.ALL_TIME), emptyList(), nowSec, zone)
            assertEquals(8_700L, allTimeAfterPrune.totalBytes) // 1200 + 5000 + 2500 (RAM deltas omitted here)
            assertEquals(2, allTimeAfterPrune.networkBreakdown.size)
            assertEquals(ConnectionType.MOBILE_DATA, allTimeAfterPrune.networkBreakdown.first { it.networkId == "net_vodafone" }.connectionType)
        } finally {
            db.close()
        }
    }
}
