package com.myapps.networkmonitor.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DatabaseMigration2To3Tests {

    @Test
    fun `migration 2 to 3 preserves all v1_0_4 data and backfills network_usage_daily`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(UsageStoreDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val legacyV2Db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `networks` (
                    `id` TEXT NOT NULL,
                    `ssid` TEXT,
                    `bssid` TEXT,
                    `gateway_mac` TEXT,
                    `gateway_ip` TEXT,
                    `subnet_cidr` TEXT,
                    `interface_name` TEXT NOT NULL,
                    `transport_type` TEXT NOT NULL,
                    `is_hotspot` INTEGER NOT NULL,
                    `confidence` TEXT NOT NULL,
                    `user_override_hotspot` INTEGER,
                    `user_friendly_name` TEXT,
                    `monthly_quota_bytes` INTEGER,
                    `billing_cycle_day` INTEGER NOT NULL,
                    `total_bytes_in` INTEGER NOT NULL,
                    `total_bytes_out` INTEGER NOT NULL,
                    `first_seen` INTEGER NOT NULL,
                    `last_seen` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("CREATE INDEX IF NOT EXISTS `idx_networks_hotspot` ON `networks` (`is_hotspot`)")
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `usage_hourly` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `bucket_start` INTEGER NOT NULL,
                    `bytes_in` INTEGER NOT NULL,
                    `bytes_out` INTEGER NOT NULL,
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_network_hourly_bucket` ON `usage_hourly` (`network_id`, `bucket_start`)")
            legacyV2Db.execSQL("CREATE INDEX IF NOT EXISTS `idx_hourly_timestamp` ON `usage_hourly` (`bucket_start`)")
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `app_rules` (
                    `app_id` TEXT NOT NULL,
                    `display_name` TEXT NOT NULL,
                    `quota_bytes` INTEGER,
                    `quota_hotspot_only` INTEGER NOT NULL,
                    `quota_action` TEXT NOT NULL,
                    `download_limit_bps` INTEGER,
                    `upload_limit_bps` INTEGER,
                    `hotspot_shield_blocked` INTEGER NOT NULL,
                    `quota_period` TEXT NOT NULL DEFAULT 'daily',
                    PRIMARY KEY(`app_id`)
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `app_usage_hourly` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `app_id` TEXT NOT NULL,
                    `display_name` TEXT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `bucket_start` INTEGER NOT NULL,
                    `bytes_in` INTEGER NOT NULL,
                    `bytes_out` INTEGER NOT NULL,
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_app_network_hourly` ON `app_usage_hourly` (`app_id`, `network_id`, `bucket_start`)")
            legacyV2Db.execSQL("CREATE INDEX IF NOT EXISTS `idx_app_hourly_bucket` ON `app_usage_hourly` (`bucket_start`)")
            legacyV2Db.execSQL("CREATE INDEX IF NOT EXISTS `idx_app_hourly_network` ON `app_usage_hourly` (`network_id`)")
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `network_quota_profiles` (
                    `network_id` TEXT NOT NULL,
                    `calibrated_remaining_bytes` INTEGER,
                    `calibrated_at` INTEGER,
                    `baseline_mac_cycle_bytes` INTEGER NOT NULL,
                    `baseline_router_cycle_bytes` INTEGER NOT NULL,
                    `router_accumulated_cycle_bytes` INTEGER NOT NULL,
                    `router_last_raw_in` INTEGER,
                    `router_last_raw_out` INTEGER,
                    `router_cycle_start_epoch` INTEGER,
                    `upnp_enabled` INTEGER NOT NULL,
                    `upnp_control_url` TEXT,
                    `upnp_service_type` TEXT,
                    `auto_saver_enabled` INTEGER NOT NULL,
                    `auto_saver_threshold_pct` INTEGER NOT NULL,
                    `isp_sync_enabled` INTEGER NOT NULL,
                    `isp_sync_interval_minutes` INTEGER NOT NULL,
                    `isp_curl_request` TEXT,
                    `isp_json_path` TEXT,
                    `isp_value_unit` TEXT NOT NULL,
                    `isp_last_sync_at` INTEGER,
                    `isp_last_status` TEXT,
                    `telecom_metadata_json` TEXT,
                    PRIMARY KEY(`network_id`),
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `vodafone_account_state` (
                    `account_key` TEXT NOT NULL,
                    `state_json` TEXT NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_key`)
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `router_device_policies` (
                    `id` TEXT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `mac_address` TEXT NOT NULL,
                    `nickname` TEXT,
                    `is_manually_blocked` INTEGER NOT NULL,
                    `daily_quota_bytes` INTEGER,
                    `monthly_quota_bytes` INTEGER,
                    `download_limit_kbps` INTEGER,
                    `upload_limit_kbps` INTEGER,
                    `schedule_enabled` INTEGER NOT NULL,
                    `schedule_mode` TEXT NOT NULL,
                    `schedule_days_mask` INTEGER NOT NULL,
                    `schedule_start_min` INTEGER NOT NULL,
                    `schedule_end_min` INTEGER NOT NULL,
                    `today_used_bytes` INTEGER NOT NULL,
                    `month_used_bytes` INTEGER NOT NULL,
                    `last_raw_rx_bytes` INTEGER,
                    `last_raw_tx_bytes` INTEGER,
                    `usage_day_key` TEXT,
                    `usage_month_key` TEXT,
                    `auto_blocked_reason` TEXT,
                    PRIMARY KEY(`id`),
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_router_device_policies_net` ON `router_device_policies` (`network_id`, `mac_address`)")
            legacyV2Db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `router_per_device_site_blocks` (
                    `id` TEXT NOT NULL,
                    `network_id` TEXT NOT NULL,
                    `device_mac` TEXT NOT NULL,
                    `device_name` TEXT NOT NULL,
                    `device_ip` TEXT NOT NULL,
                    `domain` TEXT NOT NULL,
                    `blocked_ips_csv` TEXT NOT NULL,
                    PRIMARY KEY(`id`),
                    FOREIGN KEY(`network_id`) REFERENCES `networks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("CREATE INDEX IF NOT EXISTS `idx_router_site_blocks_net` ON `router_per_device_site_blocks` (`network_id`)")

            legacyV2Db.execSQL(
                """
                INSERT INTO `networks` VALUES (
                    'net_v2_home', 'HomeFiber', 'aa:bb:cc:dd:ee:01', 'aa:bb:cc:dd:ee:01',
                    '192.168.1.1', '192.168.1.0/24', 'wlan0', 'wifi', 0, 'unmetered',
                    NULL, 'Home Fiber', 200000000000, 5, 5000000, 1200000, 1700000000, 1700086400
                )
                """.trimIndent(),
            )
            legacyV2Db.execSQL("INSERT INTO `usage_hourly` (`network_id`, `bucket_start`, `bytes_in`, `bytes_out`) VALUES ('net_v2_home', 1700000000, 3000000, 700000)")
            legacyV2Db.execSQL("INSERT INTO `usage_hourly` (`network_id`, `bucket_start`, `bytes_in`, `bytes_out`) VALUES ('net_v2_home', 1700003600, 2000000, 500000)")
            legacyV2Db.execSQL("INSERT INTO `app_rules` VALUES ('com.example.stream', 'Stream App', 52428800, 1, 'pause', 256000, 64000, 0, 'monthly')")
            legacyV2Db.execSQL("INSERT INTO `vodafone_account_state` VALUES ('vodafone_egypt', '{\"accountKey\":\"vodafone_egypt\"}', 1700003600)")
            legacyV2Db.version = 2
        } finally {
            legacyV2Db.close()
        }

        val migratedDb = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val repo = NetworkDatabaseRepository(migratedDb, InMemorySecretVault())
            val net = migratedDb.networkDao().getById("net_v2_home")
            assertNotNull(net)
            assertEquals("HomeFiber", net!!.ssid)
            assertEquals("Home Fiber", net.userFriendlyName)
            assertEquals(200_000_000_000L, net.monthlyQuotaBytes)
            assertEquals(5, net.billingCycleDay)

            val hourly = migratedDb.usageHourlyDao().sumSince("net_v2_home", 0L)
            assertEquals(5_000_000L, hourly.totalIn)
            assertEquals(1_200_000L, hourly.totalOut)

            val dailyRows = migratedDb.networkUsageDailyDao().queryDaily("net_v2_home", null, 0L, Long.MAX_VALUE)
            assertTrue(dailyRows.isNotEmpty())
            assertEquals(5_000_000L, dailyRows.sumOf { it.bytesIn })
            assertEquals(1_200_000L, dailyRows.sumOf { it.bytesOut })

            val rule = repo.getAppRules().firstOrNull { it.appId == "com.example.stream" }
            assertNotNull(rule)
            assertEquals("monthly", rule!!.quotaPeriod)

            val vodafone = migratedDb.vodafoneDao().getByKey("vodafone_egypt")
            assertNotNull(vodafone)

            // Verify new v3 operations work immediately after migration
            repo.saveAccountingCheckpoint(
                AccountingCheckpointEntity(
                    scopeKey = "device_primary",
                    networkId = "net_v2_home",
                    connectionType = "wifi",
                    interfaceName = "wlan0",
                    bootIdMs = 123456L,
                    lastRawRx = 9000L,
                    lastRawTx = 3000L,
                )
            )
            assertEquals(9000L, repo.getAccountingCheckpoint("device_primary")?.lastRawRx)

            repo.saveNetworkQuotaConfig(
                NetworkQuotaConfig(
                    networkId = "net_v2_home",
                    enabled = true,
                    quotaBytes = 2_000_000_000L,
                    periodType = QuotaPeriodType.DAILY,
                    billingCycleDay = 5,
                    unit = "GB",
                    warningThresholdsPct = listOf(50, 80, 100),
                )
            )
            val savedConfig = repo.loadNetworkQuotaConfig("net_v2_home")
            assertEquals(QuotaPeriodType.DAILY, savedConfig?.periodType)
            assertEquals(2_000_000_000L, savedConfig?.quotaBytes)

            repo.recordFiredQuotaThreshold("net_v2_home", "daily_2026-12-04", 80, 1700003600L)
            assertEquals(setOf(80), repo.getFiredQuotaThresholds("net_v2_home", "daily_2026-12-04"))
        } finally {
            migratedDb.close()
        }
    }
}
