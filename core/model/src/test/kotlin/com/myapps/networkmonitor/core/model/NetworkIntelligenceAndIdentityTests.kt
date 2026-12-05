package com.myapps.networkmonitor.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkIntelligenceAndIdentityTests {

    @Test
    fun `ConnectionType maps all transports, hotspot client, hotspot host, and disconnected accurately`() {
        assertEquals(ConnectionType.WIFI, ConnectionType.fromTransport(NetworkTransportType.WIFI, isHotspotClient = false))
        assertEquals(ConnectionType.HOTSPOT_CLIENT, ConnectionType.fromTransport(NetworkTransportType.WIFI, isHotspotClient = true))
        assertEquals(ConnectionType.HOTSPOT_HOST, ConnectionType.fromTransport(NetworkTransportType.WIFI, isHotspotClient = false, isHotspotHost = true))
        assertEquals(ConnectionType.MOBILE_DATA, ConnectionType.fromTransport(NetworkTransportType.CELLULAR, isHotspotClient = false))
        assertEquals(ConnectionType.ETHERNET, ConnectionType.fromTransport(NetworkTransportType.ETHERNET, isHotspotClient = false))
        assertEquals(ConnectionType.USB_TETHERED, ConnectionType.fromTransport(NetworkTransportType.USB_TETHERED, isHotspotClient = false))
        assertEquals(ConnectionType.BLUETOOTH_PAN, ConnectionType.fromTransport(NetworkTransportType.BLUETOOTH_PAN, isHotspotClient = false))
        assertEquals(ConnectionType.DISCONNECTED, ConnectionType.fromTransport(NetworkTransportType.WIFI, isHotspotClient = false, hasNetwork = false))
        assertEquals(ConnectionType.UNKNOWN, ConnectionType.fromTransport(NetworkTransportType.OTHER, isHotspotClient = false))
    }

    @Test
    fun `computeLayeredIdentity separates same SSID with different BSSIDs and preserves stability across redacted MAC or client IP changes`() {
        val routerA = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.WIFI,
            bssidOrGatewayMac = "aa:11:22:33:44:55",
            ssid = "CafeWiFi",
            carrierName = null,
            subscriptionKey = null,
            gatewayIp = "192.168.1.1",
            subnetCidr = "192.168.1.0/24",
            interfaceName = "wlan0",
        )
        val routerB = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.WIFI,
            bssidOrGatewayMac = "bb:11:22:33:44:66",
            ssid = "CafeWiFi",
            carrierName = null,
            subscriptionKey = null,
            gatewayIp = "192.168.1.1",
            subnetCidr = "192.168.1.0/24",
            interfaceName = "wlan0",
        )
        assertNotEquals(routerA.fingerprintId, routerB.fingerprintId)
        assertEquals(IdentitySource.WIFI_BSSID_SUBNET, routerA.identitySource)
        assertEquals(IdentityConfidence.HIGH, routerA.identityConfidence)

        // Same BSSID + subnet even on interface wlan1 produces exact same stable identity
        val routerAReconnect = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.WIFI,
            bssidOrGatewayMac = "AA-11-22-33-44-55",
            ssid = "CafeWiFi",
            carrierName = null,
            subscriptionKey = null,
            gatewayIp = "192.168.1.1",
            subnetCidr = "192.168.1.0/24",
            interfaceName = "wlan1",
        )
        assertEquals(routerA.fingerprintId, routerAReconnect.fingerprintId)

        // Redacted Android placeholder MAC (02:00:00:00:00:00) must fall back to SSID+Gateway without using bogus MAC
        val redactedMac = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.WIFI,
            bssidOrGatewayMac = "02:00:00:00:00:00",
            ssid = "\"HomeNet\"",
            carrierName = null,
            subscriptionKey = null,
            gatewayIp = "192.168.8.1",
            subnetCidr = "192.168.8.0/24",
            interfaceName = "wlan0",
        )
        assertEquals(IdentitySource.WIFI_SSID_GATEWAY, redactedMac.identitySource)
        assertEquals(IdentityConfidence.MEDIUM, redactedMac.identityConfidence)
    }

    @Test
    fun `computeLayeredIdentity stabilizes cellular identity across local IP resets and interface renames`() {
        val sim1 = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.CELLULAR,
            bssidOrGatewayMac = null,
            ssid = null,
            carrierName = "Vodafone EG",
            subscriptionKey = "sub_1",
            gatewayIp = null,
            subnetCidr = "10.1.0.0/16",
            interfaceName = "rmnet_data0",
        )
        val sim1Reconnected = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.CELLULAR,
            bssidOrGatewayMac = null,
            ssid = null,
            carrierName = "Vodafone EG",
            subscriptionKey = "sub_1",
            gatewayIp = null,
            subnetCidr = "10.99.0.0/16",
            interfaceName = "rmnet_data1",
        )
        val sim2 = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = NetworkTransportType.CELLULAR,
            bssidOrGatewayMac = null,
            ssid = null,
            carrierName = "Orange EG",
            subscriptionKey = "sub_2",
            gatewayIp = null,
            subnetCidr = "10.1.0.0/16",
            interfaceName = "rmnet_data0",
        )
        assertEquals(sim1.fingerprintId, sim1Reconnected.fingerprintId)
        assertEquals(IdentitySource.CELLULAR_CARRIER, sim1.identitySource)
        assertNotEquals(sim1.fingerprintId, sim2.fingerprintId)
    }

    @Test
    fun `TrafficRateCalculator deducts VPN overlap cleanly without underflowing`() {
        val calc = TrafficRateCalculator()
        calc.sample(
            counters = InterfaceCounters("wlan0", bytesIn = 1_000L, bytesOut = 500L, timestampNanos = 1_000_000_000L),
            nowEpochMs = 1_000L,
            vpnOverlapRxBytes = 200L,
            vpnOverlapTxBytes = 100L,
        )
        // Total stats grew by +1500 RX / +600 TX while tun0 overlap grew by +500 RX / +200 TX => physical traffic = 1000 RX / 400 TX
        val s1 = calc.sample(
            counters = InterfaceCounters("wlan0", bytesIn = 2_500L, bytesOut = 1_100L, timestampNanos = 2_000_000_000L),
            nowEpochMs = 2_000L,
            vpnOverlapRxBytes = 700L,
            vpnOverlapTxBytes = 300L,
        )
        assertEquals(1_000L, s1.bytesInDelta)
        assertEquals(400L, s1.bytesOutDelta)

        // If VPN reported higher delta than raw stats (edge timing skew), delta clamps at 0 (never negative)
        val s2 = calc.sample(
            counters = InterfaceCounters("wlan0", bytesIn = 2_600L, bytesOut = 1_150L, timestampNanos = 3_000_000_000L),
            nowEpochMs = 3_000L,
            vpnOverlapRxBytes = 1_500L,
            vpnOverlapTxBytes = 900L,
        )
        assertEquals(0L, s2.bytesInDelta)
        assertEquals(0L, s2.bytesOutDelta)
    }

    @Test
    fun `TimestampedSurgeWindow and QuotaAlertEvaluator support daily monthly periods, threshold seeding, and remaining clamp`() {
        val window = TimestampedSurgeWindow(windowSeconds = 300L)
        assertEquals(100L, window.push(100L, 1_000L))
        assertEquals(350L, window.push(250L, 1_200L))
        // Evicts sample at 1_000L when pushing at 1_350L (1350 - 300 = 1050)
        assertEquals(300L, window.push(50L, 1_350L))

        val evaluator = QuotaAlertEvaluator()
        evaluator.seedFiredThresholds("net_home", "daily_2026-12-05", setOf(50, 80))

        // 85% should NOT re-fire 50 or 80 since already seeded in DB
        val res85 = evaluator.evaluate(
            networkId = "net_home",
            networkName = "Home",
            isHotspot = false,
            cycleUsedBytes = 850_000_000L,
            monthlyQuotaBytes = 1_000_000_000L,
            cycleStartEpochSec = 1_700_000_000L,
            nextResetEpochSec = 1_700_086_400L,
            tickBytesDelta = 1_000L,
            tickRateBps = 100.0,
            warningThresholdsPct = listOf(50, 80, 90, 100),
            periodType = QuotaPeriodType.DAILY,
            periodKey = "daily_2026-12-05",
            nowEpochSec = 1_700_001_000L,
        )
        assertTrue(res85.emittedAlerts.isEmpty())

        // Crossing 92% fires 90% threshold with Daily label
        val res92 = evaluator.evaluate(
            networkId = "net_home",
            networkName = "Home",
            isHotspot = false,
            cycleUsedBytes = 920_000_000L,
            monthlyQuotaBytes = 1_000_000_000L,
            cycleStartEpochSec = 1_700_000_000L,
            nextResetEpochSec = 1_700_086_400L,
            tickBytesDelta = 1_000L,
            tickRateBps = 100.0,
            warningThresholdsPct = listOf(50, 80, 90, 100),
            periodType = QuotaPeriodType.DAILY,
            periodKey = "daily_2026-12-05",
            nowEpochSec = 1_700_002_000L,
        )
        assertEquals(listOf(90), res92.emittedAlerts.map { it.threshold })
        assertTrue(res92.emittedAlerts.first().title.contains("Daily"))

        // Remaining clamps at 0 when measured exceeds quota
        val status = evaluator.evaluateNetworkQuotaStatus(
            config = NetworkQuotaConfig(
                networkId = "net_home",
                enabled = true,
                quotaBytes = 1_000_000_000L,
                periodType = QuotaPeriodType.DAILY,
            ),
            measuredUsageBytes = 1_250_000_000L,
            measurementQuality = MeasurementQuality.MEASURED,
        )
        assertEquals(0L, status.remainingBytes)
        assertFalse(status.isReliable.not())

        val disabledStatus = evaluator.evaluateNetworkQuotaStatus(
            config = NetworkQuotaConfig(networkId = "net_home", enabled = false, quotaBytes = 1_000_000_000L),
            measuredUsageBytes = 100_000L,
            measurementQuality = MeasurementQuality.UNAVAILABLE,
        )
        assertNull(disabledStatus.remainingBytes)
        assertFalse(disabledStatus.isReliable)
    }
}
