package com.myapps.networkmonitor.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import com.myapps.networkmonitor.core.model.AppQuotaAction
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.BillingCycleCalculator
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.IdentityConfidence
import com.myapps.networkmonitor.core.model.IdentitySource
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.MeasurementSource
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.RouterDevicePolicyRecord
import com.myapps.networkmonitor.core.model.RouterScheduleMode
import com.myapps.networkmonitor.core.model.SsidSanitizer
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.security.SecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Singleton

@Database(
    entities = [
        NetworkEntity::class,
        UsageHourlyEntity::class,
        AppRuleEntity::class,
        AppUsageHourlyEntity::class,
        NetworkQuotaProfileEntity::class,
        VodafoneAccountStateEntity::class,
        RouterDevicePolicyEntity::class,
        RouterPerDeviceSiteBlockEntity::class,
        NetworkUsageDailyEntity::class,
        AccountingCheckpointEntity::class,
        QuotaAlertStateEntity::class,
        NetworkMetadataHistoryEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
abstract class UsageStoreDatabase : RoomDatabase() {
    abstract fun networkDao(): NetworkDao
    abstract fun usageHourlyDao(): UsageHourlyDao
    abstract fun appRuleDao(): AppRuleDao
    abstract fun appUsageHourlyDao(): AppUsageHourlyDao
    abstract fun quotaProfileDao(): NetworkQuotaProfileDao
    abstract fun vodafoneDao(): VodafoneAccountStateDao
    abstract fun routerPolicyDao(): RouterPolicyDao
    abstract fun maintenanceDao(): MaintenanceDao
    abstract fun networkUsageDailyDao(): NetworkUsageDailyDao
    abstract fun accountingCheckpointDao(): AccountingCheckpointDao
    abstract fun quotaAlertStateDao(): QuotaAlertStateDao
    abstract fun networkMetadataHistoryDao(): NetworkMetadataHistoryDao

    companion object {
        const val DB_NAME = "UsageStore.sqlite"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE app_rules ADD COLUMN quota_period TEXT NOT NULL DEFAULT 'daily'")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                migrateV2ToV3(db)
            }
        }

        val MIGRATION_1_3 = object : Migration(1, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_1_2.migrate(db)
                migrateV2ToV3(db)
            }
        }

        private fun migrateV2ToV3(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE networks ADD COLUMN carrier_name TEXT")
            db.execSQL("ALTER TABLE networks ADD COLUMN identity_source TEXT NOT NULL DEFAULT 'unavailable'")
            db.execSQL("ALTER TABLE networks ADD COLUMN identity_confidence TEXT NOT NULL DEFAULT 'low'")
            db.execSQL("ALTER TABLE networks ADD COLUMN daily_quota_bytes INTEGER")
            db.execSQL("ALTER TABLE networks ADD COLUMN quota_enabled INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE networks ADD COLUMN quota_period TEXT NOT NULL DEFAULT 'monthly'")
            db.execSQL("ALTER TABLE networks ADD COLUMN quota_unit TEXT NOT NULL DEFAULT 'GB'")
            db.execSQL("ALTER TABLE networks ADD COLUMN warning_thresholds_csv TEXT NOT NULL DEFAULT '50,80,90,100'")
            db.execSQL("ALTER TABLE networks ADD COLUMN is_roaming INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE networks ADD COLUMN last_display_name TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `idx_networks_transport` ON `networks` (`transport_type`)")

            db.execSQL("ALTER TABLE usage_hourly ADD COLUMN connection_type TEXT NOT NULL DEFAULT 'unknown'")
            db.execSQL("ALTER TABLE usage_hourly ADD COLUMN measurement_source TEXT NOT NULL DEFAULT 'unavailable'")
            db.execSQL("ALTER TABLE usage_hourly ADD COLUMN measurement_quality TEXT NOT NULL DEFAULT 'unavailable'")
            db.execSQL(
                """
                UPDATE usage_hourly
                SET connection_type = COALESCE(
                    (SELECT CASE
                        WHEN n.transport_type = 'wifi' AND n.is_hotspot = 1 THEN 'hotspotClient'
                        WHEN n.transport_type = 'wifi' THEN 'wifi'
                        WHEN n.transport_type = 'cellular' THEN 'mobileData'
                        WHEN n.transport_type = 'ethernet' THEN 'ethernet'
                        WHEN n.transport_type = 'usbTethered' THEN 'usbTethered'
                        WHEN n.transport_type = 'bluetoothPAN' THEN 'bluetoothPan'
                        ELSE 'unknown'
                    END FROM networks n WHERE n.id = usage_hourly.network_id),
                    'unknown'
                )
                WHERE connection_type = 'unknown'
                """.trimIndent(),
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `network_usage_daily` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `day_key` TEXT NOT NULL,
                    `day_start_epoch` INTEGER NOT NULL,
                    `connection_type` TEXT NOT NULL DEFAULT 'unknown',
                    `bytes_in` INTEGER NOT NULL,
                    `bytes_out` INTEGER NOT NULL,
                    `measurement_source` TEXT NOT NULL DEFAULT 'unavailable',
                    `measurement_quality` TEXT NOT NULL DEFAULT 'unavailable',
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `idx_daily_net_day_conn` ON `network_usage_daily` (`network_id`, `day_key`, `connection_type`)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `idx_daily_epoch` ON `network_usage_daily` (`day_start_epoch`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `idx_daily_conn_type` ON `network_usage_daily` (`connection_type`)")

            // Backfill existing hourly rows into network_usage_daily non-destructively
            db.execSQL(
                """
                INSERT OR IGNORE INTO `network_usage_daily` (
                    `network_id`, `day_key`, `day_start_epoch`, `connection_type`,
                    `bytes_in`, `bytes_out`, `measurement_source`, `measurement_quality`
                )
                SELECT
                    h.network_id,
                    strftime('%Y-%m-%d', h.bucket_start, 'unixepoch', 'localtime') AS day_key,
                    COALESCE(CAST(strftime('%s', date(h.bucket_start, 'unixepoch', 'localtime'), 'utc') AS INTEGER), (h.bucket_start / 86400) * 86400) AS day_start_epoch,
                    h.connection_type,
                    COALESCE(SUM(h.bytes_in), 0),
                    COALESCE(SUM(h.bytes_out), 0),
                    'traffic_stats_total',
                    'estimated'
                FROM usage_hourly h
                GROUP BY h.network_id, day_key, h.connection_type
                """.trimIndent(),
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `accounting_checkpoints` (
                    `scope_key` TEXT NOT NULL,
                    `network_id` TEXT,
                    `connection_type` TEXT NOT NULL,
                    `interface_name` TEXT NOT NULL,
                    `boot_id_ms` INTEGER NOT NULL,
                    `last_raw_rx` INTEGER NOT NULL,
                    `last_raw_tx` INTEGER NOT NULL,
                    `last_vpn_rx` INTEGER NOT NULL,
                    `last_vpn_tx` INTEGER NOT NULL,
                    `measurement_source` TEXT NOT NULL,
                    `last_sample_epoch` INTEGER NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`scope_key`)
                )
                """.trimIndent(),
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `quota_alert_states` (
                    `network_id` TEXT NOT NULL,
                    `period_key` TEXT NOT NULL,
                    `threshold_pct` INTEGER NOT NULL,
                    `triggered_at` INTEGER NOT NULL,
                    PRIMARY KEY(`network_id`, `period_key`, `threshold_pct`),
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )

            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `network_metadata_history` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `observed_at` INTEGER NOT NULL,
                    `display_name` TEXT NOT NULL,
                    `ssid` TEXT,
                    `bssid` TEXT,
                    `gateway_ip` TEXT,
                    `subnet_cidr` TEXT,
                    `carrier_name` TEXT,
                    `connection_type` TEXT NOT NULL,
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_net_meta_history_net` ON `network_metadata_history` (`network_id`, `observed_at`)",
            )
        }
    }
}

private const val TAG = "NetworkMonitorDB"

object DatabaseOpenPragmas {
    const val PRAGMA_SYNCHRONOUS = "PRAGMA synchronous=NORMAL;"
    const val PRAGMA_TEMP_STORE = "PRAGMA temp_store=MEMORY;"
    const val PRAGMA_WAL_AUTOCHECKPOINT = "PRAGMA wal_autocheckpoint=200;"

    fun configureOnOpen(db: SupportSQLiteDatabase) {
        runCatching {
            db.setForeignKeyConstraintsEnabled(true)
        }.onFailure { err ->
            Log.w(TAG, "Failed to enable foreign keys: ${err.javaClass.simpleName}: ${err.message}")
        }

        // PRAGMA wal_autocheckpoint=200 (and similar setters) return a cursor row in SQLite;
        // Android's SQLiteDatabase.execSQL rejects result-returning statements, so query() safely.
        val tuningPragmas = listOf(
            PRAGMA_SYNCHRONOUS,
            PRAGMA_TEMP_STORE,
            PRAGMA_WAL_AUTOCHECKPOINT,
        )
        for (pragma in tuningPragmas) {
            runCatching {
                db.query(pragma).use { cursor -> cursor.moveToFirst() }
            }.onFailure { err ->
                Log.w(TAG, "Non-fatal PRAGMA failure ($pragma): ${err.javaClass.simpleName}: ${err.message}")
            }
        }
    }
}

object DatabaseIntegrityGuard {
    private val SQLITE_MAGIC_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    private fun hasValidSqliteHeader(dbFile: File): Boolean {
        if (dbFile.length() == 0L) return false
        if (dbFile.length() < SQLITE_MAGIC_HEADER.size) return false
        return runCatching {
            dbFile.inputStream().use { input ->
                val buf = ByteArray(SQLITE_MAGIC_HEADER.size)
                val read = input.read(buf)
                read == SQLITE_MAGIC_HEADER.size && buf.contentEquals(SQLITE_MAGIC_HEADER)
            }
        }.getOrDefault(false)
    }

    fun quarantineIfCorrupt(dbFile: File, nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (!dbFile.exists()) return false
        val isCorrupt = if (!hasValidSqliteHeader(dbFile)) {
            true
        } else {
            try {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("PRAGMA quick_check;", null).use { cursor ->
                        !(cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true))
                    }
                }
            } catch (_: SQLiteDatabaseCorruptException) {
                true
            } catch (err: Throwable) {
                // Do not wipe a potentially healthy WAL DB on transient lock/uncheckpointed-WAL errors
                Log.w(TAG, "Non-fatal integrity check warning (${err.javaClass.simpleName}): keeping DB intact")
                false
            }
        }
        if (!isCorrupt) return false

        val suffix = ".corrupt.$nowEpochMs"
        val quarantined = File(dbFile.parentFile, dbFile.name + suffix)
        val renamed = dbFile.renameTo(quarantined)
        val wal = File(dbFile.parentFile, "${dbFile.name}-wal")
        if (wal.exists()) wal.renameTo(File(dbFile.parentFile, wal.name + suffix))
        val shm = File(dbFile.parentFile, "${dbFile.name}-shm")
        if (shm.exists()) shm.delete()
        if (renamed) {
            Log.w(TAG, "Quarantined corrupt SQLite file to ${quarantined.name}")
        } else {
            Log.w(TAG, "Failed to rename corrupt SQLite file ${dbFile.name}")
        }
        return renamed
    }
}

/**
 * High-level repository wrapping Room, Tink SecretVault, CSV Export, and WAL Backup.
 * Ensures zero plaintext credentials hit SQLite while preserving full macOS data contracts.
 */
@Singleton
class NetworkDatabaseRepository(
    val db: UsageStoreDatabase,
    private val secretVault: SecretVault,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
) {
    suspend fun ensureNetwork(identity: NetworkIdentity, nowEpochSec: Long = Instant.now().epochSecond) {
        val resolvedName = identity.displayName.ifBlank { NetworkDisplayNameResolver.resolve(identity) }
        val existing = db.networkDao().getById(identity.fingerprintId)
        db.networkDao().upsertPreservingOverrides(
            NetworkEntity(
                id = identity.fingerprintId,
                ssid = if (identity.transportType == NetworkTransportType.WIFI) SsidSanitizer.sanitize(identity.ssid) else null,
                bssid = identity.gatewayMac,
                gatewayMac = identity.gatewayMac,
                gatewayIp = identity.gatewayIp,
                subnetCidr = identity.subnetCidr,
                interfaceName = identity.interfaceName,
                transportType = identity.transportType.wireValue,
                isHotspot = identity.isHotspot,
                confidence = identity.confidence.wireValue,
                userOverrideHotspot = identity.userOverrideHotspot,
                userFriendlyName = identity.userFriendlyName,
                firstSeen = nowEpochSec,
                lastSeen = nowEpochSec,
                carrierName = identity.carrierName,
                identitySource = identity.identitySource.wireValue,
                identityConfidence = identity.identityConfidence.wireValue,
                isRoaming = identity.isRoaming,
                lastDisplayName = resolvedName,
            )
        )
        val metadataChanged = existing == null ||
            existing.lastDisplayName != resolvedName ||
            existing.gatewayIp != identity.gatewayIp ||
            existing.bssid != identity.gatewayMac ||
            existing.carrierName != identity.carrierName
        if (metadataChanged) {
            db.networkMetadataHistoryDao().insert(
                NetworkMetadataHistoryEntity(
                    networkId = identity.fingerprintId,
                    observedAt = nowEpochSec,
                    displayName = resolvedName,
                    ssid = if (identity.transportType == NetworkTransportType.WIFI) SsidSanitizer.sanitize(identity.ssid) else null,
                    bssid = identity.gatewayMac,
                    gatewayIp = identity.gatewayIp,
                    subnetCidr = identity.subnetCidr,
                    carrierName = identity.carrierName,
                    connectionType = identity.connectionType.wireValue,
                )
            )
        }
    }

    suspend fun flushHourlyBuckets(buckets: List<HourlyUsageDelta>, nowEpochSec: Long = Instant.now().epochSecond) {
        if (buckets.isEmpty()) return
        val zoneId = ZoneId.systemDefault()
        db.withTransaction {
            val networkTotals = linkedMapOf<String, Pair<Long, Long>>()
            for (b in buckets) {
                if (b.bytesIn == 0L && b.bytesOut == 0L) continue
                db.usageHourlyDao().upsertAdd(
                    networkId = b.networkId,
                    bucketStart = b.bucketStartEpochSec,
                    bytesIn = b.bytesIn,
                    bytesOut = b.bytesOut,
                    connectionType = b.connectionType,
                    measurementSource = b.measurementSource,
                    measurementQuality = b.measurementQuality,
                )
                val localDate = Instant.ofEpochSecond(b.bucketStartEpochSec).atZone(zoneId).toLocalDate()
                val dayKey = localDate.toString()
                val dayStartEpoch = localDate.atStartOfDay(zoneId).toEpochSecond()
                db.networkUsageDailyDao().upsertAdd(
                    networkId = b.networkId,
                    dayKey = dayKey,
                    dayStartEpoch = dayStartEpoch,
                    connectionType = b.connectionType,
                    bytesIn = b.bytesIn,
                    bytesOut = b.bytesOut,
                    measurementSource = b.measurementSource,
                    measurementQuality = b.measurementQuality,
                )
                val prev = networkTotals[b.networkId] ?: (0L to 0L)
                networkTotals[b.networkId] = (prev.first + b.bytesIn) to (prev.second + b.bytesOut)
            }
            for ((netId, totals) in networkTotals) {
                db.networkDao().addLifetimeBytes(netId, totals.first, totals.second, nowEpochSec)
            }
        }
    }

    suspend fun getAccountingCheckpoint(scopeKey: String = "device_primary"): AccountingCheckpointEntity? =
        db.accountingCheckpointDao().getByScope(scopeKey)

    suspend fun saveAccountingCheckpoint(checkpoint: AccountingCheckpointEntity) {
        db.accountingCheckpointDao().upsert(checkpoint)
    }

    suspend fun getFiredQuotaThresholds(networkId: String, periodKey: String): Set<Int> =
        db.quotaAlertStateDao().getFiredThresholds(networkId, periodKey).toSet()

    suspend fun recordFiredQuotaThreshold(
        networkId: String,
        periodKey: String,
        thresholdPct: Int,
        triggeredAt: Long = Instant.now().epochSecond,
    ) {
        db.quotaAlertStateDao().insertThreshold(
            QuotaAlertStateEntity(
                networkId = networkId,
                periodKey = periodKey,
                thresholdPct = thresholdPct,
                triggeredAt = triggeredAt,
            )
        )
    }

    suspend fun saveNetworkQuotaConfig(config: NetworkQuotaConfig) {
        val existing = db.networkDao().getById(config.networkId)?.toQuotaConfig()
        val thresholdsCsv = config.warningThresholdsPct
            .filter { it in 1..100 }
            .distinct()
            .sorted()
            .joinToString(",")
            .ifEmpty { "50,80,90,100" }
        val dailyQuota = if (config.periodType == QuotaPeriodType.DAILY) config.quotaBytes else null
        val monthlyQuota = if (config.periodType == QuotaPeriodType.MONTHLY) config.quotaBytes else null
        db.withTransaction {
            db.networkDao().updateQuotaConfig(
                networkId = config.networkId,
                enabled = config.enabled,
                periodType = config.periodType.wireValue,
                dailyQuotaBytes = dailyQuota,
                monthlyQuotaBytes = monthlyQuota,
                billingCycleDay = config.billingCycleDay.coerceIn(1, 31),
                quotaUnit = config.unit,
                warningThresholdsCsv = thresholdsCsv,
            )
            val quotaChanged = existing == null ||
                existing.quotaBytes != config.quotaBytes ||
                existing.periodType != config.periodType ||
                existing.enabled != config.enabled ||
                existing.warningThresholdsPct != config.warningThresholdsPct.filter { it in 1..100 }.distinct().sorted().ifEmpty { listOf(50, 80, 90, 100) }
            if (quotaChanged) {
                db.quotaAlertStateDao().clearAllForNetwork(config.networkId)
            }
        }
    }

    suspend fun loadNetworkQuotaConfig(networkId: String): NetworkQuotaConfig? =
        db.networkDao().getById(networkId)?.toQuotaConfig()

    suspend fun saveVodafoneState(state: VodafoneAccountState, nowEpochSec: Long = Instant.now().epochSecond) {
        // Store sensitive OAuth tokens, cookies, cURLs, Telegram bot token, and Cloudflare secret ONLY in Tink vault.
        val secretsBundle = VodafoneSecretsBundle(
            oauthSession = state.oauthSession,
            capturedRequests = state.metadata.capturedRequests,
            telegramBotToken = state.companionConfig.telegramBotToken,
            cloudflareApiSecret = state.companionConfig.cloudflareApiSecret,
        )
        secretVault.putSecret(
            TinkSecretVault.vodafoneAccountSecretKey(state.accountKey),
            json.encodeToString(secretsBundle),
        )

        val redacted = state.copy(
            oauthSession = state.oauthSession?.copy(accessToken = "", refreshToken = "", cookiesHeader = ""),
            metadata = state.metadata.copy(
                capturedRequests = state.metadata.capturedRequests.map {
                    it.copy(curlCommand = "[ENCRYPTED_IN_KEYSTORE]")
                },
            ),
            companionConfig = state.companionConfig.copy(
                telegramBotToken = "",
                cloudflareApiSecret = "",
            ),
        )
        db.vodafoneDao().upsert(
            VodafoneAccountStateEntity(
                accountKey = state.accountKey,
                redactedStateJson = json.encodeToString(redacted),
                updatedAt = nowEpochSec,
            )
        )
    }

    suspend fun loadVodafoneState(accountKey: String = "vodafone_egypt"): VodafoneAccountState? {
        val row = db.vodafoneDao().getByKey(accountKey) ?: return null
        val redacted = runCatching { json.decodeFromString<VodafoneAccountState>(row.redactedStateJson) }.getOrNull()
            ?: return null
        val secretsRaw = secretVault.getSecret(TinkSecretVault.vodafoneAccountSecretKey(accountKey))
        val secrets = secretsRaw?.let { runCatching { json.decodeFromString<VodafoneSecretsBundle>(it) }.getOrNull() }
        return if (secrets != null) {
            redacted.copy(
                oauthSession = secrets.oauthSession ?: redacted.oauthSession,
                metadata = redacted.metadata.copy(
                    capturedRequests = secrets.capturedRequests.ifEmpty { redacted.metadata.capturedRequests },
                ),
                companionConfig = redacted.companionConfig.copy(
                    telegramBotToken = secrets.telegramBotToken,
                    cloudflareApiSecret = secrets.cloudflareApiSecret,
                ),
            )
        } else {
            redacted
        }
    }

    suspend fun exportUsageCsv(output: OutputStream, nowEpochSec: Long = Instant.now().epochSecond) {
        val networks = db.networkDao().getAll()
        val sb = StringBuilder()
        sb.append(
            "network_id,display_name,interface,transport_type,is_hotspot,user_override_hotspot," +
                "gateway_ip,gateway_mac,subnet_cidr,monthly_quota_bytes,billing_cycle_day," +
                "cycle_bytes_in,cycle_bytes_out,total_bytes_in,total_bytes_out,first_seen_iso8601,last_seen_iso8601\n"
        )
        for (n in networks) {
            val cycleStart = BillingCycleCalculator.cycleStartEpochSec(nowEpochSec, n.billingCycleDay)
            val cycleUsage = db.usageHourlyDao().sumSince(n.id, cycleStart)
            val name = NetworkDisplayNameResolver.resolveForStored(
                userFriendlyName = n.userFriendlyName,
                ssid = n.ssid,
                transportWireValue = n.transportType,
                isHotspot = n.isHotspot,
                carrierName = n.carrierName,
            )
            val overrideStr = when (n.userOverrideHotspot) {
                true -> "true"
                false -> "false"
                null -> ""
            }
            val row = listOf(
                n.id,
                name,
                n.interfaceName,
                n.transportType,
                n.isHotspot.toString(),
                overrideStr,
                n.gatewayIp ?: "",
                n.gatewayMac ?: "",
                n.subnetCidr ?: "",
                n.monthlyQuotaBytes?.toString() ?: "",
                n.billingCycleDay.toString(),
                cycleUsage.totalIn.toString(),
                cycleUsage.totalOut.toString(),
                n.totalBytesIn.toString(),
                n.totalBytesOut.toString(),
                DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(n.firstSeen)),
                DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(n.lastSeen)),
            )
            sb.append(row.joinToString(",") { CsvExporter.escape(it) }).append('\n')
        }
        withContext(Dispatchers.IO) {
            output.write(sb.toString().toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    suspend fun exportDetailedUsageCsv(output: OutputStream, nowEpochSec: Long = Instant.now().epochSecond) {
        val networks = db.networkDao().getAll()
        val sb = StringBuilder()
        sb.append(
            "network_id,display_name,interface,transport_type,carrier_name,identity_source,identity_confidence," +
                "is_hotspot,user_override_hotspot,gateway_ip,gateway_mac,subnet_cidr,quota_period," +
                "quota_bytes,billing_cycle_day,cycle_bytes_in,cycle_bytes_out,total_bytes_in,total_bytes_out," +
                "first_seen_iso8601,last_seen_iso8601\n"
        )
        for (n in networks) {
            val cycleStart = BillingCycleCalculator.cycleStartEpochSec(nowEpochSec, n.billingCycleDay)
            val cycleUsage = db.usageHourlyDao().sumSince(n.id, cycleStart)
            val name = NetworkDisplayNameResolver.resolveForStored(
                userFriendlyName = n.userFriendlyName,
                ssid = n.ssid,
                transportWireValue = n.transportType,
                isHotspot = n.isHotspot,
                carrierName = n.carrierName,
            )
            val overrideStr = when (n.userOverrideHotspot) {
                true -> "true"
                false -> "false"
                null -> ""
            }
            val quotaConfig = n.toQuotaConfig()
            val row = listOf(
                n.id,
                name,
                n.interfaceName,
                n.transportType,
                n.carrierName ?: "",
                n.identitySource,
                n.identityConfidence,
                n.isHotspot.toString(),
                overrideStr,
                n.gatewayIp ?: "",
                n.gatewayMac ?: "",
                n.subnetCidr ?: "",
                quotaConfig.periodType.wireValue,
                quotaConfig.quotaBytes?.toString() ?: "",
                n.billingCycleDay.toString(),
                cycleUsage.totalIn.toString(),
                cycleUsage.totalOut.toString(),
                n.totalBytesIn.toString(),
                n.totalBytesOut.toString(),
                DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(n.firstSeen)),
                DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(n.lastSeen)),
            )
            sb.append(row.joinToString(",") { CsvExporter.escape(it) }).append('\n')
        }
        withContext(Dispatchers.IO) {
            output.write(sb.toString().toByteArray(Charsets.UTF_8))
            output.flush()
        }
    }

    suspend fun backupSqlite(context: Context, destOutput: OutputStream): Boolean {
        db.maintenanceDao().checkpoint(SimpleSQLiteQuery("PRAGMA wal_checkpoint(TRUNCATE)"))
        val dbFile = context.getDatabasePath(UsageStoreDatabase.DB_NAME)
        if (!dbFile.exists()) return false
        withContext(Dispatchers.IO) {
            dbFile.inputStream().use { input ->
                input.copyTo(destOutput)
            }
            destOutput.flush()
        }
        return true
    }

    suspend fun saveAppRule(rule: AppRuleRecord) {
        db.appRuleDao().upsert(
            AppRuleEntity(
                appId = rule.appId,
                displayName = rule.displayName,
                quotaBytes = rule.quotaBytes,
                quotaHotspotOnly = rule.quotaHotspotOnly,
                quotaAction = rule.quotaAction.wireValue,
                downloadLimitBps = rule.downloadLimitBps,
                uploadLimitBps = rule.uploadLimitBps,
                hotspotShieldBlocked = rule.hotspotShieldBlocked,
                quotaPeriod = rule.quotaPeriod,
            )
        )
    }

    suspend fun getAppRules(): List<AppRuleRecord> =
        db.appRuleDao().getAll().map { it.toModel() }

    suspend fun queryHourlyBuckets(
        networkId: String?,
        sinceEpochSec: Long,
        untilEpochSec: Long,
    ): List<HourlyBucketSumRow> =
        db.usageHourlyDao().queryBuckets(networkId, sinceEpochSec, untilEpochSec)

    suspend fun pruneOldData(cutoffEpochSec: Long): Int = db.withTransaction {
        val networkDeleted = db.usageHourlyDao().pruneOlderThan(cutoffEpochSec)
        val appDeleted = db.appUsageHourlyDao().pruneOlderThan(cutoffEpochSec)
        networkDeleted + appDeleted
    }

    suspend fun upsertRouterPolicy(record: RouterDevicePolicyRecord) {
        db.routerPolicyDao().upsertPolicy(
            RouterDevicePolicyEntity(
                id = record.id,
                networkId = record.networkId,
                macAddress = record.macAddress,
                nickname = record.nickname,
                isManuallyBlocked = record.isManuallyBlocked,
                dailyQuotaBytes = record.dailyQuotaBytes,
                monthlyQuotaBytes = record.monthlyQuotaBytes,
                downloadLimitKbps = record.downloadLimitKbps,
                uploadLimitKbps = record.uploadLimitKbps,
                scheduleEnabled = record.scheduleEnabled,
                scheduleMode = record.scheduleMode.wireValue,
                scheduleDaysMask = record.scheduleDaysMask,
                scheduleStartMin = record.scheduleStartMin,
                scheduleEndMin = record.scheduleEndMin,
                todayUsedBytes = record.todayUsedBytes,
                monthUsedBytes = record.monthUsedBytes,
                lastRawRxBytes = record.lastRawRxBytes,
                lastRawTxBytes = record.lastRawTxBytes,
                usageDayKey = record.usageDayKey,
                usageMonthKey = record.usageMonthKey,
                autoBlockedReason = record.autoBlockedReason,
            )
        )
    }
}

@kotlinx.serialization.Serializable
private data class VodafoneSecretsBundle(
    val oauthSession: com.myapps.networkmonitor.core.model.VodafoneOAuthSession? = null,
    val capturedRequests: List<com.myapps.networkmonitor.core.model.TelecomCapturedRequest> = emptyList(),
    val telegramBotToken: String = "",
    val cloudflareApiSecret: String = "",
)

fun AppRuleEntity.toModel(): AppRuleRecord = AppRuleRecord(
    appId = appId,
    displayName = displayName,
    quotaBytes = quotaBytes,
    quotaHotspotOnly = quotaHotspotOnly,
    quotaAction = AppQuotaAction.entries.firstOrNull { it.wireValue == quotaAction } ?: AppQuotaAction.NOTIFY,
    downloadLimitBps = downloadLimitBps,
    uploadLimitBps = uploadLimitBps,
    hotspotShieldBlocked = hotspotShieldBlocked,
    quotaPeriod = quotaPeriod,
)

fun RouterDevicePolicyEntity.toModel(): RouterDevicePolicyRecord = RouterDevicePolicyRecord(
    id = id,
    networkId = networkId,
    macAddress = macAddress,
    nickname = nickname,
    isManuallyBlocked = isManuallyBlocked,
    dailyQuotaBytes = dailyQuotaBytes,
    monthlyQuotaBytes = monthlyQuotaBytes,
    downloadLimitKbps = downloadLimitKbps,
    uploadLimitKbps = uploadLimitKbps,
    scheduleEnabled = scheduleEnabled,
    scheduleMode = RouterScheduleMode.entries.firstOrNull { it.wireValue == scheduleMode }
        ?: RouterScheduleMode.ALLOW_ONLY_DURING_WINDOW,
    scheduleDaysMask = scheduleDaysMask,
    scheduleStartMin = scheduleStartMin,
    scheduleEndMin = scheduleEndMin,
    todayUsedBytes = todayUsedBytes,
    monthUsedBytes = monthUsedBytes,
    lastRawRxBytes = lastRawRxBytes,
    lastRawTxBytes = lastRawTxBytes,
    usageDayKey = usageDayKey,
    usageMonthKey = usageMonthKey,
    autoBlockedReason = autoBlockedReason,
)

fun NetworkEntity.toQuotaConfig(): NetworkQuotaConfig {
    val period = QuotaPeriodType.entries.firstOrNull { it.wireValue == quotaPeriod } ?: QuotaPeriodType.MONTHLY
    val quotaBytes = when (period) {
        QuotaPeriodType.DAILY -> dailyQuotaBytes ?: monthlyQuotaBytes
        QuotaPeriodType.MONTHLY -> monthlyQuotaBytes ?: dailyQuotaBytes
    }
    val thresholds = warningThresholdsCsv.split(',')
        .mapNotNull { it.trim().toIntOrNull() }
        .filter { it in 1..100 }
        .distinct()
        .ifEmpty { listOf(50, 80, 90, 100) }
    return NetworkQuotaConfig(
        networkId = id,
        enabled = quotaEnabled,
        quotaBytes = quotaBytes,
        periodType = period,
        billingCycleDay = billingCycleDay,
        unit = quotaUnit,
        warningThresholdsPct = thresholds,
    )
}

fun NetworkEntity.toIdentity(): NetworkIdentity {
    val transport = NetworkTransportType.entries.firstOrNull { it.wireValue == transportType } ?: NetworkTransportType.OTHER
    val idSource = IdentitySource.entries.firstOrNull { it.wireValue == identitySource } ?: IdentitySource.UNAVAILABLE
    val idConf = IdentityConfidence.entries.firstOrNull { it.wireValue == identityConfidence } ?: IdentityConfidence.LOW
    val base = NetworkIdentity(
        fingerprintId = id,
        gatewayMac = gatewayMac,
        gatewayIp = gatewayIp,
        subnetCidr = subnetCidr,
        interfaceName = interfaceName,
        transportType = transport,
        ssid = if (transport == NetworkTransportType.WIFI) SsidSanitizer.sanitize(ssid) else null,
        carrierName = carrierName,
        isHotspot = isHotspot,
        confidence = HotspotConfidence.entries.firstOrNull { it.wireValue == confidence } ?: HotspotConfidence.UNMETERED,
        score = 0,
        userFriendlyName = userFriendlyName,
        userOverrideHotspot = userOverrideHotspot,
        connectionType = ConnectionType.fromTransport(transport, isHotspot),
        isRoaming = isRoaming,
        identitySource = idSource,
        identityConfidence = idConf,
    )
    return base.copy(displayName = NetworkDisplayNameResolver.resolve(base))
}

object CsvExporter {
    fun escape(value: String): String {
        val neutralized = if (value.firstOrNull() in setOf('=', '+', '-', '@')) "'$value" else value
        val needsQuotes = neutralized.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuotes) return neutralized
        return "\"" + neutralized.replace("\"", "\"\"") + "\""
    }
}

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideUsageStoreDatabase(@ApplicationContext context: Context): UsageStoreDatabase {
        val dbFile = context.getDatabasePath(UsageStoreDatabase.DB_NAME)
        runCatching {
            DatabaseIntegrityGuard.quarantineIfCorrupt(dbFile)
        }.onFailure { err ->
            Log.w(TAG, "Integrity check skipped: ${err.javaClass.simpleName}: ${err.message}")
        }
        return Room.databaseBuilder(context, UsageStoreDatabase::class.java, UsageStoreDatabase.DB_NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(
                UsageStoreDatabase.MIGRATION_1_2,
                UsageStoreDatabase.MIGRATION_2_3,
                UsageStoreDatabase.MIGRATION_1_3,
            )
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    DatabaseOpenPragmas.configureOnOpen(db)
                }
            })
            .build()
    }

    @Provides
    @Singleton
    fun provideNetworkDatabaseRepository(
        db: UsageStoreDatabase,
        secretVault: SecretVault,
    ): NetworkDatabaseRepository = NetworkDatabaseRepository(db, secretVault)

    @Provides
    @Singleton
    fun provideUsageAccumulator(
        repository: NetworkDatabaseRepository,
    ): UsageAccumulator = UsageAccumulator(
        onEnsureNetwork = { net -> repository.ensureNetwork(net) },
        onFlushBuckets = { buckets -> repository.flushHourlyBuckets(buckets) },
        onLoadLifetimeBytes = { netId ->
            val sum = repository.db.usageHourlyDao().sumSince(netId, 0L)
            sum.totalIn to sum.totalOut
        },
    )
}
