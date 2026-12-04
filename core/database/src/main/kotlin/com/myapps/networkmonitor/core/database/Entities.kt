package com.myapps.networkmonitor.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "networks",
    indices = [Index(value = ["is_hotspot"], name = "idx_networks_hotspot")],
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
