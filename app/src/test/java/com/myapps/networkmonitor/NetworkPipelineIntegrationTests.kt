package com.myapps.networkmonitor

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.analytics.AnalyticsQuery
import com.myapps.networkmonitor.core.analytics.UsageAnalyticsEngine
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.database.DatabaseModule
import com.myapps.networkmonitor.core.database.FlushTrigger
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.UsageAccumulator
import com.myapps.networkmonitor.core.model.AnalyticsTimeRange
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.MeasurementSource
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkQuotaConfig
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.QuotaPeriodType
import com.myapps.networkmonitor.core.model.TrafficTick
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGatewayConfig
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import com.myapps.networkmonitor.core.vpn.TunnelRuntimeStats
import com.myapps.networkmonitor.core.vpn.VpnGuardController
import com.myapps.networkmonitor.service.BootCompletedReceiver
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import okhttp3.OkHttpClient
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class NetworkPipelineIntegrationTests {

    @Test
    fun `end-to-end accounting pipeline preserves consistent totals across Accumulator, Hub Quota, Analytics, and CSV`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(com.myapps.networkmonitor.core.database.UsageStoreDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val db = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val vault = InMemorySecretVault()
            val repo = NetworkDatabaseRepository(db, vault)
            val acc = UsageAccumulator(
                flushIntervalMs = 60_000L,
                volumeThresholdBytes = 100_000_000L,
                onEnsureNetwork = { repo.ensureNetwork(it) },
                onFlushBuckets = { repo.flushHourlyBuckets(it) },
                onLoadLifetimeBytes = { netId ->
                    val s = repo.db.usageHourlyDao().sumSince(netId, 0L)
                    s.totalIn to s.totalOut
                },
            )
            val hub = MonitorRuntimeHub(repo, vault, VodafoneCompanionSyncClient(OkHttpClient(), vault), acc)
            val analytics = UsageAnalyticsEngine(repo)

            val nowMs = System.currentTimeMillis()
            val net1 = NetworkIdentity(
                fingerprintId = "net_fiber_office",
                gatewayMac = "aa:bb:cc:dd:ee:01",
                gatewayIp = "192.168.1.1",
                subnetCidr = "192.168.1.0/24",
                interfaceName = "wlan0",
                transportType = NetworkTransportType.WIFI,
                ssid = "OfficeFiber",
                isHotspot = false,
                confidence = HotspotConfidence.UNMETERED,
                score = 0,
                connectionType = ConnectionType.WIFI,
                measurementSource = MeasurementSource.TRAFFIC_STATS_TOTAL,
                measurementQuality = MeasurementQuality.MEASURED,
            )

            acc.setActiveNetwork(net1)
            acc.record(TrafficTick("wlan0", 300_000_000L, 100_000_000L, 1_000.0, 500.0, false, nowMs))

            repo.saveNetworkQuotaConfig(
                NetworkQuotaConfig(
                    networkId = "net_fiber_office",
                    enabled = true,
                    quotaBytes = 1_000_000_000L,
                    periodType = QuotaPeriodType.DAILY,
                    unit = "GB",
                    warningThresholdsPct = listOf(50, 80, 90, 100),
                )
            )
            val entity = db.networkDao().getById("net_fiber_office")
            assertNotNull(entity)

            // Even BEFORE SQLite flush, Hub + Analytics include RAM delta
            hub.refreshCycleUsageForNetwork("net_fiber_office", entity, MeasurementQuality.MEASURED)
            val uiBeforeFlush = hub.uiState.value
            assertEquals(300_000_000L, uiBeforeFlush.todayBytesIn)
            assertEquals(100_000_000L, uiBeforeFlush.todayBytesOut)
            assertEquals(600_000_000L, uiBeforeFlush.activeQuotaStatus?.remainingBytes)

            val reportBeforeFlush = analytics.queryReport(
                AnalyticsQuery(AnalyticsTimeRange.TODAY, networkId = "net_fiber_office"),
                acc.uncommittedSnapshot(),
                Instant.ofEpochMilli(nowMs).epochSecond,
            )
            assertEquals(400_000_000L, reportBeforeFlush.totalBytes)

            // Flush to SQLite -> totals remain exact (no double counting!) and CSV reflects same bytes
            acc.flush(FlushTrigger.MANUAL)
            hub.refreshCycleUsageForNetwork("net_fiber_office", entity, MeasurementQuality.MEASURED)
            assertEquals(600_000_000L, hub.uiState.value.activeQuotaStatus?.remainingBytes)

            val reportAfterFlush = analytics.queryReport(
                AnalyticsQuery(AnalyticsTimeRange.TODAY, networkId = "net_fiber_office"),
                acc.uncommittedSnapshot(),
                Instant.ofEpochMilli(nowMs).epochSecond,
            )
            assertEquals(400_000_000L, reportAfterFlush.totalBytes)

            val csvOut = ByteArrayOutputStream()
            repo.exportUsageCsv(csvOut, Instant.ofEpochMilli(nowMs).epochSecond)
            val csvText = csvOut.toString("UTF-8")
            assertTrue(csvText.contains("OfficeFiber"))
            assertTrue(csvText.contains("300000000"))
            assertTrue(csvText.contains("100000000"))

            // Increasing quota limit clears stale fired threshold deduplication states
            repo.recordFiredQuotaThreshold("net_fiber_office", "daily_test", 80, 1_700_000_000L)
            assertEquals(setOf(80), repo.getFiredQuotaThresholds("net_fiber_office", "daily_test"))
            repo.saveNetworkQuotaConfig(
                NetworkQuotaConfig("net_fiber_office", enabled = true, quotaBytes = 5_000_000_000L, periodType = QuotaPeriodType.DAILY)
            )
            assertTrue(repo.getFiredQuotaThresholds("net_fiber_office", "daily_test").isEmpty())

            // Deleting an active network after discardNetwork prevents orphaned foreign-key flush failures
            acc.record(TrafficTick("wlan0", 5_000L, 2_000L, 100.0, 50.0, false, nowMs + 1000L))
            acc.discardNetwork("net_fiber_office")
            db.networkDao().deleteById("net_fiber_office")
            acc.flush(FlushTrigger.MANUAL) // must not throw

            // Transitioning to null (Disconnected) zeros active UI counters
            hub.refreshCycleUsageForNetwork(null, null)
            assertEquals(0L, hub.uiState.value.todayBytesIn)
            assertEquals(0L, hub.uiState.value.cycleUsedBytes)
            assertNull(hub.uiState.value.activeQuotaStatus)
        } finally {
            db.close()
        }
    }

    @Test
    fun `VpnGuardController hydrates persisted app rules and guard mode after process restart and BootCompletedReceiver ignores unrelated actions`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(com.myapps.networkmonitor.core.database.UsageStoreDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val db = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val repo = NetworkDatabaseRepository(db, InMemorySecretVault())
            repo.saveAppRule(AppRuleRecord("com.video.app", "Video", quotaBytes = 5_000L, downloadLimitBps = 128_000L, hotspotShieldBlocked = true))
            repo.saveVodafoneState(
                VodafoneAccountState(
                    gatewayConfig = VodafoneGatewayConfig(
                        mode = VodafoneGatewayMode.DATA_SAVER,
                        customBlockedDomains = listOf("ads.example.com"),
                    ),
                )
            )

            val freshController = VpnGuardController(ctx)
            assertFalse(freshController.isHydratedFromPersistence)
            freshController.hydrateFromRepositoryIfNeeded(repo)
            assertTrue(freshController.isHydratedFromPersistence)
            assertEquals(VodafoneGatewayMode.DATA_SAVER, freshController.snapshot.value.mode)
            assertTrue("com.video.app" in freshController.snapshot.value.blockedPackages)
            assertEquals(128_000L, freshController.snapshot.value.packageRateLimitsBps["com.video.app"])
            assertEquals(listOf("ads.example.com"), freshController.snapshot.value.customBlockedDomains)

            // Updating app rules externally must NOT prevent hydrateFromRepositoryIfNeeded from restoring persisted guard mode!
            val rulesFirstController = VpnGuardController(ctx)
            rulesFirstController.updateAppRules(listOf(AppRuleRecord("com.other.app", "Other", hotspotShieldBlocked = true)))
            assertFalse(rulesFirstController.isHydratedFromPersistence)
            rulesFirstController.hydrateFromRepositoryIfNeeded(repo)
            assertTrue(rulesFirstController.isHydratedFromPersistence)
            assertEquals(VodafoneGatewayMode.DATA_SAVER, rulesFirstController.snapshot.value.mode)
            assertTrue("com.other.app" in rulesFirstController.snapshot.value.blockedPackages)
            assertEquals(listOf("ads.example.com"), rulesFirstController.snapshot.value.customBlockedDomains)

            // TunnelRuntimeStats.endSession resets stale payload counters
            TunnelRuntimeStats.dlPayload.set(123_456L)
            TunnelRuntimeStats.ulPayload.set(65_432L)
            TunnelRuntimeStats.endSession()
            assertEquals(0L, TunnelRuntimeStats.dlPayload.get())
            assertEquals(0L, TunnelRuntimeStats.ulPayload.get())

            // BootCompletedReceiver must safely ignore non-boot actions without throwing
            BootCompletedReceiver().onReceive(ctx, Intent("android.intent.action.AIRPLANE_MODE"))
        } finally {
            db.close()
        }
    }
}
