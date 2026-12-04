package com.myapps.networkmonitor.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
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
class DatabaseMigration1To2Tests {

    @Test
    fun `migration 1 to 2 preserves existing networks and app_rules with default daily quota_period`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(UsageStoreDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val legacyDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            legacyDb.execSQL(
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
            legacyDb.execSQL("CREATE INDEX IF NOT EXISTS `idx_networks_hotspot` ON `networks` (`is_hotspot`)")
            legacyDb.execSQL(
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
            legacyDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_network_hourly_bucket` ON `usage_hourly` (`network_id`, `bucket_start`)")
            legacyDb.execSQL("CREATE INDEX IF NOT EXISTS `idx_hourly_timestamp` ON `usage_hourly` (`bucket_start`)")
            legacyDb.execSQL(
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
                    PRIMARY KEY(`app_id`)
                )
                """.trimIndent(),
            )
            legacyDb.execSQL(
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
            legacyDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_app_network_hourly` ON `app_usage_hourly` (`app_id`, `network_id`, `bucket_start`)")
            legacyDb.execSQL("CREATE INDEX IF NOT EXISTS `idx_app_hourly_bucket` ON `app_usage_hourly` (`bucket_start`)")
            legacyDb.execSQL("CREATE INDEX IF NOT EXISTS `idx_app_hourly_network` ON `app_usage_hourly` (`network_id`)")
            legacyDb.execSQL(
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
            legacyDb.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `vodafone_account_state` (
                    `account_key` TEXT NOT NULL,
                    `state_json` TEXT NOT NULL,
                    `updated_at` INTEGER NOT NULL,
                    PRIMARY KEY(`account_key`)
                )
                """.trimIndent(),
            )
            legacyDb.execSQL(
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
            legacyDb.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `idx_router_device_policies_net` ON `router_device_policies` (`network_id`, `mac_address`)")
            legacyDb.execSQL(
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
            legacyDb.execSQL("CREATE INDEX IF NOT EXISTS `idx_router_site_blocks_net` ON `router_per_device_site_blocks` (`network_id`)")

            legacyDb.execSQL(
                """
                INSERT INTO `networks` VALUES (
                    'net_v1_wifi', 'Sasa gaber', '24:79:ef:45:b1:2b', '24:79:ef:45:b1:2b',
                    '192.168.1.1', '192.168.1.0/24', 'wlan0', 'wifi', 0, 'unmetered',
                    NULL, 'Sasa gaber', 150000000000, 1, 8192, 4096, 1700000000, 1700003600
                )
                """.trimIndent(),
            )
            legacyDb.execSQL("INSERT INTO `usage_hourly` (`network_id`, `bucket_start`, `bytes_in`, `bytes_out`) VALUES ('net_v1_wifi', 1700000000, 8192, 4096)")
            legacyDb.execSQL("INSERT INTO `app_rules` VALUES ('com.example.video', 'Video App', 104857600, 0, 'block', 512000, 128000, 1)")
            legacyDb.version = 1
        } finally {
            legacyDb.close()
        }

        val migratedDb = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val repo = NetworkDatabaseRepository(migratedDb, InMemorySecretVault())
            val nets = migratedDb.networkDao().getAll()
            assertEquals(1, nets.size)
            assertEquals("Sasa gaber", nets.first().ssid)

            val hourly = migratedDb.usageHourlyDao().sumSince("net_v1_wifi", 0L)
            assertEquals(8192L, hourly.totalIn)
            assertEquals(4096L, hourly.totalOut)

            val rule = repo.getAppRules().firstOrNull { it.appId == "com.example.video" }
            assertNotNull(rule)
            assertEquals("daily", rule!!.quotaPeriod)
            assertEquals(104857600L, rule.quotaBytes)
            assertEquals(512000L, rule.downloadLimitBps)
            assertTrue(rule.hotspotShieldBlocked)
        } finally {
            migratedDb.close()
        }
    }
}
