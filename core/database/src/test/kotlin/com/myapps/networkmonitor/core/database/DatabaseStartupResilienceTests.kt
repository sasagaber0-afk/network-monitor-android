package com.myapps.networkmonitor.core.database

import android.content.Context
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
class DatabaseStartupResilienceTests {

    private fun newStrictPragmaProxy(
        queriedPragmas: MutableList<String>,
        execSqlStatements: MutableList<String>,
        foreignKeysFlag: MutableList<Boolean>,
        failOnQueryPragma: String? = null,
    ): SupportSQLiteDatabase {
        return Proxy.newProxyInstance(
            SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setForeignKeyConstraintsEnabled" -> {
                    foreignKeysFlag += (args?.firstOrNull() as? Boolean == true)
                    null
                }
                "execSQL" -> {
                    val sql = args?.firstOrNull() as? String ?: ""
                    execSqlStatements += sql
                    if (sql.trimStart().startsWith("PRAGMA", ignoreCase = true)) {
                        throw SQLiteException(
                            "unknown error (code 0 SQLITE_OK): " +
                                "Queries can be performed using SQLiteDatabase query or rawQuery methods only.",
                        )
                    }
                    null
                }
                "query" -> {
                    val sql = when (val first = args?.firstOrNull()) {
                        is String -> first
                        else -> ""
                    }
                    queriedPragmas += sql
                    if (failOnQueryPragma != null && sql == failOnQueryPragma) {
                        throw SQLiteException("Simulated PRAGMA refusal for $sql")
                    }
                    MatrixCursor(arrayOf("result")).apply { addRow(arrayOf("ok")) }
                }
                "isOpen" -> true
                "inTransaction" -> false
                else -> null
            }
        } as SupportSQLiteDatabase
    }

    @Test
    fun `Scenario 1 - DatabaseOpenPragmas avoids execSQL PRAGMA crash and uses query on open`() {
        val queried = mutableListOf<String>()
        val execSqls = mutableListOf<String>()
        val fkEnabled = mutableListOf<Boolean>()
        val strictDb = newStrictPragmaProxy(queried, execSqls, fkEnabled)

        DatabaseOpenPragmas.configureOnOpen(strictDb)

        assertEquals(listOf(true), fkEnabled)
        assertTrue("execSQL must never be invoked for PRAGMAs", execSqls.isEmpty())
        assertEquals(
            listOf(
                DatabaseOpenPragmas.PRAGMA_SYNCHRONOUS,
                DatabaseOpenPragmas.PRAGMA_TEMP_STORE,
                DatabaseOpenPragmas.PRAGMA_WAL_AUTOCHECKPOINT,
            ),
            queried,
        )
    }

    @Test
    fun `Scenario 1 - Fresh install opens real UsageStoreDatabase via DatabaseModule cleanly`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(UsageStoreDatabase.DB_NAME)
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()

        val db = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val repo = NetworkDatabaseRepository(db, InMemorySecretVault())
            assertNull(repo.loadVodafoneState())
            assertTrue(repo.getAppRules().isEmpty())
            assertTrue(db.networkDao().getAll().isEmpty())
            assertTrue(db.isOpen)
        } finally {
            db.close()
        }
    }

    @Test
    fun `Scenario 7 - Corrupt SQLite file is quarantined non-destructively and PRAGMA errors do not crash`() = runTest {
        val queried = mutableListOf<String>()
        val execSqls = mutableListOf<String>()
        val fkEnabled = mutableListOf<Boolean>()
        val partialFailDb = newStrictPragmaProxy(
            queriedPragmas = queried,
            execSqlStatements = execSqls,
            foreignKeysFlag = fkEnabled,
            failOnQueryPragma = DatabaseOpenPragmas.PRAGMA_WAL_AUTOCHECKPOINT,
        )
        DatabaseOpenPragmas.configureOnOpen(partialFailDb)
        assertEquals(3, queried.size)

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(UsageStoreDatabase.DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.writeText("CORRUPT_HEADER_BYTES")
        File(dbFile.parentFile, "${dbFile.name}-wal").writeText("CORRUPT_WAL")
        File(dbFile.parentFile, "${dbFile.name}-shm").writeText("CORRUPT_SHM")

        val db = DatabaseModule.provideUsageStoreDatabase(ctx)
        try {
            val repo = NetworkDatabaseRepository(db, InMemorySecretVault())
            assertTrue(db.networkDao().getAll().isEmpty())
            val quarantinedFiles = dbFile.parentFile?.listFiles { f ->
                f.name.startsWith("${UsageStoreDatabase.DB_NAME}.corrupt.")
            }?.toList().orEmpty()
            assertFalse("Corrupt DB must be quarantined rather than silently deleted", quarantinedFiles.isEmpty())
            assertNull(repo.loadVodafoneState())
        } finally {
            db.close()
        }
    }

    @Test
    fun `Scenario 7 - Corrupted Preferences DataStore file recovers cleanly to default preferences`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dsDir = File(ctx.filesDir, "datastore").apply { mkdirs() }
        val prefsFile = File(dsDir, "network_monitor_prefs.preferences_pb")
        prefsFile.writeBytes(byteArrayOf(0x00, 0x7F, -1, 0x13, 0x37, 0x42))

        val store = PreferencesStore(ctx)
        val recovered = store.preferencesFlow.first()
        assertEquals(UserPreferences(), recovered)
    }

    @Test
    fun `Scenario 10 - Repeated open and close cycles preserve user networks, usage, and Vodafone state`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = ctx.getDatabasePath(UsageStoreDatabase.DB_NAME)
        dbFile.delete()
        File(dbFile.parentFile, "${dbFile.name}-wal").delete()
        File(dbFile.parentFile, "${dbFile.name}-shm").delete()
        val vault = InMemorySecretVault()
        val identity = NetworkIdentity(
            fingerprintId = "net_persist_1",
            gatewayMac = "aa:bb:cc:dd:ee:01",
            gatewayIp = "192.168.8.1",
            subnetCidr = "192.168.8.0/24",
            interfaceName = "wlan0",
            transportType = NetworkTransportType.WIFI,
            ssid = "HomeRouter",
            isHotspot = false,
            confidence = HotspotConfidence.UNMETERED,
            score = 0,
        )

        repeat(3) { cycle ->
            val db = DatabaseModule.provideUsageStoreDatabase(ctx)
            try {
                val repo = NetworkDatabaseRepository(db, vault)
                if (cycle == 0) {
                    repo.ensureNetwork(identity, 1_700_000_000L)
                    repo.flushHourlyBuckets(
                        listOf(HourlyUsageDelta("net_persist_1", 1_700_000_000L, 4096L, 2048L)),
                        1_700_000_010L,
                    )
                    repo.saveVodafoneState(
                        VodafoneAccountState(
                            syncEnabled = true,
                            metadata = TelecomAccountMetadata(remainingDataBytes = 12_345_678L),
                        ),
                        1_700_000_020L,
                    )
                } else {
                    val savedNets = repo.db.networkDao().getAll()
                    assertEquals(1, savedNets.size)
                    assertEquals("net_persist_1", savedNets.first().id)
                    val total = repo.db.usageHourlyDao().sumSince("net_persist_1", 0L)
                    assertEquals(4096L, total.totalIn)
                    assertEquals(2048L, total.totalOut)
                    val savedVf = repo.loadVodafoneState()
                    assertNotNull(savedVf)
                    assertEquals(12_345_678L, savedVf!!.metadata.remainingDataBytes)
                }
            } finally {
                db.close()
            }
        }
    }
}
