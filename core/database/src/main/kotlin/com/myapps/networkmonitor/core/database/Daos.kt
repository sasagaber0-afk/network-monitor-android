package com.myapps.networkmonitor.core.database

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

data class BytesSumRow(
    @ColumnInfo(name = "total_in") val totalIn: Long = 0L,
    @ColumnInfo(name = "total_out") val totalOut: Long = 0L,
)

data class DailyBucketSumRow(
    @ColumnInfo(name = "day_key") val dayKey: String,
    @ColumnInfo(name = "day_start_epoch") val dayStartEpoch: Long,
    @ColumnInfo(name = "bytes_in") val bytesIn: Long,
    @ColumnInfo(name = "bytes_out") val bytesOut: Long,
)

data class HourlyBucketSumRow(
    @ColumnInfo(name = "bucket_start") val bucketStart: Long,
    @ColumnInfo(name = "bytes_in") val bytesIn: Long,
    @ColumnInfo(name = "bytes_out") val bytesOut: Long,
    @ColumnInfo(name = "connection_type") val connectionType: String = "unknown",
    @ColumnInfo(name = "measurement_quality") val measurementQuality: String = "unavailable",
)

data class AppUsageBreakdownRow(
    @ColumnInfo(name = "app_id") val appId: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "total_in") val totalIn: Long,
    @ColumnInfo(name = "total_out") val totalOut: Long,
)

data class MultiPeriodNetworkUsageRow(
    @ColumnInfo(name = "network_id") val networkId: String,
    @ColumnInfo(name = "today_in") val todayIn: Long,
    @ColumnInfo(name = "today_out") val todayOut: Long,
    @ColumnInfo(name = "seven_d_in") val sevenDaysIn: Long,
    @ColumnInfo(name = "seven_d_out") val sevenDaysOut: Long,
    @ColumnInfo(name = "month_in") val monthIn: Long,
    @ColumnInfo(name = "month_out") val monthOut: Long,
    @ColumnInfo(name = "all_in") val allIn: Long,
    @ColumnInfo(name = "all_out") val allOut: Long,
)

@Dao
interface NetworkDao {
    @Query("SELECT * FROM networks ORDER BY last_seen DESC")
    fun observeAll(): Flow<List<NetworkEntity>>

    @Query("SELECT * FROM networks ORDER BY last_seen DESC")
    suspend fun getAll(): List<NetworkEntity>

    @Query("SELECT * FROM networks WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): NetworkEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: NetworkEntity): Long

    @Query(
        """
        UPDATE networks SET
            ssid = CASE WHEN :transportType = 'wifi' THEN COALESCE(:ssid, CASE WHEN bssid IS NOT NULL THEN ssid ELSE NULL END) ELSE NULL END,
            bssid = COALESCE(:bssid, bssid),
            gateway_mac = COALESCE(:gatewayMac, gateway_mac),
            gateway_ip = COALESCE(:gatewayIp, gateway_ip),
            subnet_cidr = COALESCE(:subnetCidr, subnet_cidr),
            interface_name = :interfaceName,
            transport_type = :transportType,
            is_hotspot = :isHotspot,
            confidence = :confidence,
            carrier_name = COALESCE(:carrierName, carrier_name),
            identity_source = :identitySource,
            identity_confidence = :identityConfidence,
            is_roaming = :isRoaming,
            last_display_name = COALESCE(:lastDisplayName, last_display_name),
            last_seen = :lastSeen
        WHERE id = :id
        """
    )
    suspend fun updateDetectedPreservingOverrides(
        id: String,
        ssid: String?,
        bssid: String?,
        gatewayMac: String?,
        gatewayIp: String?,
        subnetCidr: String?,
        interfaceName: String,
        transportType: String,
        isHotspot: Boolean,
        confidence: String,
        carrierName: String?,
        identitySource: String,
        identityConfidence: String,
        isRoaming: Boolean,
        lastDisplayName: String?,
        lastSeen: Long,
    )

    @Transaction
    suspend fun upsertPreservingOverrides(entity: NetworkEntity) {
        val inserted = insertIgnore(entity)
        if (inserted == -1L) {
            updateDetectedPreservingOverrides(
                id = entity.id,
                ssid = entity.ssid,
                bssid = entity.bssid,
                gatewayMac = entity.gatewayMac,
                gatewayIp = entity.gatewayIp,
                subnetCidr = entity.subnetCidr,
                interfaceName = entity.interfaceName,
                transportType = entity.transportType,
                isHotspot = entity.isHotspot,
                confidence = entity.confidence,
                carrierName = entity.carrierName,
                identitySource = entity.identitySource,
                identityConfidence = entity.identityConfidence,
                isRoaming = entity.isRoaming,
                lastDisplayName = entity.lastDisplayName,
                lastSeen = entity.lastSeen,
            )
        }
    }

    @Query(
        """
        UPDATE networks SET
            user_friendly_name = :friendlyName,
            user_override_hotspot = :userOverrideHotspot,
            monthly_quota_bytes = :monthlyQuotaBytes,
            billing_cycle_day = :billingCycleDay
        WHERE id = :networkId
        """
    )
    suspend fun updateOverrides(
        networkId: String,
        friendlyName: String?,
        userOverrideHotspot: Boolean?,
        monthlyQuotaBytes: Long?,
        billingCycleDay: Int,
    )

    @Query(
        """
        UPDATE networks SET
            quota_enabled = :enabled,
            quota_period = :periodType,
            daily_quota_bytes = :dailyQuotaBytes,
            monthly_quota_bytes = :monthlyQuotaBytes,
            billing_cycle_day = :billingCycleDay,
            quota_unit = :quotaUnit,
            warning_thresholds_csv = :warningThresholdsCsv
        WHERE id = :networkId
        """
    )
    suspend fun updateQuotaConfig(
        networkId: String,
        enabled: Boolean,
        periodType: String,
        dailyQuotaBytes: Long?,
        monthlyQuotaBytes: Long?,
        billingCycleDay: Int,
        quotaUnit: String,
        warningThresholdsCsv: String,
    )

    @Query("UPDATE networks SET total_bytes_in = total_bytes_in + :deltaIn, total_bytes_out = total_bytes_out + :deltaOut, last_seen = :lastSeen WHERE id = :networkId")
    suspend fun addLifetimeBytes(networkId: String, deltaIn: Long, deltaOut: Long, lastSeen: Long)

    @Query("DELETE FROM networks WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE networks SET ssid = NULL WHERE transport_type != 'wifi' AND ssid IS NOT NULL")
    suspend fun clearNonWifiSsids()
}

@Dao
interface UsageHourlyDao {
    @Query(
        """
        INSERT INTO usage_hourly(network_id, bucket_start, bytes_in, bytes_out, connection_type, measurement_source, measurement_quality)
        VALUES(:networkId, :bucketStart, :bytesIn, :bytesOut, :connectionType, :measurementSource, :measurementQuality)
        ON CONFLICT(network_id, bucket_start) DO UPDATE SET
            bytes_in = bytes_in + excluded.bytes_in,
            bytes_out = bytes_out + excluded.bytes_out,
            connection_type = CASE WHEN excluded.connection_type != 'unknown' THEN excluded.connection_type ELSE usage_hourly.connection_type END,
            measurement_source = CASE WHEN excluded.measurement_source != 'unavailable' THEN excluded.measurement_source ELSE usage_hourly.measurement_source END,
            measurement_quality = CASE WHEN excluded.measurement_quality != 'unavailable' THEN excluded.measurement_quality ELSE usage_hourly.measurement_quality END
        """
    )
    suspend fun upsertAdd(
        networkId: String,
        bucketStart: Long,
        bytesIn: Long,
        bytesOut: Long,
        connectionType: String = "unknown",
        measurementSource: String = "unavailable",
        measurementQuality: String = "unavailable",
    )

    @Query("SELECT COALESCE(SUM(bytes_in), 0) AS total_in, COALESCE(SUM(bytes_out), 0) AS total_out FROM usage_hourly WHERE network_id = :networkId AND bucket_start >= :sinceEpochSec")
    suspend fun sumSince(networkId: String, sinceEpochSec: Long): BytesSumRow

    @Query(
        """
        SELECT COALESCE(SUM(bytes_in), 0) AS total_in, COALESCE(SUM(bytes_out), 0) AS total_out
        FROM usage_hourly
        WHERE (:networkId IS NULL OR network_id = :networkId)
          AND (:connectionType IS NULL OR connection_type = :connectionType)
          AND bucket_start >= :sinceEpochSec
          AND bucket_start <= :untilEpochSec
        """
    )
    suspend fun sumRange(
        networkId: String?,
        connectionType: String?,
        sinceEpochSec: Long,
        untilEpochSec: Long,
    ): BytesSumRow

    @Query("SELECT COALESCE(SUM(bytes_in), 0) AS total_in, COALESCE(SUM(bytes_out), 0) AS total_out FROM usage_hourly WHERE bucket_start >= :sinceEpochSec")
    suspend fun sumAllSince(sinceEpochSec: Long): BytesSumRow

    @Query(
        """
        SELECT bucket_start,
            COALESCE(SUM(bytes_in), 0) AS bytes_in,
            COALESCE(SUM(bytes_out), 0) AS bytes_out,
            MAX(connection_type) AS connection_type,
            MAX(measurement_quality) AS measurement_quality
        FROM usage_hourly
        WHERE (:networkId IS NULL OR network_id = :networkId)
          AND (:connectionType IS NULL OR connection_type = :connectionType)
          AND bucket_start >= :sinceEpochSec
          AND bucket_start <= :untilEpochSec
        GROUP BY bucket_start
        ORDER BY bucket_start ASC
        """
    )
    suspend fun queryBuckets(
        networkId: String?,
        sinceEpochSec: Long,
        untilEpochSec: Long,
        connectionType: String? = null,
    ): List<HourlyBucketSumRow>

    @Query(
        """
        SELECT network_id,
            COALESCE(SUM(CASE WHEN bucket_start >= :todaySince THEN bytes_in ELSE 0 END), 0) AS today_in,
            COALESCE(SUM(CASE WHEN bucket_start >= :todaySince THEN bytes_out ELSE 0 END), 0) AS today_out,
            COALESCE(SUM(CASE WHEN bucket_start >= :sevenDaysSince THEN bytes_in ELSE 0 END), 0) AS seven_d_in,
            COALESCE(SUM(CASE WHEN bucket_start >= :sevenDaysSince THEN bytes_out ELSE 0 END), 0) AS seven_d_out,
            COALESCE(SUM(CASE WHEN bucket_start >= :monthSince THEN bytes_in ELSE 0 END), 0) AS month_in,
            COALESCE(SUM(CASE WHEN bucket_start >= :monthSince THEN bytes_out ELSE 0 END), 0) AS month_out,
            COALESCE(SUM(bytes_in), 0) AS all_in,
            COALESCE(SUM(bytes_out), 0) AS all_out
        FROM usage_hourly
        GROUP BY network_id
        """
    )
    suspend fun queryMultiPeriodPerNetwork(todaySince: Long, sevenDaysSince: Long, monthSince: Long): List<MultiPeriodNetworkUsageRow>

    @Query("DELETE FROM usage_hourly WHERE bucket_start < :olderThanEpochSec")
    suspend fun pruneOlderThan(olderThanEpochSec: Long): Int
}

@Dao
interface NetworkUsageDailyDao {
    @Query(
        """
        INSERT INTO network_usage_daily(
            network_id, day_key, day_start_epoch, connection_type, bytes_in, bytes_out, measurement_source, measurement_quality
        )
        VALUES(:networkId, :dayKey, :dayStartEpoch, :connectionType, :bytesIn, :bytesOut, :measurementSource, :measurementQuality)
        ON CONFLICT(network_id, day_key, connection_type) DO UPDATE SET
            bytes_in = bytes_in + excluded.bytes_in,
            bytes_out = bytes_out + excluded.bytes_out,
            measurement_source = CASE WHEN excluded.measurement_source != 'unavailable' THEN excluded.measurement_source ELSE network_usage_daily.measurement_source END,
            measurement_quality = CASE WHEN excluded.measurement_quality != 'unavailable' THEN excluded.measurement_quality ELSE network_usage_daily.measurement_quality END
        """
    )
    suspend fun upsertAdd(
        networkId: String,
        dayKey: String,
        dayStartEpoch: Long,
        connectionType: String,
        bytesIn: Long,
        bytesOut: Long,
        measurementSource: String,
        measurementQuality: String,
    )

    @Query(
        """
        SELECT day_key,
            MIN(day_start_epoch) AS day_start_epoch,
            COALESCE(SUM(bytes_in), 0) AS bytes_in,
            COALESCE(SUM(bytes_out), 0) AS bytes_out
        FROM network_usage_daily
        WHERE (:networkId IS NULL OR network_id = :networkId)
          AND (:connectionType IS NULL OR connection_type = :connectionType)
          AND day_start_epoch >= :sinceDayStartEpoch
          AND day_start_epoch <= :untilDayStartEpoch
        GROUP BY day_key
        ORDER BY day_start_epoch ASC
        """
    )
    suspend fun queryDaily(
        networkId: String?,
        connectionType: String?,
        sinceDayStartEpoch: Long,
        untilDayStartEpoch: Long,
    ): List<DailyBucketSumRow>

    @Query(
        """
        SELECT COALESCE(SUM(bytes_in), 0) AS total_in, COALESCE(SUM(bytes_out), 0) AS total_out
        FROM network_usage_daily
        WHERE (:networkId IS NULL OR network_id = :networkId)
          AND (:connectionType IS NULL OR connection_type = :connectionType)
          AND day_start_epoch >= :sinceDayStartEpoch
          AND day_start_epoch <= :untilDayStartEpoch
        """
    )
    suspend fun sumDailyRange(
        networkId: String?,
        connectionType: String?,
        sinceDayStartEpoch: Long,
        untilDayStartEpoch: Long,
    ): BytesSumRow

    @Query(
        """
        SELECT network_id,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :todaySince THEN bytes_in ELSE 0 END), 0) AS today_in,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :todaySince THEN bytes_out ELSE 0 END), 0) AS today_out,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :sevenDaysSince THEN bytes_in ELSE 0 END), 0) AS seven_d_in,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :sevenDaysSince THEN bytes_out ELSE 0 END), 0) AS seven_d_out,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :monthSince THEN bytes_in ELSE 0 END), 0) AS month_in,
            COALESCE(SUM(CASE WHEN day_start_epoch >= :monthSince THEN bytes_out ELSE 0 END), 0) AS month_out,
            COALESCE(SUM(bytes_in), 0) AS all_in,
            COALESCE(SUM(bytes_out), 0) AS all_out
        FROM network_usage_daily
        GROUP BY network_id
        """
    )
    suspend fun queryMultiPeriodPerNetwork(todaySince: Long, sevenDaysSince: Long, monthSince: Long): List<MultiPeriodNetworkUsageRow>

    @Query("SELECT COALESCE(MIN(day_start_epoch), 0) FROM network_usage_daily WHERE (:networkId IS NULL OR network_id = :networkId)")
    suspend fun earliestDayEpoch(networkId: String?): Long
}

@Dao
interface AccountingCheckpointDao {
    @Query("SELECT * FROM accounting_checkpoints WHERE scope_key = :scopeKey LIMIT 1")
    suspend fun getByScope(scopeKey: String): AccountingCheckpointEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(checkpoint: AccountingCheckpointEntity)
}

@Dao
interface QuotaAlertStateDao {
    @Query("SELECT threshold_pct FROM quota_alert_states WHERE network_id = :networkId AND period_key = :periodKey")
    suspend fun getFiredThresholds(networkId: String, periodKey: String): List<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertThreshold(state: QuotaAlertStateEntity)

    @Query("DELETE FROM quota_alert_states WHERE network_id = :networkId AND period_key = :periodKey")
    suspend fun clearPeriod(networkId: String, periodKey: String)

    @Query("DELETE FROM quota_alert_states WHERE network_id = :networkId")
    suspend fun clearAllForNetwork(networkId: String)
}

@Dao
interface NetworkMetadataHistoryDao {
    @Insert
    suspend fun insert(entry: NetworkMetadataHistoryEntity)

    @Query("SELECT * FROM network_metadata_history WHERE network_id = :networkId ORDER BY observed_at DESC LIMIT :limit")
    suspend fun getRecentForNetwork(networkId: String, limit: Int = 20): List<NetworkMetadataHistoryEntity>
}

@Dao
interface AppRuleDao {
    @Query("SELECT * FROM app_rules ORDER BY display_name ASC")
    fun observeAll(): Flow<List<AppRuleEntity>>

    @Query("SELECT * FROM app_rules")
    suspend fun getAll(): List<AppRuleEntity>

    @Query("SELECT * FROM app_rules WHERE app_id = :appId LIMIT 1")
    suspend fun getById(appId: String): AppRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AppRuleEntity)

    @Query("DELETE FROM app_rules WHERE app_id = :appId")
    suspend fun deleteById(appId: String)
}

@Dao
interface AppUsageHourlyDao {
    @Query(
        """
        INSERT INTO app_usage_hourly(app_id, display_name, network_id, bucket_start, bytes_in, bytes_out)
        VALUES(:appId, :displayName, :networkId, :bucketStart, :bytesIn, :bytesOut)
        ON CONFLICT(app_id, network_id, bucket_start) DO UPDATE SET
            display_name = excluded.display_name,
            bytes_in = bytes_in + excluded.bytes_in,
            bytes_out = bytes_out + excluded.bytes_out
        """
    )
    suspend fun upsertAdd(appId: String, displayName: String, networkId: String, bucketStart: Long, bytesIn: Long, bytesOut: Long)

    @Query(
        """
        SELECT app_id, MAX(display_name) AS display_name, COALESCE(SUM(bytes_in), 0) AS total_in, COALESCE(SUM(bytes_out), 0) AS total_out
        FROM app_usage_hourly
        WHERE bucket_start >= :sinceEpochSec AND (:networkId IS NULL OR network_id = :networkId)
        GROUP BY app_id
        ORDER BY (total_in + total_out) DESC
        """
    )
    suspend fun queryAppBreakdown(sinceEpochSec: Long, networkId: String?): List<AppUsageBreakdownRow>

    @Query("SELECT COALESCE(SUM(bytes_in + bytes_out), 0) FROM app_usage_hourly WHERE app_id = :appId AND bucket_start >= :sinceEpochSec AND (:networkId IS NULL OR network_id = :networkId)")
    suspend fun sumForAppSince(appId: String, sinceEpochSec: Long, networkId: String?): Long

    @Query("DELETE FROM app_usage_hourly WHERE bucket_start < :olderThanEpochSec")
    suspend fun pruneOlderThan(olderThanEpochSec: Long): Int
}

@Dao
interface NetworkQuotaProfileDao {
    @Query("SELECT * FROM network_quota_profiles WHERE network_id = :networkId LIMIT 1")
    suspend fun getByNetworkId(networkId: String): NetworkQuotaProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: NetworkQuotaProfileEntity)
}

@Dao
interface VodafoneAccountStateDao {
    @Query("SELECT * FROM vodafone_account_state WHERE account_key = :accountKey LIMIT 1")
    suspend fun getByKey(accountKey: String): VodafoneAccountStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: VodafoneAccountStateEntity)
}

@Dao
interface RouterPolicyDao {
    @Query("SELECT * FROM router_device_policies WHERE network_id = :networkId")
    suspend fun getPolicies(networkId: String): List<RouterDevicePolicyEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPolicy(entity: RouterDevicePolicyEntity)

    @Query("DELETE FROM router_device_policies WHERE network_id = :networkId AND mac_address = :macAddress")
    suspend fun deletePolicy(networkId: String, macAddress: String)

    @Query("SELECT * FROM router_per_device_site_blocks WHERE network_id = :networkId")
    suspend fun getPerDeviceSiteBlocks(networkId: String): List<RouterPerDeviceSiteBlockEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSiteBlock(entity: RouterPerDeviceSiteBlockEntity)

    @Query("DELETE FROM router_per_device_site_blocks WHERE id = :id")
    suspend fun deleteSiteBlock(id: String)
}

@Dao
interface MaintenanceDao {
    @RawQuery
    suspend fun checkpoint(query: SupportSQLiteQuery): Int
}
