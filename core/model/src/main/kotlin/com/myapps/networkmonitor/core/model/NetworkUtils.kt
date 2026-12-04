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

object NetworkFingerprintCalculator {
    fun computeFingerprint(
        gatewayMacOrBssid: String?,
        subnetCidr: String?,
        interfaceOrTransportKey: String,
    ): String {
        val normalizedMac = gatewayMacOrBssid?.let { MacAddressUtils.normalizeMac(it) } ?: "no_gateway_mac"
        val normalizedCidr = (subnetCidr ?: "no_subnet_cidr").lowercase(Locale.US).trim()
        val normalizedIf = interfaceOrTransportKey.lowercase(Locale.US).trim()
        val payload = "$normalizedMac|$normalizedCidr|$normalizedIf"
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
    ): String {
        val custom = friendlyName?.trim()
        if (!custom.isNullOrEmpty()) return custom

        if (transportType == NetworkTransportType.WIFI) {
            val rawSsid = ssid?.trim()?.removePrefix("\"")?.removeSuffix("\"")
            if (!rawSsid.isNullOrEmpty()) {
                val lower = rawSsid.lowercase(Locale.US)
                if (lower != "<redacted>" && lower != "<ssid redacted>" && lower != "<unknown ssid>") {
                    return rawSsid
                }
            }
        }

        val base = if (isHotspot) {
            when (transportType) {
                NetworkTransportType.USB_TETHERED -> "USB Hotspot"
                NetworkTransportType.BLUETOOTH_PAN -> "Bluetooth Hotspot"
                else -> "Personal Hotspot"
            }
        } else {
            when (transportType) {
                NetworkTransportType.WIFI -> "Wi-Fi"
                NetworkTransportType.ETHERNET -> "Ethernet"
                NetworkTransportType.USB_TETHERED -> "USB Network"
                NetworkTransportType.BLUETOOTH_PAN -> "Bluetooth PAN"
                NetworkTransportType.CELLULAR -> "Mobile Data"
                NetworkTransportType.OTHER -> "Network $interfaceName"
            }
        }

        val macSuffix = gatewayMac?.trim()?.takeIf { it.isNotEmpty() }?.let { mac ->
            val octets = mac.split(':')
            if (octets.size >= 2) octets.takeLast(2).joinToString(":") else mac
        }
        val cleanIp = gatewayIp?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            cleanIp != null && macSuffix != null -> "$base ($cleanIp • $macSuffix)"
            cleanIp != null -> "$base ($cleanIp)"
            macSuffix != null -> "$base ($macSuffix)"
            else -> "$base ($interfaceName)"
        }
    }

    fun format(identity: NetworkIdentity): String = format(
        friendlyName = identity.userFriendlyName,
        ssid = identity.ssid,
        transportType = identity.transportType,
        interfaceName = identity.interfaceName,
        gatewayIp = identity.gatewayIp,
        gatewayMac = identity.gatewayMac,
        isHotspot = identity.isHotspot,
    )
}

/**
 * Pure decoupled counter rate engine reproducing TrafficMonitor.swift baselines and independent Rx/Tx resets.
 */
class TrafficRateCalculator {
    private var activeInterface: String? = null
    private var lastBytesIn: Long? = null
    private var lastBytesOut: Long? = null
    private var lastTimestampNanos: Long? = null

    fun resetBaseline() {
        lastBytesIn = null
        lastBytesOut = null
        lastTimestampNanos = null
    }

    fun sample(counters: InterfaceCounters, nowEpochMs: Long = System.currentTimeMillis()): TrafficTick {
        val prevIn = lastBytesIn
        val prevOut = lastBytesOut
        val prevNs = lastTimestampNanos

        val sameInterface = activeInterface == counters.interfaceName
        val hasBaseline = prevIn != null && prevOut != null && prevNs != null
        if (!sameInterface || !hasBaseline) {
            activeInterface = counters.interfaceName
            lastBytesIn = counters.bytesIn
            lastBytesOut = counters.bytesOut
            lastTimestampNanos = counters.timestampNanos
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
        val deltaIn = if (resetIn) counters.bytesIn.coerceAtLeast(0L) else (counters.bytesIn - prevIn)
        val deltaOut = if (resetOut) counters.bytesOut.coerceAtLeast(0L) else (counters.bytesOut - prevOut)

        val deltaNs = if (counters.timestampNanos > prevNs) counters.timestampNanos - prevNs else 0L
        val deltaSeconds = deltaNs / 1_000_000_000.0
        val rateIn = if (deltaSeconds > 0.0) deltaIn / deltaSeconds else 0.0
        val rateOut = if (deltaSeconds > 0.0) deltaOut / deltaSeconds else 0.0

        lastBytesIn = counters.bytesIn
        lastBytesOut = counters.bytesOut
        lastTimestampNanos = counters.timestampNanos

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
