package com.myapps.networkmonitor

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import android.os.Process
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.database.NetworkEntity
import com.myapps.networkmonitor.core.database.VodafoneAccountStateEntity
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.HotspotConfidence
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.service.NetworkMonitorService
import com.myapps.networkmonitor.ui.ALL_APP_ROUTES
import com.myapps.networkmonitor.ui.MainViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupResilienceTests {

    @Test
    fun `Scenario 2 - Normal cold start boots real Application, MainActivity, and NetworkMonitorService`() {
        val app = ApplicationProvider.getApplicationContext<NetworkMonitorApplication>()
        assertTrue(app.workManagerConfiguration.workerFactory is HiltWorkerFactory)

        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = activityController.get()
        assertFalse(activity.isFinishing)
        assertFalse(activity.isDestroyed)
        assertTrue(activity.runtimeHub.isUiForeground)

        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        val service = serviceController.get()
        assertSame(activity.runtimeHub, service.runtimeHub)
        assertTrue(service.runtimeHub.uiState.value.isServiceRunning)

        serviceController.destroy()
        activityController.pause().stop().destroy()
    }

    @Test
    fun `Scenario 3 - Cold start with missing credentials hydrates defaults without crashing`() = runTest {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = activityController.get()
        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        try {
            val hub = activity.runtimeHub
            hub.loadInitialPersistedState()
            val state = hub.uiState.value
            assertEquals(VodafoneAccountState(), state.vodafoneState)
            assertFalse(state.routerHasSavedPassword)
            assertTrue(state.knownNetworks.isEmpty())
            assertTrue(state.appRules.isEmpty())
        } finally {
            serviceController.destroy()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 4 - Corrupted or expired credentials degrade safely without wiping other user tables`() = runTest {
        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        val service = serviceController.get()
        try {
            val repo = service.repository
            repo.db.networkDao().upsertPreservingOverrides(
                NetworkEntity(
                    id = "net_kept",
                    interfaceName = "wlan0",
                    transportType = "wifi",
                    firstSeen = 1_700_000_000L,
                    lastSeen = 1_700_000_000L,
                )
            )
            repo.saveAppRule(AppRuleRecord(appId = "com.example.kept", displayName = "Kept App", quotaBytes = 10_000L))

            // Inject corrupt Vodafone JSON directly into SQLite
            repo.db.vodafoneDao().upsert(
                VodafoneAccountStateEntity(
                    accountKey = "vodafone_egypt",
                    redactedStateJson = "{NOT_VALID_JSON",
                    updatedAt = 1_700_000_001L,
                )
            )

            service.runtimeHub.loadInitialPersistedState()
            val afterCorrupt = service.runtimeHub.uiState.value
            assertEquals(VodafoneAccountState(), afterCorrupt.vodafoneState)
            assertEquals(1, afterCorrupt.knownNetworks.size)
            assertEquals("net_kept", afterCorrupt.knownNetworks.first().id)
            assertEquals(1, afterCorrupt.appRules.size)

            // Save state with an already-expired OAuth expiry timestamp and verify cold hydration still works
            repo.saveVodafoneState(
                VodafoneAccountState(
                    syncEnabled = true,
                    oauthSession = VodafoneOAuthSession(expiresAtEpochSec = 1_000L),
                ),
                1_700_000_002L,
            )
            service.runtimeHub.loadInitialPersistedState()
            val afterExpired = service.runtimeHub.uiState.value
            assertTrue(afterExpired.vodafoneState.syncEnabled)
            assertEquals(1_000L, afterExpired.vodafoneState.oauthSession?.expiresAtEpochSec)
        } finally {
            serviceController.destroy()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun `Scenario 5 - Offline first launch handles null activeNetwork without throwing`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        assertNotNull(cm)
        Shadows.shadowOf(cm!!).clearAllNetworks()
        Shadows.shadowOf(cm).setActiveNetworkInfo(null)

        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        try {
            val service = serviceController.get()
            assertNull(service.routeResolver.resolveCurrentRoute())
            assertNull(service.networkIdentifier.identifyCurrentNetwork())
            assertNull(service.trafficMonitor.sample(null))
            assertFalse(activityController.get().isFinishing)
        } finally {
            serviceController.destroy()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 6 - Denied runtime and usage permissions still allow main UI and service startup`() = runTest {
        val app = ApplicationProvider.getApplicationContext<NetworkMonitorApplication>()
        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        val appOps = app.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        assertNotNull(appOps)
        Shadows.shadowOf(appOps!!).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            app.packageName,
            AppOpsManager.MODE_IGNORED,
        )

        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        try {
            val service = serviceController.get()
            assertFalse(service.perAppMonitor.hasUsageStatsPermission())
            val apps = service.perAppMonitor.sampleLiveApps(
                isCellular = false,
                pausedPackages = emptySet(),
                rulePackages = emptySet(),
            )
            assertTrue(apps.isEmpty())
            assertFalse(activityController.get().isFinishing)
        } finally {
            serviceController.destroy()
            activityController.pause().stop().destroy()
        }
    }

    private fun idleUntilCompleted(vararg jobs: Job, timeoutMs: Long = 5_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (jobs.any { it.isActive } && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue("Expected ViewModel jobs to finish cleanly", jobs.all { it.isCompleted })
    }

    @Test
    fun `Scenario 8 - Unconfigured optional integrations degrade safely during ViewModel initialization and calls`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = activityController.get()
        try {
            val vm = ViewModelProvider(activity)[MainViewModel::class.java]
            val initial = vm.uiState.value
            assertFalse(initial.vodafoneSyncInProgress)
            assertNull(initial.routerSnapshot)
            assertFalse(initial.vpnSnapshot.isRunning)

            idleUntilCompleted(
                vm.refreshRouterDetails(),
                vm.syncVodafoneNow(),
                vm.testTelegramNotification(),
                vm.pushToCloudflare(includeBundle = false),
            )

            val after = vm.uiState.value
            assertFalse(after.vodafoneSyncInProgress)
            assertNull(after.routerSnapshot)
            assertFalse(after.statusBannerMessage.isNullOrBlank())
            assertFalse(activity.isFinishing)
        } finally {
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 9 - Release ProGuard rules keep models, Room, Hilt workers, Tink, and WebView bridges`() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val proguardFile = listOf(
            File(cwd, "proguard-rules.pro"),
            File(cwd, "app/proguard-rules.pro"),
        ).firstOrNull { it.exists() }

        assertNotNull("proguard-rules.pro must exist", proguardFile)
        val text = proguardFile!!.readText()
        assertTrue(text.contains("com.myapps.networkmonitor.core.model.**"))
        assertTrue(text.contains("@android.webkit.JavascriptInterface"))
        assertTrue(text.contains("@androidx.room.Entity"))
        assertTrue(text.contains("@androidx.room.Dao"))
        assertTrue(text.contains("com.myapps.networkmonitor.core.analytics.DatabasePruneWorker"))
        assertTrue(text.contains("com.myapps.networkmonitor.core.updater.UpdateCheckWorker"))
        assertTrue(text.contains("kotlinx.serialization"))
        assertTrue(text.contains("com.google.crypto.tink.**"))
        assertTrue(text.contains("SourceFile,LineNumberTable"))
    }

    @Test
    fun `Scenario 10 - Repeated MainActivity and NetworkMonitorService termination and relaunch succeeds`() {
        repeat(3) {
            val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
                .create()
                .startCommand(0, 0)
            val activity = activityController.get()
            assertFalse(activity.isFinishing)
            assertTrue(serviceController.get().runtimeHub.uiState.value.isServiceRunning)

            serviceController.destroy()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 11 - WebView portal route is declared inside NavHost and Analytics export works via FileProvider`() {
        assertTrue("isp_web_login" in ALL_APP_ROUTES)

        val cwd = File(System.getProperty("user.dir") ?: ".")
        val navAppFile = listOf(
            File(cwd, "src/main/java/com/myapps/networkmonitor/ui/NetworkMonitorApp.kt"),
            File(cwd, "app/src/main/java/com/myapps/networkmonitor/ui/NetworkMonitorApp.kt"),
        ).firstOrNull { it.exists() }
        assertNotNull("NetworkMonitorApp.kt must exist", navAppFile)
        val navSource = navAppFile!!.readText()
        assertTrue(
            "Routes.ISP_WEB_LOGIN must be declared as a composable destination inside NavHost",
            navSource.contains("composable(Routes.ISP_WEB_LOGIN)"),
        )

        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = activityController.get()
        try {
            val vm = ViewModelProvider(activity)[MainViewModel::class.java]
            idleUntilCompleted(vm.refreshKnownNetworksAndAnalytics())

            val intents = mutableListOf<Intent>()
            idleUntilCompleted(
                vm.exportCsvAndShare { intents += it },
                vm.exportSqliteAndShare { intents += it },
            )
            assertEquals(2, intents.size)
            assertTrue(intents.all { it.action == Intent.ACTION_CHOOSER })
            val exportsDir = File(activity.filesDir, "exports")
            val exportedFiles = exportsDir.listFiles()?.toList().orEmpty()
            assertTrue(exportedFiles.any { it.extension == "csv" && it.length() > 0L })
            assertTrue(exportedFiles.any { it.extension == "db" && it.length() > 0L })
        } finally {
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 12 - Hotspot override updates active UI state and custom blocked domains strip whitespace`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val serviceController = Robolectric.buildService(NetworkMonitorService::class.java)
            .create()
            .startCommand(0, 0)
        val activity = activityController.get()
        val svc = serviceController.get()
        var serviceDestroyed = false
        try {
            // Wait for initial service tick to settle, then stop service loop before injecting mock network seed
            // so Robolectric's disconnected ConnectivityManager does not overwrite manual test seed.
            val deadline = System.currentTimeMillis() + 3_000L
            while (svc.runtimeHub.uiState.value.speedHistory.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
            }
            serviceController.destroy()
            serviceDestroyed = true

            val seed = NetworkIdentity(
                fingerprintId = "test-fp-wlan0",
                interfaceName = "wlan0",
                transportType = NetworkTransportType.WIFI,
                ssid = "HomeWiFi",
                isHotspot = false,
                confidence = HotspotConfidence.UNMETERED,
                score = 0,
            )
            runBlocking { svc.repository.ensureNetwork(seed) }
            svc.runtimeHub.updateState { it.copy(activeNetwork = seed) }

            val vm = ViewModelProvider(activity)[MainViewModel::class.java]
            idleUntilCompleted(vm.setHotspotOverride("test-fp-wlan0", true))
            val overriddenHotspot = vm.uiState.value.activeNetwork
            assertNotNull(overriddenHotspot)
            assertTrue(overriddenHotspot!!.isHotspot)
            assertEquals(true, overriddenHotspot.userOverrideHotspot)
            assertEquals(HotspotConfidence.USER_OVERRIDDEN, overriddenHotspot.confidence)
            assertEquals(true, runBlocking { svc.repository.db.networkDao().getById("test-fp-wlan0")?.userOverrideHotspot })

            idleUntilCompleted(vm.setHotspotOverride("test-fp-wlan0", false))
            val overriddenFixed = vm.uiState.value.activeNetwork
            assertNotNull(overriddenFixed)
            assertFalse(overriddenFixed!!.isHotspot)
            assertEquals(false, overriddenFixed.userOverrideHotspot)

            idleUntilCompleted(vm.addCustomBlockedDomain("  qa-test. example. "))
            assertEquals(listOf("qa-test.example"), vm.uiState.value.vodafoneState.gatewayConfig.customBlockedDomains)

            idleUntilCompleted(vm.removeCustomBlockedDomain("qa-test.example"))
            assertTrue(vm.uiState.value.vodafoneState.gatewayConfig.customBlockedDomains.isEmpty())
        } finally {
            if (!serviceDestroyed) serviceController.destroy()
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun `Scenario 13 - Setup route, consistent network naming, and theme or quota controls work`() = runBlocking {
        assertTrue("setup route must be registered", "setup" in ALL_APP_ROUTES)
        assertTrue("user_guide route must be registered", "user_guide" in ALL_APP_ROUTES)

        val liveIdentity = NetworkIdentity(
            fingerprintId = "net_sasa_gaber",
            gatewayIp = "192.168.1.1",
            interfaceName = "wlan0",
            transportType = NetworkTransportType.WIFI,
            ssid = "Sasa gaber",
            displayName = "Sasa gaber",
            isHotspot = false,
            confidence = HotspotConfidence.UNMETERED,
            score = 0,
        )
        val storedResolved = NetworkDisplayNameResolver.resolveForStored(
            userFriendlyName = null,
            ssid = "Sasa gaber",
            transportWireValue = NetworkTransportType.WIFI.wireValue,
            isHotspot = false,
        )
        assertEquals("Sasa gaber", liveIdentity.resolvedDisplayName())
        assertEquals(liveIdentity.resolvedDisplayName(), storedResolved)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val vm = ViewModelProvider(controller.get())[MainViewModel::class.java]
            idleUntilCompleted(vm.setColorPalette("emerald"))
            idleUntilCompleted(vm.setAmoledBlack(true))
            idleUntilCompleted(vm.setThemeMode("dark"))
            assertEquals("emerald", vm.uiState.value.preferences.colorPalette)
            assertTrue(vm.uiState.value.preferences.amoledBlack)
            assertEquals("dark", vm.uiState.value.preferences.themeMode)

            vm.setGlobalSpeedLimit(256_000L)
            assertEquals(256_000L, vm.uiState.value.vpnSnapshot.globalSpeedLimitBps)
            vm.setGlobalSpeedLimit(null)
            assertNull(vm.uiState.value.vpnSnapshot.globalSpeedLimitBps)

            idleUntilCompleted(
                vm.setAppQuota(
                    packageName = "com.example.stream",
                    displayName = "Stream App",
                    quotaMb = 500L,
                    quotaPeriod = "monthly",
                ),
            )
            val savedRule = vm.uiState.value.appRules.firstOrNull { it.appId == "com.example.stream" }
            assertNotNull(savedRule)
            assertEquals("monthly", savedRule!!.quotaPeriod)
            assertEquals(500L * 1_048_576L, savedRule.quotaBytes)

            idleUntilCompleted(vm.setAppQuota("com.example.stream", "Stream App", quotaMb = null))
            val clearedRule = vm.uiState.value.appRules.firstOrNull { it.appId == "com.example.stream" }
            assertNotNull(clearedRule)
            assertNull(clearedRule!!.quotaBytes)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
