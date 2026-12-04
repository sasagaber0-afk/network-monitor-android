package com.myapps.networkmonitor.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkIdentityNamingTests {

    private fun wifi(ssid: String?, hotspot: Boolean = false, friendly: String? = null) = NetworkIdentity(
        fingerprintId = "fp",
        interfaceName = "wlan0",
        transportType = NetworkTransportType.WIFI,
        ssid = ssid,
        isHotspot = hotspot,
        confidence = HotspotConfidence.UNMETERED,
        score = 0,
        userFriendlyName = friendly,
    )

    @Test
    fun `correct plain SSID is returned unchanged`() {
        assertEquals("Sasa gaber", SsidSanitizer.sanitize("Sasa gaber"))
    }

    @Test
    fun `quoted SSID loses exactly one outer quote pair`() {
        assertEquals("My Home WiFi", SsidSanitizer.sanitize("\"My Home WiFi\""))
    }

    @Test
    fun `escaped quote and backslash inside quoted SSID are unescaped`() {
        assertEquals("A\"B \\ C", SsidSanitizer.sanitize("\"A\\\"B \\\\ C\""))
    }

    @Test
    fun `non English SSID is preserved`() {
        assertEquals("شبكة البيت", SsidSanitizer.sanitize("\"شبكة البيت\""))
        assertEquals("شبكة البيت", SsidSanitizer.sanitize("شبكة البيت"))
    }

    @Test
    fun `hex encoded utf8 SSID is decoded`() {
        // "Wi" = 0x5769
        assertEquals("Wi", SsidSanitizer.sanitize("0x5769"))
    }

    @Test
    fun `missing SSID values are rejected`() {
        assertNull(SsidSanitizer.sanitize(null))
        assertNull(SsidSanitizer.sanitize(""))
        assertNull(SsidSanitizer.sanitize("   "))
    }

    @Test
    fun `restricted SSID sentinels are rejected`() {
        assertNull(SsidSanitizer.sanitize("<unknown ssid>"))
        assertNull(SsidSanitizer.sanitize("\"<unknown ssid>\""))
        assertNull(SsidSanitizer.sanitize("<UNKNOWN SSID>"))
        assertNull(SsidSanitizer.sanitize("<redacted>"))
        assertNull(SsidSanitizer.sanitize("0x"))
        assertNull(SsidSanitizer.sanitize("0x0"))
        assertNull(SsidSanitizer.sanitize("0x0000"))
    }

    @Test
    fun `bssid and gateway addresses are never used as a network name`() {
        assertNull(SsidSanitizer.sanitize("24:79:ef:45:b1:2b"))
        assertNull(SsidSanitizer.sanitize("192.168.1.1"))
    }

    @Test
    fun `carrier sanitizer accepts real names and rejects placeholders`() {
        assertEquals("Vodafone EG", SsidSanitizer.sanitizeCarrierName(" Vodafone EG "))
        assertNull(SsidSanitizer.sanitizeCarrierName("Emergency calls only"))
        assertNull(SsidSanitizer.sanitizeCarrierName("No service"))
        assertNull(SsidSanitizer.sanitizeCarrierName(""))
        assertNull(SsidSanitizer.sanitizeCarrierName(null))
    }

    @Test
    fun `fallback names are meaningful when real name is unavailable`() {
        assertEquals("Wi-Fi — Name unavailable", NetworkDisplayNameResolver.resolve(wifi("<unknown ssid>")))
        assertEquals("Wi-Fi — Name unavailable", NetworkDisplayNameResolver.resolve(wifi(null)))
        assertEquals("Hotspot — Name unavailable", NetworkDisplayNameResolver.resolve(wifi(null, hotspot = true)))
        val cellular = wifi(null).copy(transportType = NetworkTransportType.CELLULAR, interfaceName = "rmnet0")
        assertEquals("Mobile Data", NetworkDisplayNameResolver.resolve(cellular))
        assertEquals("Mobile Data — Vodafone EG", NetworkDisplayNameResolver.resolve(cellular.copy(carrierName = "Vodafone EG")))
        val eth = wifi(null).copy(transportType = NetworkTransportType.ETHERNET)
        assertEquals("Ethernet", NetworkDisplayNameResolver.resolve(eth))
    }

    @Test
    fun `user friendly name wins over everything`() {
        assertEquals("Home", NetworkDisplayNameResolver.resolve(wifi("Sasa gaber", friendly = "Home")))
    }

    @Test
    fun `wifi ssid never leaks onto non wifi transports`() {
        val cellular = wifi("Sasa gaber").copy(transportType = NetworkTransportType.CELLULAR)
        assertEquals("Mobile Data", NetworkDisplayNameResolver.resolve(cellular))
    }

    @Test
    fun `hints explain exact permission needs per Android version`() {
        val old = NetworkDisplayNameResolver.unavailabilityHint(NetworkNameAvailabilityReason.PERMISSION_DENIED, 30)
        val new = NetworkDisplayNameResolver.unavailabilityHint(NetworkNameAvailabilityReason.PERMISSION_DENIED, 34)
        assertNotNull(old)
        assertNotNull(new)
        assertTrue(old!!.contains("Location"))
        assertTrue(!old.contains("Nearby"))
        assertTrue(new!!.contains("Nearby Wi-Fi"))
        assertTrue(
            NetworkDisplayNameResolver.unavailabilityHint(NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED, 34)!!
                .contains("Location Services"),
        )
        assertNotNull(NetworkDisplayNameResolver.unavailabilityHint(NetworkNameAvailabilityReason.SYSTEM_REDACTED, 34))
        assertNull(NetworkDisplayNameResolver.unavailabilityHint(NetworkNameAvailabilityReason.NONE, 34))
    }

    @Test
    fun `every UI surface resolves the same name`() {
        val id = wifi("\"Sasa gaber\"")
        val overview = id.resolvedDisplayName()
        val stored = NetworkDisplayNameResolver.resolveForStored(null, "\"Sasa gaber\"", "wifi", false)
        val formatter = NetworkDisplayNameFormatter.format(id)
        assertEquals("Sasa gaber", overview)
        assertEquals(overview, stored)
        assertEquals(overview, formatter)
    }
}
