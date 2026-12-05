package com.myapps.networkmonitor.core.monitoring

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.database.AccountingCheckpointEntity
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.HotspotHostState
import com.myapps.networkmonitor.core.model.NetworkNameAvailabilityReason
import com.myapps.networkmonitor.core.model.NetworkTransportType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

private class TestRouteSource : RouteIdentitySource {
    private val version = MutableStateFlow(0L)
    override val connectivityVersion: StateFlow<Long> = version
    var route: ResolvedRoute? = null
    override fun resolveCurrentRoute(): ResolvedRoute? = route
    override fun isLocationServicesEnabled(): Boolean = true
    override fun hasLocationPermissionForSsid(): Boolean = true
}

@RunWith(RobolectricTestRunner::class)
class AccountingDeduplicationAndCheckpointTests {

    @Test
    fun `computeRecoverableSameBootGap recovers bounded same-boot traffic minus VPN overlap`() {
        val cp = AccountingCheckpointEntity(
            scopeKey = "device_primary",
            networkId = "net_wifi_1",
            connectionType = "wifi",
            interfaceName = "wlan0",
            bootIdMs = 1_700_000_000_000L,
            lastRawRx = 100_000L,
            lastRawTx = 40_000L,
            lastVpnRx = 20_000L,
            lastVpnTx = 5_000L,
            measurementSource = "traffic_stats_total",
            lastSampleEpoch = 1_700_001_000L,
        )

        val validGap = AndroidTrafficMonitor.computeRecoverableSameBootGap(
            checkpoint = cp,
            activeNetworkId = "net_wifi_1",
            activeInterfaceName = "wlan0",
            currentBootIdMs = 1_700_000_001_000L, // within tolerance
            currentRawRx = 160_000L, // +60k raw
            currentRawTx = 65_000L,  // +25k raw
            currentVpnRx = 35_000L,  // +15k vpn overlap
            currentVpnTx = 10_000L,  // +5k vpn overlap
            nowEpochSec = 1_700_001_300L, // 5 min later
        )
        assertEquals(45_000L to 20_000L, validGap)

        // Rebooted device (bootIdMs changed significantly) -> do NOT blindly attribute counters
        val afterReboot = AndroidTrafficMonitor.computeRecoverableSameBootGap(
            checkpoint = cp,
            activeNetworkId = "net_wifi_1",
            activeInterfaceName = "wlan0",
            currentBootIdMs = 1_700_000_500_000L,
            currentRawRx = 160_000L,
            currentRawTx = 65_000L,
            nowEpochSec = 1_700_001_300L,
        )
        assertNull(afterReboot)

        // Different network after restart -> reject gap attribution to avoid misattributing offline traffic
        val wrongNet = AndroidTrafficMonitor.computeRecoverableSameBootGap(
            checkpoint = cp,
            activeNetworkId = "net_wifi_2",
            activeInterfaceName = "wlan0",
            currentBootIdMs = 1_700_000_001_000L,
            currentRawRx = 160_000L,
            currentRawTx = 65_000L,
            nowEpochSec = 1_700_001_300L,
        )
        assertNull(wrongNet)

        // Stale gap exceeding maxGapSeconds -> reject
        val tooStale = AndroidTrafficMonitor.computeRecoverableSameBootGap(
            checkpoint = cp,
            activeNetworkId = "net_wifi_1",
            activeInterfaceName = "wlan0",
            currentBootIdMs = 1_700_000_001_000L,
            currentRawRx = 160_000L,
            currentRawTx = 65_000L,
            nowEpochSec = 1_700_005_000L, // 4000s > 1800s
        )
        assertNull(tooStale)
    }

    @Test
    fun `AndroidNetworkIdentifier emits DISCONNECTED snapshot, separates VPN overlay from physical transport, and reports USB tether`() {
        val src = TestRouteSource()
        val identifier = AndroidNetworkIdentifier(src)

        // Offline initial -> DISCONNECTED snapshot
        assertNull(identifier.identifyCurrentNetwork())
        assertEquals(ConnectionType.DISCONNECTED, identifier.currentSnapshot.value.connectionType)
        assertEquals("Disconnected", identifier.currentSnapshot.value.displayName)

        // Wi-Fi with active VPN overlay keeps physical transport WIFI + isVpnActive = true
        src.route = ResolvedRoute(
            interfaceName = "wlan0",
            gatewayIp = "192.168.8.1",
            localIp = "192.168.8.50",
            subnetCidr = "192.168.8.0/24",
            isVpnActive = true,
            isMetered = false,
            isConstrained = false,
            transportType = NetworkTransportType.WIFI,
            ssid = "OfficeWiFi",
            bssid = "aa:bb:cc:dd:ee:11",
            physicalNetwork = null,
            hotspotHostState = HotspotHostState.ACTIVE,
        )
        val wifiWithVpn = identifier.identifyCurrentNetwork()!!
        val wifiSnap = identifier.currentSnapshot.value
        assertEquals(ConnectionType.WIFI, wifiSnap.connectionType)
        assertTrue(wifiSnap.isVpnActive)
        assertEquals(HotspotHostState.ACTIVE, wifiSnap.hotspotHostState)

        // USB Tethered gets its own distinct identity & connection type
        src.route = ResolvedRoute(
            interfaceName = "rndis0",
            gatewayIp = "192.168.42.129",
            localIp = "192.168.42.20",
            subnetCidr = "192.168.42.0/24",
            isVpnActive = false,
            isMetered = true,
            isConstrained = false,
            transportType = NetworkTransportType.USB_TETHERED,
            ssid = null,
            bssid = null,
            physicalNetwork = null,
            nameUnavailableReason = NetworkNameAvailabilityReason.NONE,
        )
        val usb = identifier.identifyCurrentNetwork()!!
        assertEquals(ConnectionType.USB_TETHERED, identifier.currentSnapshot.value.connectionType)
        assertNotEquals(wifiWithVpn.fingerprintId, usb.fingerprintId)

        // VPN with null underlying physical network classifies explicitly as VPN_ONLY
        src.route = ResolvedRoute(
            interfaceName = "tun0",
            gatewayIp = null,
            localIp = "10.255.0.2",
            subnetCidr = "10.255.0.0/30",
            isVpnActive = true,
            isMetered = false,
            isConstrained = false,
            transportType = NetworkTransportType.OTHER,
            ssid = null,
            bssid = null,
            physicalNetwork = null,
        )
        identifier.identifyCurrentNetwork()
        assertEquals(ConnectionType.VPN_ONLY, identifier.currentSnapshot.value.connectionType)
        assertTrue(identifier.currentSnapshot.value.isVpnActive)
    }

    @Test
    fun `AppQuotaEvaluator unblocks daily and monthly blocked apps when period rolls over`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val evaluator = AppQuotaEvaluator(ctx)

        val rules = listOf(
            AppRuleRecord("com.daily.blocked", "Daily App", quotaBytes = 10_000L, hotspotShieldBlocked = true, quotaPeriod = "daily"),
            AppRuleRecord("com.monthly.blocked", "Monthly App", quotaBytes = 50_000L, hotspotShieldBlocked = true, quotaPeriod = "monthly"),
            AppRuleRecord("com.manual.blocked", "Manual Block", quotaBytes = null, hotspotShieldBlocked = true, quotaPeriod = "daily"),
        )

        // First call establishes current day/month keys -> nothing unblocked yet
        val firstPass = evaluator.appsToUnblockOnPeriodRollover(rules, nowMs = 1_700_000_000_000L).map { it.appId }
        assertTrue(firstPass.isEmpty())

        // +2 days later -> daily blocked app unblocks, monthly stays blocked, manual no-quota block stays blocked
        val twoDaysLater = evaluator.appsToUnblockOnPeriodRollover(rules, nowMs = 1_700_000_000_000L + 2L * 86_400_000L).map { it.appId }
        assertEquals(listOf("com.daily.blocked"), twoDaysLater)

        // +35 days later (month rollover too) -> both quota apps unblock on rollover, manual block untouched
        val nextMonth = evaluator.appsToUnblockOnPeriodRollover(rules, nowMs = 1_700_000_000_000L + 35L * 86_400_000L).map { it.appId }
        assertTrue("com.daily.blocked" in nextMonth)
        assertTrue("com.monthly.blocked" in nextMonth)
        assertTrue("com.manual.blocked" !in nextMonth)
    }
}
