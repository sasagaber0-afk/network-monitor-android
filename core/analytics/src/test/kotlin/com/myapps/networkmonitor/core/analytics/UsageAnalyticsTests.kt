package com.myapps.networkmonitor.core.analytics

import com.myapps.networkmonitor.core.database.HourlyUsageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class UsageAnalyticsTests {
    @Test
    fun `aggregateDaily merges hourly buckets by UTC day cleanly`() {
        val day1H1 = HourlyUsageEntity("net1", 1_700_006_400_000L, 1000L, 200L) // 2023-11-15
        val day1H2 = HourlyUsageEntity("net1", 1_700_010_000_000L, 2000L, 300L)
        val day2H1 = HourlyUsageEntity("net1", 1_700_092_800_000L, 5000L, 500L) // 2023-11-16
        val series = UsageAnalyticsEngine.aggregateDaily(listOf(day2H1, day1H2, day1H1), ZoneOffset.UTC)
        assertEquals(2, series.size)
        assertEquals(3500L, series[0].totalBytes)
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
