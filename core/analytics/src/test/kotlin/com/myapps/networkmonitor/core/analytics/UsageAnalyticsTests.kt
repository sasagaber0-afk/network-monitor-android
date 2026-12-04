package com.myapps.networkmonitor.core.analytics

import com.myapps.networkmonitor.core.database.HourlyBucketSumRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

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
}
