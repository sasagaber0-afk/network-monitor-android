package com.myapps.networkmonitor

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.companion.VodafoneCompanionSyncClient
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.database.UsageStoreDatabase
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneCompanionConfig
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import com.myapps.networkmonitor.service.DashboardUiState
import com.myapps.networkmonitor.service.MonitorRuntimeHub
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppIntegrationTests {
    @Test
    fun `BuildConfig and UpdaterConfig expose valid repo and signing certificate pin`() {
        assertEquals("com.myapps.networkmonitor", BuildConfig.APPLICATION_ID)
        assertEquals("sasagaber0-afk/network-monitor-android", BuildConfig.GITHUB_REPO)
        assertEquals(64, BuildConfig.EXPECTED_SIGNING_CERT_SHA256.length)

        val updaterCfg = AppConfigModule.provideUpdaterConfig()
        assertEquals(BuildConfig.GITHUB_REPO, updaterCfg.githubRepo)
        assertEquals(BuildConfig.EXPECTED_SIGNING_CERT_SHA256, updaterCfg.expectedSigningCertSha256)
        assertTrue(updaterCfg.resolvedManifestUrl.endsWith("/releases/latest/download/version.json"))
    }

    @Test
    fun `MonitorRuntimeHub stores companion secrets in Vault while keeping SQLite redacted`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, UsageStoreDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val vault = InMemorySecretVault()
            val repo = NetworkDatabaseRepository(db, vault)
            val companion = VodafoneCompanionSyncClient(OkHttpClient(), vault)
            val hub = MonitorRuntimeHub(repo, vault, companion)

            val rawState = VodafoneAccountState(
                accountKey = "vodafone_egypt",
                syncEnabled = true,
                oauthSession = VodafoneOAuthSession(
                    accessToken = "jwt-access-123",
                    refreshToken = "jwt-refresh-456",
                ),
                companionConfig = VodafoneCompanionConfig(
                    telegramEnabled = true,
                    telegramBotToken = "bot-secret-xyz",
                    telegramChatId = "999999",
                    cloudflareEnabled = true,
                    cloudflareWorkerUrl = "https://worker.example.workers.dev",
                    cloudflareApiSecret = "cf-secret-999",
                ),
            )
            hub.persistVodafoneState(rawState)

            // Verify raw Room row has zero plaintext secrets
            val entity = db.vodafoneDao().getByKey("vodafone_egypt")
            assertNotNull(entity)
            assertFalse(entity!!.redactedStateJson.contains("jwt-refresh-456"))
            assertFalse(entity.redactedStateJson.contains("bot-secret-xyz"))
            assertFalse(entity.redactedStateJson.contains("cf-secret-999"))

            // Verify Tink vault stores both companion keys + hydrating reloads everything accurately
            assertEquals("bot-secret-xyz", vault.getSecret(TinkSecretVault.telegramBotTokenKey("vodafone_egypt")))
            assertEquals("cf-secret-999", vault.getSecret(TinkSecretVault.cloudflareSecretKey("vodafone_egypt")))

            hub.loadInitialPersistedState()
            val loaded = hub.uiState.value.vodafoneState
            assertEquals("jwt-refresh-456", loaded.oauthSession?.refreshToken)
            assertEquals("bot-secret-xyz", loaded.companionConfig.telegramBotToken)
            assertEquals("cf-secret-999", loaded.companionConfig.cloudflareApiSecret)
            assertEquals(DashboardUiState().liveApps, emptyList<Any>())

            // Cold-start QS Tile tap on a fresh MonitorRuntimeHub MUST NOT wipe persisted OAuth or Companion secrets!
            val coldHub = MonitorRuntimeHub(repo, vault, companion)
            coldHub.setGatewayModeAndNotify(com.myapps.networkmonitor.core.model.VodafoneGatewayMode.KILL_SWITCH)
            val afterColdToggle = repo.loadVodafoneState("vodafone_egypt")
            assertNotNull(afterColdToggle)
            assertEquals(
                com.myapps.networkmonitor.core.model.VodafoneGatewayMode.KILL_SWITCH,
                afterColdToggle!!.gatewayConfig.mode,
            )
            assertEquals("jwt-refresh-456", afterColdToggle.oauthSession?.refreshToken)
            assertEquals("bot-secret-xyz", afterColdToggle.companionConfig.telegramBotToken)
            assertEquals("cf-secret-999", afterColdToggle.companionConfig.cloudflareApiSecret)

            // Clearing Telegram/Cloudflare secrets must delete them from Vault so they do not resurrect
            coldHub.persistVodafoneState(
                afterColdToggle.copy(
                    companionConfig = afterColdToggle.companionConfig.copy(
                        telegramBotToken = "",
                        cloudflareApiSecret = "",
                    ),
                )
            )
            assertEquals(null, vault.getSecret(TinkSecretVault.telegramBotTokenKey("vodafone_egypt")))
            assertEquals(null, vault.getSecret(TinkSecretVault.cloudflareSecretKey("vodafone_egypt")))
        } finally {
            db.close()
        }
    }
}
