package com.myapps.networkmonitor.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CoreModelTests {
    @Test
    fun `TrafficRateCalculator handles 64-bit counters and decoupled Rx Tx resets`() {
        val calc = TrafficRateCalculator()
        val t0 = calc.sample(InterfaceCounters("wlan0", 5_000_000_000L, 1_000_000_000L, timestampNanos = 1_000_000_000L), 1000L)
        assertEquals(0L, t0.bytesInDelta)
        assertEquals(0.0, t0.bytesInPerSec, 0.001)

        // Normal 64-bit increment across 1s (> 4.29 GB baseline)
        val t1 = calc.sample(InterfaceCounters("wlan0", 5_100_000_000L, 1_050_000_000L, timestampNanos = 2_000_000_000L), 2000L)
        assertEquals(100_000_000L, t1.bytesInDelta)
        assertEquals(50_000_000L, t1.bytesOutDelta)
        assertEquals(100_000_000.0, t1.bytesInPerSec, 1.0)
        assertFalse(t1.isInterfaceReset)

        // Rx drops cleanly while Tx continues normally (decoupled reset)
        val t2 = calc.sample(InterfaceCounters("wlan0", 500_000L, 1_060_000_000L, timestampNanos = 3_000_000_000L), 3000L)
        assertEquals(500_000L, t2.bytesInDelta)
        assertEquals(10_000_000L, t2.bytesOutDelta)
        assertTrue(t2.isInterfaceReset)

        // Zero time delta division-by-zero guard
        val t3 = calc.sample(InterfaceCounters("wlan0", 600_000L, 1_060_000_000L, timestampNanos = 3_000_000_000L), 3000L)
        assertEquals(0.0, t3.bytesInPerSec, 0.001)
    }

    @Test
    fun `MacAddressUtils and Fingerprint determinism`() {
        assertEquals("24:79:ef:05:b1:2a", MacAddressUtils.normalizeMac("24-79-EF-5-b1-2A"))
        assertNull(MacAddressUtils.normalizeMac("invalid-mac"))
        assertTrue(MacAddressUtils.isRandomizedMac("02:11:22:33:44:55"))
        assertFalse(MacAddressUtils.isRandomizedMac("00:11:22:33:44:55"))

        val fp1 = NetworkFingerprintCalculator.computeFingerprint("24:79:EF:5:B1:2A", "192.168.8.0/24", "WLAN0")
        val fp2 = NetworkFingerprintCalculator.computeFingerprint("24-79-ef-05-b1-2a", "192.168.8.0/24", "wlan0")
        val fp3 = NetworkFingerprintCalculator.computeFingerprint("24:79:ef:05:b1:2b", "192.168.8.0/24", "wlan0")
        assertEquals(64, fp1.length)
        assertEquals(fp1, fp2)
        assertNotEquals(fp1, fp3)
    }

    @Test
    fun `HotspotClassifier multi-tier scoring and sovereign override`() {
        val classifier = HotspotClassifier()
        // Tier 1 + Tier 3 iOS
        val iosHotspot = classifier.classify(
            HotspotEnvironmentSnapshot(
                isMetered = true,
                isConstrained = false,
                interfaceName = "wlan0",
                gatewayIp = "172.20.10.1",
                subnetCidr = "172.20.10.0/28",
                ssid = "My iPhone",
            )
        )
        assertTrue(iosHotspot.isHotspot)
        assertEquals(HotspotConfidence.CONFIRMED, iosHotspot.confidence)
        assertEquals(110, iosHotspot.score) // 45 + 40 + 25

        // Override forces unmetered even on iPhone hotspot signals
        val forcedOff = classifier.classify(
            HotspotEnvironmentSnapshot(
                isMetered = true,
                interfaceName = "wlan0",
                gatewayIp = "172.20.10.1",
                userOverride = false,
            )
        )
        assertFalse(forcedOff.isHotspot)
        assertEquals(HotspotConfidence.USER_OVERRIDDEN, forcedOff.confidence)
        assertEquals(0, forcedOff.score)
    }

    @Test
    fun `BillingCycleCalculator clamps month-end boundaries accurately`() {
        val zone = ZoneId.of("Africa/Cairo")
        // Feb 28 non-leap year with billing day 31
        val feb20 = ZonedDateTime.of(2025, 2, 20, 12, 0, 0, 0, zone).toEpochSecond()
        val start = BillingCycleCalculator.cycleStartEpochSec(feb20, 31, zone)
        assertEquals(ZonedDateTime.of(2025, 1, 31, 0, 0, 0, 0, zone).toEpochSecond(), start)
        val reset = BillingCycleCalculator.nextResetEpochSec(feb20, 31, zone)
        assertEquals(ZonedDateTime.of(2025, 2, 28, 0, 0, 0, 0, zone).toEpochSecond(), reset)
    }

    @Test
    fun `QuotaAlertEvaluator emits 4 tiers, 500MB surge, and visual fallback when denied`() {
        val eval = QuotaAlertEvaluator()
        val net = "net1"
        val quota = 1_000_000_000L // 1 GB
        val r50 = eval.evaluate(net, "Hotspot", true, 500_000_000L, quota, 100L, 1_000_000L, 1_000L, 100.0, notificationsAllowed = true, nowEpochSec = 1000L)
        assertEquals(listOf(50), r50.emittedAlerts.map { it.threshold })

        // Debounce repeated 55%
        val r55 = eval.evaluate(net, "Hotspot", true, 550_000_000L, quota, 100L, 1_000_000L, 1_000L, 100.0, notificationsAllowed = true, nowEpochSec = 1001L)
        assertTrue(r55.emittedAlerts.isEmpty())

        // 85% while denied notifications -> emits visual banner and orange tint
        val r85 = eval.evaluate(net, "Hotspot", true, 850_000_000L, quota, 100L, 1_000_000L, 1_000L, 100.0, notificationsAllowed = false, nowEpochSec = 1002L)
        assertEquals(StatusTint.ORANGE, r85.visualState.statusTint)
        assertTrue(r85.emittedAlerts.isEmpty())
        assertTrue(r85.visualState.bannerTitle?.contains("85%") == true)
        assertTrue(r85.visualState.bannerBody?.contains("80%") == true)

        // 500 MiB+ surge spike triggers critical surge alert when notifications are allowed
        val rSurge = eval.evaluate(net, "Hotspot", true, 860_000_000L, quota, 100L, 1_000_000L, 530_000_000L, 6_000_000.0, notificationsAllowed = true, nowEpochSec = 1005L)
        assertEquals(StatusTint.RED, rSurge.visualState.statusTint)
        assertTrue(rSurge.emittedAlerts.any { it.threshold == -1 && it.severity == QuotaAlertSeverity.CRITICAL })
    }

    @Test
    fun `VodafoneGuardEvaluator adaptive intervals, hysteresis, balance drop, and cutoff`() {
        val config = VodafoneGuardConfig()
        val meta = TelecomAccountMetadata(
            msisdn = "01012345678",
            balanceAmount = 42.50,
            remainingDataBytes = 19_000_000L,
            minutesRemaining = 8.0,
            gifts = listOf(TelecomMetricBucket("g1", "هدية الصباح", remainingValue = 200.0, unitLabel = "MB", expiryText = "تنتهي اليوم")),
        )
        val tracker = VodafoneAlertTrackerState(lastKnownBalance = 50.00)
        val res = VodafoneGuardEvaluator.evaluate(meta, config, tracker, configuredIntervalMinutes = 15, isProtectedConnectionActive = true)
        assertEquals(30, res.recommendedSyncIntervalSeconds)
        assertTrue(res.shouldTriggerCutoff)
        assertTrue(res.alerts.any { it.kind == VodafoneGuardAlertKind.CUTOFF_TRIGGERED })
        assertTrue(res.alerts.any { it.kind == VodafoneGuardAlertKind.VOICE_THRESHOLD })
        assertTrue(res.alerts.any { it.kind == VodafoneGuardAlertKind.BALANCE_DROP })
        assertTrue(res.alerts.any { it.kind == VodafoneGuardAlertKind.GIFT_EXPIRING })
    }

    @Test
    fun `SpeedFormatter fixed slots remain constant character lengths`() {
        assertEquals(9, SpeedFormatter.formatFixedSlot(0.0).length)
        assertEquals(9, SpeedFormatter.formatFixedSlot(12_450_000.0).length)
        assertEquals(9, SpeedFormatter.formatFixedSlot(12_450_000.0, SpeedDisplayUnit.BITS_PER_SECOND).length)
        assertEquals(6, SpeedFormatter.formatFixedPingSlot(24.0).length)
        assertEquals(6, SpeedFormatter.formatFixedRemainingSlot(138_400_000_000L).length)
    }

    @Test
    fun `Router OTP, LTE band bitmasks, and CleanBrowsing presets work accurately`() {
        assertEquals("482910", OtpExtractor.extract("Your Vodafone verification OTP code is 482910. Valid 5 mins."))
        assertNull(OtpExtractor.extract("Your balance is 1234 EGP."))
        val bands = RouterLTEBandInfo.b535SupportedBands.filter { it.id in setOf("B1", "B3", "B38") }
        assertEquals("2000000005", RouterLTEBandInfo.combineBitmaskHex(bands))
        assertEquals(CleanBrowsingPreset.CLEANBROWSING_FAMILY, CleanBrowsingPreset.detect("185.228.168.168"))
    }

    @Test
    fun `BurnForecastCalculator, RouterDevicePolicy schedule, and Vodafone GIFT_EXPIRING HTML escaping work accurately`() {
        val now = 1_700_000_000L
        val forecast = BurnForecastCalculator.calculate(
            effectiveCycleUsedBytes = 60_000_000_000L,
            monthlyQuotaBytes = 100_000_000_000L,
            cycleStartEpochSec = now - 10L * 86_400L,
            nextResetEpochSec = now + 20L * 86_400L,
            nowEpochSec = now,
        )
        assertTrue(forecast.willExceedBeforeReset)
        assertEquals(6_000_000_000.0, forecast.dailyBurnBytesPerDay, 1000.0)

        val overnightPolicy = RouterDevicePolicyRecord(
            id = "p1",
            networkId = "net1",
            macAddress = "AA:BB:CC:DD:EE:FF",
            scheduleEnabled = true,
            scheduleMode = RouterScheduleMode.BLOCK_DURING_WINDOW,
            scheduleDaysMask = 127,
            scheduleStartMin = 22 * 60, // 22:00
            scheduleEndMin = 6 * 60, // 06:00
        )
        val at2300Utc = java.time.ZonedDateTime.of(2026, 6, 10, 23, 0, 0, 0, java.time.ZoneOffset.UTC).toEpochSecond()
        val at1200Utc = java.time.ZonedDateTime.of(2026, 6, 10, 12, 0, 0, 0, java.time.ZoneOffset.UTC).toEpochSecond()
        assertTrue(overnightPolicy.shouldBlockBySchedule(at2300Utc, java.time.ZoneOffset.UTC))
        assertFalse(overnightPolicy.shouldBlockBySchedule(at1200Utc, java.time.ZoneOffset.UTC))

        val meta = TelecomAccountMetadata(
            gifts = listOf(
                TelecomMetricBucket(
                    id = "g1",
                    title = "<b>Bonus</b>",
                    category = TelecomBucketCategory.GIFT,
                    remainingValue = 200.0,
                    unitLabel = "MB",
                    expiryText = "Today <script>alert(1)</script>",
                )
            ),
        )
        val eval = VodafoneGuardEvaluator.evaluate(
            metadata = meta,
            config = VodafoneGuardConfig(giftExpiryAlertsEnabled = true),
            tracker = VodafoneAlertTrackerState(),
            configuredIntervalMinutes = 15,
            nowEpochSec = now,
            zoneId = java.time.ZoneOffset.UTC,
        )
        val giftAlert = eval.alerts.firstOrNull { it.kind == VodafoneGuardAlertKind.GIFT_EXPIRING }
        assertNotNull(giftAlert)
        assertFalse(giftAlert!!.telegramMessage.contains("<script>"))
        assertTrue(giftAlert.telegramMessage.contains("&lt;script&gt;"))
    }
}
