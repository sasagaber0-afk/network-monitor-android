package com.myapps.networkmonitor.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "networks",
    indices = [
        Index(value = ["is_hotspot"], name = "idx_networks_hotspot"),
        Index(value = ["transport_type"], name = "idx_networks_transport"),
    ],
)
data class NetworkEntity(
    @PrimaryKey val id: String,
    val ssid: String? = null,
    val bssid: String? = null,
    @ColumnInfo(name = "gateway_mac") val gatewayMac: String? = null,
    @ColumnInfo(name = "gateway_ip") val gatewayIp: String? = null,
    @ColumnInfo(name = "subnet_cidr") val subnetCidr: String? = null,
    @ColumnInfo(name = "interface_name") val interfaceName: String,
    @ColumnInfo(name = "transport_type") val transportType: String,
    @ColumnInfo(name = "is_hotspot") val isHotspot: Boolean = false,
    val confidence: String = "unmetered",
    @ColumnInfo(name = "user_override_hotspot") val userOverrideHotspot: Boolean? = null,
    @ColumnInfo(name = "user_friendly_name") val userFriendlyName: String? = null,
    @ColumnInfo(name = "monthly_quota_bytes") val monthlyQuotaBytes: Long? = null,
    @ColumnInfo(name = "billing_cycle_day") val billingCycleDay: Int = 1,
    @ColumnInfo(name = "total_bytes_in") val totalBytesIn: Long = 0L,
    @ColumnInfo(name = "total_bytes_out") val totalBytesOut: Long = 0L,
    @ColumnInfo(name = "first_seen") val firstSeen: Long,
    @ColumnInfo(name = "last_seen") val lastSeen: Long,
    @ColumnInfo(name = "carrier_name") val carrierName: String? = null,
    @ColumnInfo(name = "identity_source", defaultValue = "unavailable") val identitySource: String = "unavailable",
    @ColumnInfo(name = "identity_confidence", defaultValue = "low") val identityConfidence: String = "low",
    @ColumnInfo(name = "daily_quota_bytes") val dailyQuotaBytes: Long? = null,
    @ColumnInfo(name = "quota_enabled", defaultValue = "1") val quotaEnabled: Boolean = true,
    @ColumnInfo(name = "quota_period", defaultValue = "monthly") val quotaPeriod: String = "monthly",
    @ColumnInfo(name = "quota_unit", defaultValue = "GB") val quotaUnit: String = "GB",
    @ColumnInfo(name = "warning_thresholds_csv", defaultValue = "50,80,90,100") val warningThresholdsCsv: String = "50,80,90,100",
    @ColumnInfo(name = "is_roaming", defaultValue = "0") val isRoaming: Boolean = false,
    @ColumnInfo(name = "last_display_name") val lastDisplayName: String? = null,
)

@Entity(
    tableName = "usage_hourly",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["network_id", "bucket_start"], unique = true, name = "idx_network_hourly_bucket"),
        Index(value = ["bucket_start"], name = "idx_hourly_timestamp"),
    ],
)
data class UsageHourlyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "bucket_start") val bucketStart: Long,
    @ColumnInfo(name = "bytes_in") val bytesIn: Long = 0L,
    @ColumnInfo(name = "bytes_out") val bytesOut: Long = 0L,
    @ColumnInfo(name = "connection_type", defaultValue = "unknown") val connectionType: String = "unknown",
    @ColumnInfo(name = "measurement_source", defaultValue = "unavailable") val measurementSource: String = "unavailable",
    @ColumnInfo(name = "measurement_quality", defaultValue = "unavailable") val measurementQuality: String = "unavailable",
)

@Entity(
    tableName = "network_usage_daily",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["network_id", "day_key", "connection_type"], unique = true, name = "idx_daily_net_day_conn"),
        Index(value = ["day_start_epoch"], name = "idx_daily_epoch"),
        Index(value = ["connection_type"], name = "idx_daily_conn_type"),
    ],
)
data class NetworkUsageDailyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "day_key") val dayKey: String,
    @ColumnInfo(name = "day_start_epoch") val dayStartEpoch: Long,
    @ColumnInfo(name = "connection_type", defaultValue = "unknown") val connectionType: String = "unknown",
    @ColumnInfo(name = "bytes_in") val bytesIn: Long = 0L,
    @ColumnInfo(name = "bytes_out") val bytesOut: Long = 0L,
    @ColumnInfo(name = "measurement_source", defaultValue = "unavailable") val measurementSource: String = "unavailable",
    @ColumnInfo(name = "measurement_quality", defaultValue = "unavailable") val measurementQuality: String = "unavailable",
)

@Entity(tableName = "accounting_checkpoints")
data class AccountingCheckpointEntity(
    @PrimaryKey @ColumnInfo(name = "scope_key") val scopeKey: String,
    @ColumnInfo(name = "network_id") val networkId: String? = null,
    @ColumnInfo(name = "connection_type") val connectionType: String = "unknown",
    @ColumnInfo(name = "interface_name") val interfaceName: String = "",
    @ColumnInfo(name = "boot_id_ms") val bootIdMs: Long = 0L,
    @ColumnInfo(name = "last_raw_rx") val lastRawRx: Long = 0L,
    @ColumnInfo(name = "last_raw_tx") val lastRawTx: Long = 0L,
    @ColumnInfo(name = "last_vpn_rx") val lastVpnRx: Long = 0L,
    @ColumnInfo(name = "last_vpn_tx") val lastVpnTx: Long = 0L,
    @ColumnInfo(name = "measurement_source") val measurementSource: String = "unavailable",
    @ColumnInfo(name = "last_sample_epoch") val lastSampleEpoch: Long = 0L,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

@Entity(
    tableName = "quota_alert_states",
    primaryKeys = ["network_id", "period_key", "threshold_pct"],
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class QuotaAlertStateEntity(
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "period_key") val periodKey: String,
    @ColumnInfo(name = "threshold_pct") val thresholdPct: Int,
    @ColumnInfo(name = "triggered_at") val triggeredAt: Long,
)

@Entity(
    tableName = "network_metadata_history",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["network_id", "observed_at"], name = "idx_net_meta_history_net"),
    ],
)
data class NetworkMetadataHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "observed_at") val observedAt: Long,
    @ColumnInfo(name = "display_name") val displayName: String,
    val ssid: String? = null,
    val bssid: String? = null,
    @ColumnInfo(name = "gateway_ip") val gatewayIp: String? = null,
    @ColumnInfo(name = "subnet_cidr") val subnetCidr: String? = null,
    @ColumnInfo(name = "carrier_name") val carrierName: String? = null,
    @ColumnInfo(name = "connection_type") val connectionType: String,
)

@Entity(tableName = "app_rules")
data class AppRuleEntity(
    @PrimaryKey @ColumnInfo(name = "app_id") val appId: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "quota_bytes") val quotaBytes: Long? = null,
    @ColumnInfo(name = "quota_hotspot_only") val quotaHotspotOnly: Boolean = false,
    @ColumnInfo(name = "quota_action") val quotaAction: String = "notify",
    @ColumnInfo(name = "download_limit_bps") val downloadLimitBps: Long? = null,
    @ColumnInfo(name = "upload_limit_bps") val uploadLimitBps: Long? = null,
    @ColumnInfo(name = "hotspot_shield_blocked") val hotspotShieldBlocked: Boolean = false,
    @ColumnInfo(name = "quota_period", defaultValue = "daily") val quotaPeriod: String = "daily",
)

@Entity(
    tableName = "app_usage_hourly",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["app_id", "network_id", "bucket_start"], unique = true, name = "idx_app_network_hourly"),
        Index(value = ["bucket_start"], name = "idx_app_hourly_bucket"),
        Index(value = ["network_id"], name = "idx_app_hourly_network"),
    ],
)
data class AppUsageHourlyEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "app_id") val appId: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "bucket_start") val bucketStart: Long,
    @ColumnInfo(name = "bytes_in") val bytesIn: Long = 0L,
    @ColumnInfo(name = "bytes_out") val bytesOut: Long = 0L,
)

@Entity(
    tableName = "network_quota_profiles",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class NetworkQuotaProfileEntity(
    @PrimaryKey @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "calibrated_remaining_bytes") val calibratedRemainingBytes: Long? = null,
    @ColumnInfo(name = "calibrated_at") val calibratedAt: Long? = null,
    @ColumnInfo(name = "baseline_mac_cycle_bytes") val baselineDeviceCycleBytes: Long = 0L,
    @ColumnInfo(name = "baseline_router_cycle_bytes") val baselineRouterCycleBytes: Long = 0L,
    @ColumnInfo(name = "router_accumulated_cycle_bytes") val routerAccumulatedCycleBytes: Long = 0L,
    @ColumnInfo(name = "router_last_raw_in") val routerLastRawIn: Long? = null,
    @ColumnInfo(name = "router_last_raw_out") val routerLastRawOut: Long? = null,
    @ColumnInfo(name = "router_cycle_start_epoch") val routerCycleStartEpoch: Long? = null,
    @ColumnInfo(name = "upnp_enabled") val upnpEnabled: Boolean = true,
    @ColumnInfo(name = "upnp_control_url") val upnpControlUrl: String? = null,
    @ColumnInfo(name = "upnp_service_type") val upnpServiceType: String? = null,
    @ColumnInfo(name = "auto_saver_enabled") val autoSaverEnabled: Boolean = true,
    @ColumnInfo(name = "auto_saver_threshold_pct") val autoSaverThresholdPct: Int = 15,
    @ColumnInfo(name = "isp_sync_enabled") val ispSyncEnabled: Boolean = false,
    @ColumnInfo(name = "isp_sync_interval_minutes") val ispSyncIntervalMinutes: Int = 15,
    // Stores non-secret endpoint reference or URL; sensitive headers/tokens live in SecretVault.
    @ColumnInfo(name = "isp_curl_request") val ispCurlReference: String? = null,
    @ColumnInfo(name = "isp_json_path") val ispJsonPath: String? = null,
    @ColumnInfo(name = "isp_value_unit") val ispValueUnit: String = "auto",
    @ColumnInfo(name = "isp_last_sync_at") val ispLastSyncAt: Long? = null,
    @ColumnInfo(name = "isp_last_status") val ispLastStatus: String? = null,
    @ColumnInfo(name = "telecom_metadata_json") val telecomMetadataJson: String? = null,
)

@Entity(tableName = "vodafone_account_state")
data class VodafoneAccountStateEntity(
    @PrimaryKey @ColumnInfo(name = "account_key") val accountKey: String,
    @ColumnInfo(name = "state_json") val redactedStateJson: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "router_device_policies",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["network_id", "mac_address"], unique = true, name = "idx_router_device_policies_net"),
    ],
)
data class RouterDevicePolicyEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "mac_address") val macAddress: String,
    val nickname: String? = null,
    @ColumnInfo(name = "is_manually_blocked") val isManuallyBlocked: Boolean = false,
    @ColumnInfo(name = "daily_quota_bytes") val dailyQuotaBytes: Long? = null,
    @ColumnInfo(name = "monthly_quota_bytes") val monthlyQuotaBytes: Long? = null,
    @ColumnInfo(name = "download_limit_kbps") val downloadLimitKbps: Int? = null,
    @ColumnInfo(name = "upload_limit_kbps") val uploadLimitKbps: Int? = null,
    @ColumnInfo(name = "schedule_enabled") val scheduleEnabled: Boolean = false,
    @ColumnInfo(name = "schedule_mode") val scheduleMode: String = "allowOnlyDuringWindow",
    @ColumnInfo(name = "schedule_days_mask") val scheduleDaysMask: Int = 127,
    @ColumnInfo(name = "schedule_start_min") val scheduleStartMin: Int = 480,
    @ColumnInfo(name = "schedule_end_min") val scheduleEndMin: Int = 1320,
    @ColumnInfo(name = "today_used_bytes") val todayUsedBytes: Long = 0L,
    @ColumnInfo(name = "month_used_bytes") val monthUsedBytes: Long = 0L,
    @ColumnInfo(name = "last_raw_rx_bytes") val lastRawRxBytes: Long? = null,
    @ColumnInfo(name = "last_raw_tx_bytes") val lastRawTxBytes: Long? = null,
    @ColumnInfo(name = "usage_day_key") val usageDayKey: String? = null,
    @ColumnInfo(name = "usage_month_key") val usageMonthKey: String? = null,
    @ColumnInfo(name = "auto_blocked_reason") val autoBlockedReason: String? = null,
)

@Entity(
    tableName = "router_per_device_site_blocks",
    foreignKeys = [
        ForeignKey(
            entity = NetworkEntity::class,
            parentColumns = ["id"],
            childColumns = ["network_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["network_id"], name = "idx_router_site_blocks_net")],
)
data class RouterPerDeviceSiteBlockEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "device_mac") val deviceMac: String,
    @ColumnInfo(name = "device_name") val deviceName: String,
    @ColumnInfo(name = "device_ip") val deviceIp: String,
    val domain: String,
    @ColumnInfo(name = "blocked_ips_csv") val blockedIpsCsv: String,
)
