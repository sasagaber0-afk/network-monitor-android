package com.myapps.networkmonitor.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ConnectionType(val wireValue: String, val displayLabelEn: String, val displayLabelAr: String) {
    WIFI("wifi", "Wi-Fi", "واي فاي"),
    MOBILE_DATA("mobileData", "Mobile Data", "بيانات الهاتف"),
    ETHERNET("ethernet", "Ethernet", "إيثرنت (سلكي)"),
    HOTSPOT_HOST("hotspotHost", "Device Hotspot (Tethering)", "نقطة اتصال من الجهاز"),
    HOTSPOT_CLIENT("hotspotClient", "Wi-Fi Hotspot Client", "متصل بنقطة اتصال"),
    USB_TETHERED("usbTethered", "USB Tethering", "ربط USB"),
    BLUETOOTH_PAN("bluetoothPan", "Bluetooth Tethering", "ربط بلوتوث"),
    VPN_ONLY("vpnOnly", "VPN (Physical Transport Unknown)", "VPN (النقل الأساسي غير محدد)"),
    DISCONNECTED("disconnected", "Disconnected", "غير متصل"),
    UNKNOWN("unknown", "Unknown", "غير معروف"),
    ;

    fun toTransportType(): NetworkTransportType = when (this) {
        WIFI, HOTSPOT_HOST, HOTSPOT_CLIENT -> NetworkTransportType.WIFI
        MOBILE_DATA -> NetworkTransportType.CELLULAR
        ETHERNET -> NetworkTransportType.ETHERNET
        USB_TETHERED -> NetworkTransportType.USB_TETHERED
        BLUETOOTH_PAN -> NetworkTransportType.BLUETOOTH_PAN
        VPN_ONLY, DISCONNECTED, UNKNOWN -> NetworkTransportType.OTHER
    }

    companion object {
        fun fromTransport(
            transportType: NetworkTransportType,
            isHotspotClient: Boolean,
            isHotspotHost: Boolean = false,
            hasNetwork: Boolean = true,
        ): ConnectionType {
            if (!hasNetwork) return DISCONNECTED
            if (isHotspotHost) return HOTSPOT_HOST
            return when (transportType) {
                NetworkTransportType.WIFI -> if (isHotspotClient) HOTSPOT_CLIENT else WIFI
                NetworkTransportType.CELLULAR -> MOBILE_DATA
                NetworkTransportType.ETHERNET -> ETHERNET
                NetworkTransportType.USB_TETHERED -> USB_TETHERED
                NetworkTransportType.BLUETOOTH_PAN -> BLUETOOTH_PAN
                NetworkTransportType.OTHER -> UNKNOWN
            }
        }
    }
}

@Serializable
enum class HotspotHostState(val wireValue: String) {
    INACTIVE("inactive"),
    ACTIVE("active"),
    UNKNOWN("unknown"),
}

@Serializable
enum class IdentitySource(val wireValue: String) {
    WIFI_BSSID_SUBNET("wifi_bssid_subnet"),
    WIFI_SSID_GATEWAY("wifi_ssid_gateway"),
    CELLULAR_CARRIER("cellular_carrier"),
    GATEWAY_SUBNET("gateway_subnet"),
    INTERFACE_FALLBACK("interface_fallback"),
    UNAVAILABLE("unavailable"),
}

@Serializable
enum class IdentityConfidence(val wireValue: String) {
    HIGH("high"),
    MEDIUM("medium"),
    LOW("low"),
    RESTRICTED("restricted"),
}

@Serializable
enum class MeasurementSource(val wireValue: String) {
    NETWORK_STATS_MANAGER("network_stats_manager"),
    TRAFFIC_STATS_INTERFACE("traffic_stats_interface"),
    TRAFFIC_STATS_MOBILE("traffic_stats_mobile"),
    TRAFFIC_STATS_TOTAL("traffic_stats_total"),
    VPN_RELAY_OBSERVED("vpn_relay_observed"),
    PERMISSION_RESTRICTED("permission_restricted"),
    UNAVAILABLE("unavailable"),
}

@Serializable
enum class MeasurementQuality(val wireValue: String) {
    MEASURED("measured"),
    ESTIMATED("estimated"),
    PERMISSION_RESTRICTED("permission_restricted"),
    UNSUPPORTED("unsupported"),
    UNAVAILABLE("unavailable"),
}

@Serializable
data class NetworkSnapshot(
    val stableIdentityId: String?,
    val displayName: String,
    val connectionType: ConnectionType,
    val underlyingTransport: NetworkTransportType?,
    val isVpnActive: Boolean = false,
    val networkHandle: Long? = null,
    val ssid: String? = null,
    val bssid: String? = null,
    val carrierName: String? = null,
    val interfaceName: String? = null,
    val localIp: String? = null,
    val gatewayIp: String? = null,
    val subnetCidr: String? = null,
    val isMetered: Boolean = false,
    val isRoaming: Boolean = false,
    val isValidated: Boolean = false,
    val hasInternet: Boolean = false,
    val hotspotClientDetected: Boolean = false,
    val hotspotClientConfidence: HotspotConfidence = HotspotConfidence.UNMETERED,
    val hotspotHostState: HotspotHostState = HotspotHostState.UNKNOWN,
    val identitySource: IdentitySource = IdentitySource.UNAVAILABLE,
    val identityConfidence: IdentityConfidence = IdentityConfidence.LOW,
    val nameUnavailableReason: NetworkNameAvailabilityReason = NetworkNameAvailabilityReason.NONE,
    val measurementSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
    val measurementQuality: MeasurementQuality = MeasurementQuality.UNAVAILABLE,
    val timestampEpochMs: Long = System.currentTimeMillis(),
)

enum class AnalyticsTimeRange(val id: String, val labelEn: String, val labelAr: String) {
    TODAY("today", "Today", "اليوم"),
    YESTERDAY("yesterday", "Yesterday", "أمس"),
    CURRENT_WEEK("current_week", "This Week", "هذا الأسبوع"),
    PREVIOUS_WEEK("previous_week", "Last Week", "الأسبوع الماضي"),
    CURRENT_MONTH("current_month", "This Month", "هذا الشهر"),
    PREVIOUS_MONTH("previous_month", "Last Month", "الشهر الماضي"),
    CUSTOM("custom", "Custom", "مخصص"),
    ALL_TIME("all_time", "All Time", "كل الوقت"),
}

@Serializable
enum class QuotaPeriodType(val wireValue: String) {
    DAILY("daily"),
    MONTHLY("monthly"),
}

@Serializable
data class NetworkQuotaConfig(
    val networkId: String,
    val enabled: Boolean = true,
    val quotaBytes: Long? = null,
    val periodType: QuotaPeriodType = QuotaPeriodType.MONTHLY,
    val billingCycleDay: Int = 1,
    val unit: String = "GB",
    val warningThresholdsPct: List<Int> = listOf(50, 80, 90, 100),
)

@Serializable
data class NetworkQuotaStatus(
    val networkId: String,
    val configuredQuotaBytes: Long? = null,
    val measuredUsageBytes: Long = 0L,
    val remainingBytes: Long? = null,
    val usageRatio: Double = 0.0,
    val periodType: QuotaPeriodType = QuotaPeriodType.MONTHLY,
    val isReliable: Boolean = true,
    val accountingScopeLabel: String = "Device Measured (Network)",
    val measurementQuality: MeasurementQuality = MeasurementQuality.MEASURED,
)
