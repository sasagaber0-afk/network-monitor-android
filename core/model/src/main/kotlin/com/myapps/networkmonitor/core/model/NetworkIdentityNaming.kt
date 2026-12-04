package com.myapps.networkmonitor.core.model

import kotlinx.serialization.Serializable
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

@Serializable
enum class NetworkNameAvailabilityReason {
    NONE,
    PERMISSION_DENIED,
    LOCATION_SERVICES_DISABLED,
    SYSTEM_REDACTED,
    UNAVAILABLE,
}

object SsidSanitizer {
    private val sentinelValues = setOf(
        "<unknown ssid>",
        "unknown ssid",
        "<redacted>",
        "<ssid redacted>",
        "0x",
        "0x0",
    )
    private val ipv4Regex = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")
    private val macRegex = Regex("""^([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}$""")
    private val hexLiteralRegex = Regex("""^0[xX]([0-9a-fA-F]+)$""")
    private val invalidCarrierValues = setOf(
        "emergency calls only",
        "no service",
        "searching for service",
        "unknown",
        "null",
    )

    fun sanitize(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null

        val wasQuoted = trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')
        val unquoted = if (wasQuoted) {
            unescapeQuotedSsid(trimmed.substring(1, trimmed.length - 1)).trim()
        } else {
            trimmed
        }

        if (isSentinelOrAddress(unquoted)) return null

        val hexMatch = hexLiteralRegex.matchEntire(unquoted)
        val candidate = if (hexMatch != null) {
            val hexDigits = hexMatch.groupValues[1]
            if (hexDigits.all { it == '0' }) return null
            if (!wasQuoted) decodeStrictUtf8Hex(hexDigits) ?: return null else unquoted
        } else {
            unquoted
        }

        val finalValue = candidate.trim()
        return finalValue.takeUnless { isSentinelOrAddress(it) }
    }

    fun sanitizeCarrierName(raw: String?): String? {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = clean.lowercase(Locale.US)
        if (lower in invalidCarrierValues) return null
        if (ipv4Regex.matches(clean) || macRegex.matches(clean)) return null
        return clean
    }

    private fun unescapeQuotedSsid(inner: String): String {
        if ('\\' !in inner) return inner
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                if (next == '"' || next == '\\') {
                    sb.append(next)
                    i += 2
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun decodeStrictUtf8Hex(hexDigits: String): String? {
        if (hexDigits.length % 2 != 0) return null
        val bytes = ByteArray(hexDigits.length / 2)
        for (i in bytes.indices) {
            val idx = i * 2
            val value = hexDigits.substring(idx, idx + 2).toIntOrNull(16) ?: return null
            bytes[i] = value.toByte()
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            if (decoded.any { it.isISOControl() && it != '\t' }) null else decoded
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun isSentinelOrAddress(value: String): Boolean {
        if (value.isBlank()) return true
        val lower = value.lowercase(Locale.US)
        if (lower in sentinelValues) return true
        if (hexLiteralRegex.matches(value) && value.substring(2).all { it == '0' }) return true
        if (ipv4Regex.matches(value) || macRegex.matches(value)) return true
        return false
    }
}

object NetworkDisplayNameResolver {
    fun resolve(identity: NetworkIdentity): String {
        val custom = identity.userFriendlyName?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) return custom

        return when (identity.transportType) {
            NetworkTransportType.WIFI -> {
                SsidSanitizer.sanitize(identity.ssid)
                    ?: if (identity.isHotspot) "Hotspot — Name unavailable" else "Wi-Fi — Name unavailable"
            }
            NetworkTransportType.CELLULAR -> {
                val carrier = SsidSanitizer.sanitizeCarrierName(identity.carrierName)
                if (carrier != null) "Mobile Data — $carrier" else "Mobile Data"
            }
            NetworkTransportType.ETHERNET -> "Ethernet"
            NetworkTransportType.USB_TETHERED -> {
                if (identity.isHotspot) "Hotspot — Name unavailable" else "USB Tethering"
            }
            NetworkTransportType.BLUETOOTH_PAN -> "Bluetooth Tethering"
            NetworkTransportType.OTHER -> {
                if (identity.isHotspot) "Hotspot — Name unavailable" else "Network — Name unavailable"
            }
        }
    }

    fun resolveForStored(
        userFriendlyName: String?,
        ssid: String?,
        transportWireValue: String,
        isHotspot: Boolean,
        carrierName: String? = null,
    ): String {
        val custom = userFriendlyName?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) return custom
        val transport = NetworkTransportType.entries.firstOrNull { it.wireValue == transportWireValue }
            ?: NetworkTransportType.OTHER
        return resolve(
            NetworkIdentity(
                fingerprintId = "",
                interfaceName = "",
                transportType = transport,
                ssid = ssid,
                carrierName = carrierName,
                isHotspot = isHotspot,
                confidence = HotspotConfidence.UNMETERED,
                score = 0,
            )
        )
    }

    fun unavailabilityHint(reason: NetworkNameAvailabilityReason, sdkInt: Int): String? = when (reason) {
        NetworkNameAvailabilityReason.NONE -> null
        NetworkNameAvailabilityReason.PERMISSION_DENIED -> {
            if (sdkInt >= 33) {
                "Wi-Fi name hidden by Android: grant Location (Precise) and Nearby Wi-Fi Devices permissions so the app can read the current SSID."
            } else {
                "Wi-Fi name hidden by Android: grant Location (Fine) permission so the app can read the current SSID."
            }
        }
        NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED ->
            "Wi-Fi name hidden by Android: turn on device Location Services so Android exposes the current Wi-Fi SSID."
        NetworkNameAvailabilityReason.SYSTEM_REDACTED ->
            "Wi-Fi name is currently unavailable or redacted by Android for this connection."
        NetworkNameAvailabilityReason.UNAVAILABLE ->
            "Network name is currently unavailable from Android."
    }
}
