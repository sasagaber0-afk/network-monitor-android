package com.myapps.networkmonitor.core.model

import java.security.MessageDigest
import java.util.Locale

object MacAddressUtils {
    private val macRegex = Regex(
        "([0-9a-fA-F]{1,2}[:-][0-9a-fA-F]{1,2}[:-][0-9a-fA-F]{1,2}[:-][0-9a-fA-F]{1,2}[:-][0-9a-fA-F]{1,2}[:-][0-9a-fA-F]{1,2})"
    )

    fun normalizeMac(mac: String): String? {
        val clean = mac.trim()
        val parts = clean.split(':', '-')
        if (parts.size != 6) return null
        val bytes = parts.map { part ->
            if (part.isEmpty() || part.length > 2) return null
            part.toIntOrNull(16) ?: return null
        }
        return bytes.joinToString(":") { String.format(Locale.US, "%02x", it) }
    }

    fun extractMac(text: String): String? {
        val match = macRegex.find(text) ?: return null
        return normalizeMac(match.groupValues[1])
    }

    fun isRandomizedMac(mac: String): Boolean {
        val norm = normalizeMac(mac) ?: return false
        val firstOctet = norm.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstOctet and 0x02) != 0
    }
}

object SubnetCalculator {
    private val iosHotspotSubnets = setOf("172.20.10.0/28")
    private val androidHotspotGateways = setOf("192.168.43.1", "192.168.225.1")
    private val androidHotspotSubnets = setOf("192.168.43.0/24", "192.168.225.0/24")

    fun parseIPv4(ip: String): Long? {
        val clean = ip.trim()
        val parts = clean.split('.')
        if (parts.size != 4) return null
        var acc = 0L
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            val oct = p.toIntOrNull() ?: return null
            if (oct !in 0..255) return null
            acc = (acc shl 8) or oct.toLong()
        }
        return acc and 0xFFFF_FFFFL
    }

    fun formatIPv4(value: Long): String {
        val v = value and 0xFFFF_FFFFL
        return "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    }

    fun calculateSubnetCidr(ip: String, prefixLength: Int): String? {
        if (prefixLength !in 0..32) return null
        val ipVal = parseIPv4(ip) ?: return null
        val mask = if (prefixLength == 0) 0L else (0xFFFF_FFFFL shl (32 - prefixLength)) and 0xFFFF_FFFFL
        return "${formatIPv4(ipVal and mask)}/$prefixLength"
    }

    fun calculateSubnetCidr(ip: String, mask: String): String? {
        val ipVal = parseIPv4(ip) ?: return null
        val maskVal = parseIPv4(mask) ?: return null
        val prefix = java.lang.Long.bitCount(maskVal)
        return "${formatIPv4(ipVal and maskVal)}/$prefix"
    }

    fun isCanonicalIosHotspot(gatewayIp: String?, subnetCidr: String?): Boolean =
        gatewayIp?.trim() == "172.20.10.1" || subnetCidr?.trim() in iosHotspotSubnets

    fun isCanonicalAndroidHotspot(gatewayIp: String?, subnetCidr: String?): Boolean =
        gatewayIp?.trim() in androidHotspotGateways || subnetCidr?.trim() in androidHotspotSubnets
}

object PrivateIpGuard {
    fun isPrivateLocalIPv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true
            a == 192 && b == 168 -> true
            a == 172 && b in 16..31 -> true
            a == 169 && b == 254 -> true
            else -> false
        }
    }

    fun isLoopbackAddress(host: String): Boolean {
        val clean = host.trim().lowercase(Locale.US).removePrefix("[").removeSuffix("]")
        if (clean in setOf("localhost", "::1", "::", "0.0.0.0")) return true
        val v4 = SubnetCalculator.parseIPv4(clean) ?: return false
        return ((v4 ushr 24) and 0xFFL) == 127L
    }
}

data class LayeredIdentityResult(
    val fingerprintId: String,
    val identitySource: IdentitySource,
    val identityConfidence: IdentityConfidence,
)

object NetworkFingerprintCalculator {
    private val redactedMacs = setOf("02:00:00:00:00:00", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")

    fun computeFingerprint(
        gatewayMacOrBssid: String?,
        subnetCidr: String?,
        interfaceOrTransportKey: String,
    ): String {
        val normalizedMac = gatewayMacOrBssid?.let { MacAddressUtils.normalizeMac(it) } ?: "no_gateway_mac"
        val normalizedCidr = (subnetCidr ?: "no_subnet_cidr").lowercase(Locale.US).trim()
        val normalizedIf = interfaceOrTransportKey.lowercase(Locale.US).trim()
        return sha256Hex("$normalizedMac|$normalizedCidr|$normalizedIf")
    }

    /**
     * Layered persistent identity resolution that:
     * - Distinguishes distinct routers even when SSIDs match (via BSSID or gateway+subnet).
     * - Keeps cellular SIM/carrier identity stable across transient IP/interface resets.
     * - Never falls back to volatile client IP addresses or redacted placeholder MACs (02:00:00:00:00:00).
     */
    fun computeLayeredIdentity(
        transportType: NetworkTransportType,
        bssidOrGatewayMac: String?,
        ssid: String?,
        carrierName: String?,
        subscriptionKey: String?,
        gatewayIp: String?,
        subnetCidr: String?,
        interfaceName: String,
    ): LayeredIdentityResult {
        val cleanMac = bssidOrGatewayMac
            ?.let { MacAddressUtils.normalizeMac(it) }
            ?.takeUnless { it in redactedMacs }
        val cleanSsid = SsidSanitizer.sanitize(ssid)?.lowercase(Locale.US)
        val cleanGateway = gatewayIp?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCidr = subnetCidr?.lowercase(Locale.US)?.trim()?.takeIf { it.isNotEmpty() }
        val cleanCarrier = SsidSanitizer.sanitizeCarrierName(carrierName)?.lowercase(Locale.US)
        val cleanSub = subscriptionKey?.trim()?.takeIf { it.isNotEmpty() }
        val cleanIface = interfaceName.lowercase(Locale.US).trim().ifEmpty { transportType.wireValue }

        return when (transportType) {
            NetworkTransportType.WIFI -> when {
                cleanMac != null -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("wifi_bssid|$cleanMac|${cleanCidr ?: "no_cidr"}"),
                    identitySource = IdentitySource.WIFI_BSSID_SUBNET,
                    identityConfidence = IdentityConfidence.HIGH,
                )
                cleanSsid != null && (cleanGateway != null || cleanCidr != null) -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("wifi_ssid_gw|$cleanSsid|${cleanGateway ?: "no_gw"}|${cleanCidr ?: "no_cidr"}"),
                    identitySource = IdentitySource.WIFI_SSID_GATEWAY,
                    identityConfidence = IdentityConfidence.MEDIUM,
                )
                cleanGateway != null || cleanCidr != null -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("wifi_gw|${cleanGateway ?: "no_gw"}|${cleanCidr ?: "no_cidr"}"),
                    identitySource = IdentitySource.GATEWAY_SUBNET,
                    identityConfidence = IdentityConfidence.LOW,
                )
                else -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("wifi_iface|$cleanIface"),
                    identitySource = IdentitySource.INTERFACE_FALLBACK,
                    identityConfidence = IdentityConfidence.RESTRICTED,
                )
            }
            NetworkTransportType.CELLULAR -> when {
                cleanSub != null || cleanCarrier != null -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("cell|${cleanSub ?: "sub0"}|${cleanCarrier ?: "carrier_unknown"}"),
                    identitySource = IdentitySource.CELLULAR_CARRIER,
                    identityConfidence = if (cleanCarrier != null) IdentityConfidence.HIGH else IdentityConfidence.MEDIUM,
                )
                else -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("cell_iface|${transportType.wireValue}"),
                    identitySource = IdentitySource.INTERFACE_FALLBACK,
                    identityConfidence = IdentityConfidence.LOW,
                )
            }
            else -> when {
                cleanMac != null -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("${transportType.wireValue}_mac|$cleanMac|${cleanCidr ?: "no_cidr"}"),
                    identitySource = IdentitySource.WIFI_BSSID_SUBNET,
                    identityConfidence = IdentityConfidence.HIGH,
                )
                cleanGateway != null || cleanCidr != null -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("${transportType.wireValue}_gw|${cleanGateway ?: "no_gw"}|${cleanCidr ?: "no_cidr"}"),
                    identitySource = IdentitySource.GATEWAY_SUBNET,
                    identityConfidence = IdentityConfidence.MEDIUM,
                )
                else -> LayeredIdentityResult(
                    fingerprintId = sha256Hex("${transportType.wireValue}_iface|$cleanIface"),
                    identitySource = IdentitySource.INTERFACE_FALLBACK,
                    identityConfidence = IdentityConfidence.LOW,
                )
            }
        }
    }

    private fun sha256Hex(payload: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.US, it) }
    }
}

object NetworkDisplayNameFormatter {
    fun format(
        friendlyName: String?,
        ssid: String?,
        transportType: NetworkTransportType,
        interfaceName: String,
        gatewayIp: String?,
        gatewayMac: String?,
        isHotspot: Boolean,
        carrierName: String? = null,
    ): String {
        val base = NetworkDisplayNameResolver.resolve(
            NetworkIdentity(
                fingerprintId = "",
                gatewayMac = gatewayMac,
                gatewayIp = gatewayIp,
                interfaceName = interfaceName,
                transportType = transportType,
                ssid = ssid,
                carrierName = carrierName,
                isHotspot = isHotspot,
                confidence = HotspotConfidence.UNMETERED,
                score = 0,
                userFriendlyName = friendlyName,
            )
        )
        return base
    }

    fun format(identity: NetworkIdentity): String = NetworkDisplayNameResolver.resolve(identity)
}

/**
 * Pure decoupled counter rate engine reproducing baselines, independent Rx/Tx resets,
 * checkpoint seeding across process restarts, and VPN overlap deduplication.
 */
class TrafficRateCalculator {
    private var activeInterface: String? = null
    private var lastBytesIn: Long? = null
    private var lastBytesOut: Long? = null
    private var lastTimestampNanos: Long? = null
    private var lastVpnOverlapIn: Long? = null
    private var lastVpnOverlapOut: Long? = null

    fun resetBaseline() {
        lastBytesIn = null
        lastBytesOut = null
        lastTimestampNanos = null
        lastVpnOverlapIn = null
        lastVpnOverlapOut = null
    }

    fun seedBaseline(
        interfaceName: String,
        bytesIn: Long,
        bytesOut: Long,
        timestampNanos: Long,
        vpnOverlapIn: Long = 0L,
        vpnOverlapOut: Long = 0L,
    ) {
        activeInterface = interfaceName
        lastBytesIn = bytesIn
        lastBytesOut = bytesOut
        lastTimestampNanos = timestampNanos
        lastVpnOverlapIn = vpnOverlapIn
        lastVpnOverlapOut = vpnOverlapOut
    }

    fun sample(
        counters: InterfaceCounters,
        nowEpochMs: Long = System.currentTimeMillis(),
        vpnOverlapRxBytes: Long = 0L,
        vpnOverlapTxBytes: Long = 0L,
    ): TrafficTick {
        val prevIn = lastBytesIn
        val prevOut = lastBytesOut
        val prevNs = lastTimestampNanos
        val prevVpnIn = lastVpnOverlapIn ?: 0L
        val prevVpnOut = lastVpnOverlapOut ?: 0L

        val sameInterface = activeInterface == counters.interfaceName
        val hasBaseline = prevIn != null && prevOut != null && prevNs != null
        if (!sameInterface || !hasBaseline) {
            activeInterface = counters.interfaceName
            lastBytesIn = counters.bytesIn
            lastBytesOut = counters.bytesOut
            lastTimestampNanos = counters.timestampNanos
            lastVpnOverlapIn = vpnOverlapRxBytes
            lastVpnOverlapOut = vpnOverlapTxBytes
            return TrafficTick(
                interfaceName = counters.interfaceName,
                bytesInDelta = 0L,
                bytesOutDelta = 0L,
                bytesInPerSec = 0.0,
                bytesOutPerSec = 0.0,
                isInterfaceReset = false,
                timestampEpochMs = nowEpochMs,
            )
        }

        val resetIn = counters.bytesIn < prevIn
        val resetOut = counters.bytesOut < prevOut
        val rawDeltaIn = if (resetIn) counters.bytesIn.coerceAtLeast(0L) else (counters.bytesIn - prevIn)
        val rawDeltaOut = if (resetOut) counters.bytesOut.coerceAtLeast(0L) else (counters.bytesOut - prevOut)

        val vpnDeltaIn = if (vpnOverlapRxBytes >= prevVpnIn) vpnOverlapRxBytes - prevVpnIn else vpnOverlapRxBytes.coerceAtLeast(0L)
        val vpnDeltaOut = if (vpnOverlapTxBytes >= prevVpnOut) vpnOverlapTxBytes - prevVpnOut else vpnOverlapTxBytes.coerceAtLeast(0L)

        // When TrafficStats.getTotal* includes tun0 alongside physical wlan0/rmnet0, deduct tun/relay overlap
        // rather than double-counting 2x while ensuring delta never drops below zero.
        val deltaIn = (rawDeltaIn - vpnDeltaIn).coerceAtLeast(0L)
        val deltaOut = (rawDeltaOut - vpnDeltaOut).coerceAtLeast(0L)

        val deltaNs = if (counters.timestampNanos > prevNs) counters.timestampNanos - prevNs else 0L
        val deltaSeconds = deltaNs / 1_000_000_000.0
        val rateIn = if (deltaSeconds > 0.0) deltaIn / deltaSeconds else 0.0
        val rateOut = if (deltaSeconds > 0.0) deltaOut / deltaSeconds else 0.0

        lastBytesIn = counters.bytesIn
        lastBytesOut = counters.bytesOut
        lastTimestampNanos = counters.timestampNanos
        lastVpnOverlapIn = vpnOverlapRxBytes
        lastVpnOverlapOut = vpnOverlapTxBytes

        return TrafficTick(
            interfaceName = counters.interfaceName,
            bytesInDelta = deltaIn,
            bytesOutDelta = deltaOut,
            bytesInPerSec = rateIn,
            bytesOutPerSec = rateOut,
            isInterfaceReset = resetIn || resetOut,
            timestampEpochMs = nowEpochMs,
        )
    }
}
