package com.myapps.networkmonitor.core.monitoring

import com.myapps.networkmonitor.core.model.NetworkNameAvailabilityReason
import com.myapps.networkmonitor.core.model.NetworkTransportType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

private class FakeRouteSource : RouteIdentitySource {
    val version = MutableStateFlow(0L)
    override val connectivityVersion: StateFlow<Long> = version
    var route: ResolvedRoute? = null
    var locationEnabled = true
    var permission = true
    override fun resolveCurrentRoute(): ResolvedRoute? = route
    override fun isLocationServicesEnabled(): Boolean = locationEnabled
    override fun hasLocationPermissionForSsid(): Boolean = permission
    fun switchTo(r: ResolvedRoute?) {
        route = r
        version.value = version.value + 1
    }
}

private fun wifiRoute(
    ssid: String?,
    bssid: String,
    reason: NetworkNameAvailabilityReason = NetworkNameAvailabilityReason.NONE,
) = ResolvedRoute(
    interfaceName = "wlan0",
    gatewayIp = "192.168.1.1",
    localIp = "192.168.1.7",
    subnetCidr = "192.168.1.0/24",
    isVpnActive = false,
    isMetered = false,
    isConstrained = false,
    transportType = NetworkTransportType.WIFI,
    ssid = ssid,
    bssid = bssid,
    physicalNetwork = null,
    nameUnavailableReason = reason,
)

private fun cellularRoute(carrier: String?) = ResolvedRoute(
    interfaceName = "rmnet0",
    gatewayIp = null,
    localIp = "10.1.2.3",
    subnetCidr = "10.1.2.0/24",
    isVpnActive = false,
    isMetered = true,
    isConstrained = false,
    transportType = NetworkTransportType.CELLULAR,
    ssid = null,
    bssid = null,
    physicalNetwork = null,
    carrierName = carrier,
)

class NetworkIdentityProviderTests {

    @Test
    fun `correct ssid is exposed through the single identity source`() {
        val src = FakeRouteSource().apply { route = wifiRoute("\"Sasa gaber\"", "24:79:ef:45:b1:2b") }
        val provider = AndroidNetworkIdentifier(src)
        val id = provider.identifyCurrentNetwork()
        assertEquals("Sasa gaber", id?.ssid)
        assertEquals("Sasa gaber", id?.resolvedDisplayName())
        assertEquals(id, provider.currentIdentity.value)
    }

    @Test
    fun `missing and restricted ssid produce meaningful fallback and keep the reason`() {
        val src = FakeRouteSource().apply {
            route = wifiRoute("<unknown ssid>", "24:79:ef:45:b1:2b", NetworkNameAvailabilityReason.PERMISSION_DENIED)
        }
        val id = AndroidNetworkIdentifier(src).identifyCurrentNetwork()
        assertNull(id?.ssid)
        assertEquals("Wi-Fi — Name unavailable", id?.resolvedDisplayName())
        assertEquals(NetworkNameAvailabilityReason.PERMISSION_DENIED, id?.nameUnavailableReason)

        src.route = wifiRoute(null, "24:79:ef:45:b1:2b", NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED)
        val id2 = AndroidNetworkIdentifier(src).identifyCurrentNetwork()
        assertEquals(NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED, id2?.nameUnavailableReason)
    }

    @Test
    fun `rapid wifi A to B switching never leaks the previous ssid`() {
        val src = FakeRouteSource()
        val provider = AndroidNetworkIdentifier(src)
        src.switchTo(wifiRoute("NetA", "aa:aa:aa:aa:aa:aa"))
        assertEquals("NetA", provider.identifyCurrentNetwork()?.ssid)
        // B is still being resolved by Android (SSID redacted for a moment)
        src.switchTo(wifiRoute(null, "bb:bb:bb:bb:bb:bb"))
        val during = provider.identifyCurrentNetwork()
        assertNull(during?.ssid)
        assertEquals("Wi-Fi — Name unavailable", during?.resolvedDisplayName())
        src.switchTo(wifiRoute("NetB", "bb:bb:bb:bb:bb:bb"))
        assertEquals("NetB", provider.identifyCurrentNetwork()?.ssid)
        // and back to A with unknown ssid: must not resurrect cached NetA
        src.switchTo(wifiRoute(null, "aa:aa:aa:aa:aa:aa"))
        assertNull(provider.identifyCurrentNetwork()?.ssid)
    }

    @Test
    fun `wifi to mobile and mobile to wifi transitions`() {
        val src = FakeRouteSource()
        val provider = AndroidNetworkIdentifier(src)
        src.switchTo(wifiRoute("Sasa gaber", "24:79:ef:45:b1:2b"))
        val wifi = provider.identifyCurrentNetwork()
        src.switchTo(cellularRoute("Vodafone EG"))
        val mobile = provider.identifyCurrentNetwork()
        assertNull(mobile?.ssid)
        assertEquals("Mobile Data — Vodafone EG", mobile?.resolvedDisplayName())
        assertNotEquals(wifi?.fingerprintId, mobile?.fingerprintId)
        src.switchTo(wifiRoute("Sasa gaber", "24:79:ef:45:b1:2b"))
        assertEquals("Sasa gaber", provider.identifyCurrentNetwork()?.resolvedDisplayName())
    }

    @Test
    fun `losing connectivity clears the identity so no stale name is shown`() {
        val src = FakeRouteSource()
        val provider = AndroidNetworkIdentifier(src)
        src.switchTo(wifiRoute("Sasa gaber", "24:79:ef:45:b1:2b"))
        provider.identifyCurrentNetwork()
        src.switchTo(null)
        assertNull(provider.identifyCurrentNetwork())
        assertNull(provider.currentIdentity.value)
    }

    @Test
    fun `connectivity version increments on every network event`() {
        val src = FakeRouteSource()
        val before = src.connectivityVersion.value
        src.switchTo(cellularRoute(null))
        src.switchTo(wifiRoute("X", "cc:cc:cc:cc:cc:cc"))
        assertEquals(before + 2, src.connectivityVersion.value)
    }
}
