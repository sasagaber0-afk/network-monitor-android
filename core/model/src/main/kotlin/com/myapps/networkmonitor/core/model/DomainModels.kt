package com.myapps.networkmonitor.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class NetworkTransportType(val wireValue: String) {
    WIFI("wifi"),
    ETHERNET("ethernet"),
    USB_TETHERED("usbTethered"),
    BLUETOOTH_PAN("bluetoothPAN"),
    CELLULAR("cellular"),
    OTHER("other"),
}

@Serializable
enum class HotspotConfidence(val wireValue: String) {
    CONFIRMED("confirmed"),
    PROBABLE("probable"),
    UNMETERED("unmetered"),
    USER_OVERRIDDEN("userOverridden"),
}

@Serializable
data class NetworkIdentity(
    val fingerprintId: String,
    val gatewayMac: String? = null,
    val gatewayIp: String? = null,
    val subnetCidr: String? = null,
    val interfaceName: String,
    val transportType: NetworkTransportType,
    val ssid: String? = null,
    val carrierName: String? = null,
    val isHotspot: Boolean,
    val confidence: HotspotConfidence,
    val score: Int,
    val detectionReasons: List<String> = emptyList(),
    val userFriendlyName: String? = null,
    val userOverrideHotspot: Boolean? = null,
    val displayName: String = "",
    val nameUnavailableReason: NetworkNameAvailabilityReason = NetworkNameAvailabilityReason.NONE,
    val connectionType: ConnectionType = ConnectionType.fromTransport(transportType, isHotspot),
    val isVpnActive: Boolean = false,
    val isMetered: Boolean = isHotspot || transportType == NetworkTransportType.CELLULAR,
    val isRoaming: Boolean = false,
    val isValidated: Boolean = false,
    val hotspotHostState: HotspotHostState = HotspotHostState.UNKNOWN,
    val identitySource: IdentitySource = IdentitySource.UNAVAILABLE,
    val identityConfidence: IdentityConfidence = IdentityConfidence.LOW,
    val measurementSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val measurementQuality: MeasurementQuality = MeasurementQuality.UNAVAILABLE,
) {
    fun resolvedDisplayName(): String = NetworkDisplayNameResolver.resolve(this)

    fun toSnapshot(
        localIp: String? = null,
        networkHandle: Long? = null,
        hasInternet: Boolean = true,
        timestampEpochMs: Long = System.currentTimeMillis(),
    ): NetworkSnapshot = NetworkSnapshot(
        stableIdentityId = fingerprintId,
        displayName = displayName.ifBlank { resolvedDisplayName() },
        connectionType = connectionType,
        underlyingTransport = transportType,
        isVpnActive = isVpnActive,
        networkHandle = networkHandle,
        ssid = ssid,
        bssid = gatewayMac,
        carrierName = carrierName,
        interfaceName = interfaceName,
        localIp = localIp,
        gatewayIp = gatewayIp,
        subnetCidr = subnetCidr,
        isMetered = isMetered,
        isRoaming = isRoaming,
        isValidated = isValidated,
        hasInternet = hasInternet,
        hotspotClientDetected = isHotspot,
        hotspotClientConfidence = confidence,
        hotspotHostState = hotspotHostState,
        identitySource = identitySource,
        identityConfidence = identityConfidence,
        nameUnavailableReason = nameUnavailableReason,
        measurementSource = measurementSource,
        measurementQuality = measurementQuality,
        timestampEpochMs = timestampEpochMs,
    )
}

data class InterfaceCounters(
    val interfaceName: String,
    val bytesIn: Long,
    val bytesOut: Long,
    val packetsIn: Long = 0L,
    val packetsOut: Long = 0L,
    val timestampNanos: Long,
)

data class TrafficTick(
    val interfaceName: String,
    val bytesInDelta: Long,
    val bytesOutDelta: Long,
    val bytesInPerSec: Double,
    val bytesOutPerSec: Double,
    val isInterfaceReset: Boolean,
    val timestampEpochMs: Long,
)

enum class SpeedUnitFormat { DECIMAL, BINARY }

@Serializable
enum class SpeedDisplayUnit(val wireValue: String, val title: String) {
    BYTES_PER_SECOND("B/s", "Bytes/s (KB/s, MB/s)"),
    BITS_PER_SECOND("bps", "Bits/s (Kbps, Mbps)"),
}

@Serializable
enum class MenuBarContentMode(val wireValue: String) {
    DOWN_AND_UP("down_and_up"),
    DOWN_ONLY("down_only"),
    DOWN_UP_PING("down_up_ping"),
    DOWN_UP_REMAINING("down_up_remaining"),
}

@Serializable
enum class TickerDisplayStyle(val wireValue: String) {
    SINGLE_LINE("singleLine"),
    STACKED_TWO_LINE("stackedTwoLine"),
}

@Serializable
enum class AppQuotaAction(val wireValue: String, val label: String) {
    NOTIFY("notify", "Notify Only"),
    PAUSE("pause", "Pause App Network"),
    QUIT("quit", "Block & Alert Force-Stop"),
}

@Serializable
data class AppRuleRecord(
    val appId: String,
    val displayName: String,
    val quotaBytes: Long? = null,
    val quotaHotspotOnly: Boolean = false,
    val quotaAction: AppQuotaAction = AppQuotaAction.NOTIFY,
    val downloadLimitBps: Long? = null,
    val uploadLimitBps: Long? = null,
    val hotspotShieldBlocked: Boolean = false,
    val quotaPeriod: String = "daily",
)

data class LiveAppTraffic(
    val appId: String,
    val displayName: String,
    val uid: Int,
    val downloadRateBps: Double,
    val uploadRateBps: Double,
    val sessionBytesIn: Long,
    val sessionBytesOut: Long,
    val isPaused: Boolean = false,
    val hasActiveRule: Boolean = false,
)

enum class QuotaAlertSeverity(val rank: Int) {
    INFORMATIONAL(0),
    CAUTION(1),
    URGENT(2),
    CRITICAL(3),
}

enum class StatusTint { NONE, ORANGE, RED }

data class QuotaNotificationEvent(
    val id: String,
    val title: String,
    val body: String,
    val severity: QuotaAlertSeverity,
    val threshold: Int,
    val culpritAppId: String? = null,
    val culpritDisplayName: String? = null,
)

data class VisualAlertState(
    val statusTint: StatusTint = StatusTint.NONE,
    val bannerTitle: String? = null,
    val bannerBody: String? = null,
    val severity: QuotaAlertSeverity? = null,
)

enum class NetworkUsagePeriod(val shortLabel: String) {
    TODAY("Today"),
    SEVEN_DAYS("7D"),
    MONTH("Month"),
    ALL_TIME("All"),
}

enum class BandwidthHistoryRange(val days: Int?, val label: String) {
    HOURS_24(null, "24 Hours"),
    DAYS_7(7, "7 Days"),
    DAYS_30(30, "30 Days"),
}

data class LatencyStats(
    val routerPingMs: Double? = null,
    val internetPingMs: Double? = null,
    val jitterMs: Double? = null,
    val packetLossPercent: Double = 0.0,
)

data class PublicIpInfo(
    val ip: String,
    val isp: String? = null,
    val city: String? = null,
    val country: String? = null,
)

data class SpeedTestResult(
    val pingMs: Double? = null,
    val downloadBps: Double? = null,
    val uploadBps: Double? = null,
    val phase: String = "Idle",
    val error: String? = null,
)

data class UsageSlice(
    val bytesIn: Long = 0L,
    val bytesOut: Long = 0L,
) {
    val total: Long get() = bytesIn + bytesOut
}
