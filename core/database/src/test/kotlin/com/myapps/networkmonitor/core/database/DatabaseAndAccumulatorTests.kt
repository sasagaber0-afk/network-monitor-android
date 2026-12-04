package com.myapps.networkmonitor.core.database

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.RouterDevicePolicyRecord
import com.myapps.networkmonitor.core.model.TelecomCapturedRequest
import com.myapps.networkmonitor.core.model.TrafficTick
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneCompanionConfig
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DatabaseAndAccumulatorTests {
    private lateinit var db: UsageStoreDatabase
    private lateinit var vault: InMemorySecretVault
    private lateinit var repo: NetworkDatabaseRepository

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, UsageStoreDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = InMemorySecretVault()
        repo = NetworkDatabaseRepository(db, vault)
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `delete network cascades across all child tables including app usage and router policies`() = runTest {
        val identity = NetworkIdentity(
            fingerprintId = "net_abc",
            gatewayMac = "aa:bb:cc:dd:ee:ff",
            gatewayIp = "192.168.8.1",
            subnetCidr = "192.168.8.0/24",
            interfaceName = "wlan0",
            transportType = NetworkTransportType.WIFI,
            isHotspot = false,
            confidence = HotspotConfidence.UNMETERED,
            score = 0,
        )
        repo.ensureNetwork(identity, 1_700_000_000L)
        repo.flushHourlyBuckets(listOf(HourlyUsageDelta("net_abc", 1_700_000_000L, 1000L, 500L)), 1_700_000_000L)
        db.appUsageHourlyDao().upsertAdd("com.example.app", "Example", "net_abc", 1_700_000_000L, 200L, 100L)
        repo.upsertRouterPolicy(RouterDevicePolicyRecord("p1", "net_abc", "11:22:33:44:55:66"))

        db.networkDao().deleteById("net_abc")

        val sumAfterDelete = db.usageHourlyDao().sumSince("net_abc", 0L)
        assertEquals(0L, sumAfterDelete.totalIn + sumAfterDelete.totalOut)
        assertTrue(db.appUsageHourlyDao().queryAppBreakdown(0L, "net_abc").isEmpty())
        assertTrue(db.routerPolicyDao().getPolicies("net_abc").isEmpty())
    }

    @Test
    fun `vodafone secrets are redacted in sqlite and roundtrip via SecretVault`() = runTest {
        val state = VodafoneAccountState(
            oauthSession = VodafoneOAuthSession(accessToken = "jwt-demo", refreshToken = "refresh-demo"),
            companionConfig = VodafoneCompanionConfig(
                telegramEnabled = true,
                telegramBotToken = "bot-demo-token",
                telegramChatId = "123456",
                cloudflareEnabled = true,
                cloudflareWorkerUrl = "https://example.workers.dev",
                cloudflareApiSecret = "cf-secret-demo",
            ),
            metadata = com.myapps.networkmonitor.core.model.TelecomAccountMetadata(
                capturedRequests = listOf(TelecomCapturedRequest("dxl1", "curl -H 'Authorization: Bearer secret'", 1_700_000_000L)),
            ),
        )
        repo.saveVodafoneState(state, 1_700_000_000L)

        val rawRow = db.vodafoneDao().getByKey("vodafone_egypt")!!
        assertFalse(rawRow.redactedStateJson.contains("jwt-demo"))
        assertFalse(rawRow.redactedStateJson.contains("refresh-demo"))
        assertFalse(rawRow.redactedStateJson.contains("bot-demo-token"))
        assertFalse(rawRow.redactedStateJson.contains("cf-secret-demo"))

        val loaded = repo.loadVodafoneState()!!
        assertEquals("jwt-demo", loaded.oauthSession?.accessToken)
        assertEquals("bot-demo-token", loaded.companionConfig.telegramBotToken)
        assertEquals("cf-secret-demo", loaded.companionConfig.cloudflareApiSecret)
    }

    @Test
    fun `csv export outputs exact 17-column header and RFC 4180 escaping`() = runTest {
        val id = NetworkIdentity(
            fingerprintId = "net_csv",
            interfaceName = "wlan0",
            transportType = NetworkTransportType.WIFI,
            isHotspot = true,
            confidence = HotspotConfidence.CONFIRMED,
            score = 80,
            userFriendlyName = "Cafe, \"Fast\" Wi-Fi",
        )
        repo.ensureNetwork(id, 1_700_000_000L)
        val baos = ByteArrayOutputStream()
        repo.exportUsageCsv(baos, 1_700_000_100L)
        val csv = baos.toString("UTF-8")
        val lines = csv.trimEnd('\n').lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("network_id,display_name,interface,transport_type,is_hotspot"))
        assertEquals(17, lines[0].split(',').size)
        assertTrue(lines[1].contains("\"Cafe, \"\"Fast\"\" Wi-Fi\""))
    }

    @Test
    fun `UsageAccumulator retains RAM buffer on failure and auto-flushes at volume delta`() = runTest {
        var shouldFail = true
        val flushed = mutableListOf<HourlyUsageDelta>()
        val acc = UsageAccumulator(
            flushIntervalMs = 60_000L,
            volumeThresholdBytes = 1_000L,
            onEnsureNetwork = { repo.ensureNetwork(it) },
            onFlushBuckets = {
                if (shouldFail) error("Simulated SQLite busy")
                flushed.addAll(it)
            },
            onLoadLifetimeBytes = { 0L to 0L },
        )
        val net = NetworkIdentity("net_acc", interfaceName = "wlan0", transportType = NetworkTransportType.WIFI, isHotspot = false, confidence = HotspotConfidence.UNMETERED, score = 0)
        acc.setActiveNetwork(net)
        acc.record(TrafficTick("wlan0", 600L, 600L, 600.0, 600.0, false, 1_700_000_000_000L))
        // Threshold 1200 >= 1000 triggered flush which threw; buffer must remain in RAM!
        assertEquals(600L to 600L, acc.uncommittedTotalFor("net_acc"))
        assertTrue(flushed.isEmpty())

        shouldFail = false
        acc.flush(FlushTrigger.MANUAL)
        assertEquals(0L to 0L, acc.uncommittedTotalFor("net_acc"))
        assertEquals(1, flushed.size)
        assertEquals(1200L, flushed[0].bytesIn + flushed[0].bytesOut)
    }

    @Test
    fun `DatabaseIntegrityGuard quarantines corrupt sqlite file`() {
        val tempDir = File.createTempFile("nm_test", "").apply { delete(); mkdirs() }
        val dbFile = File(tempDir, "UsageStore.sqlite")
        dbFile.writeText("NOT A VALID SQLITE DATABASE HEADER")
        val quarantined = DatabaseIntegrityGuard.quarantineIfCorrupt(dbFile, 999L)
        assertTrue(quarantined)
        assertFalse(dbFile.exists())
        assertTrue(File(tempDir, "UsageStore.sqlite.corrupt.999").exists())
        tempDir.deleteRecursively()
    }

    @Test
    fun `UsageAccumulator serializes concurrent flushes without double-counting and CsvExporter neutralizes formulas`() = runTest {
        assertEquals("'=SUM(A1)", CsvExporter.escape("=SUM(A1)"))
        assertEquals("\"'=cmd,x\"", CsvExporter.escape("=cmd,x"))

        val flushedTotals = mutableListOf<Long>()
        val acc = UsageAccumulator(
            flushIntervalMs = 60_000L,
            volumeThresholdBytes = 10_000_000L,
            onEnsureNetwork = { repo.ensureNetwork(it) },
            onFlushBuckets = { buckets ->
                delay(50)
                flushedTotals += buckets.sumOf { it.bytesIn + it.bytesOut }
            },
            onLoadLifetimeBytes = { 0L to 0L },
        )
        val net = NetworkIdentity("net_conc", interfaceName = "wlan0", transportType = NetworkTransportType.WIFI, isHotspot = false, confidence = HotspotConfidence.UNMETERED, score = 0)
        acc.setActiveNetwork(net)
        acc.record(TrafficTick("wlan0", 5000L, 1000L, 5000.0, 1000.0, false, 1_700_000_000_000L))

        val j1 = async { acc.flush(FlushTrigger.TIMER) }
        val j2 = async { acc.flush(FlushTrigger.MANUAL) }
        j1.await()
        j2.await()

        assertEquals(6000L, flushedTotals.sum())
        assertEquals(0L to 0L, acc.uncommittedTotalFor("net_conc"))
    }
}
