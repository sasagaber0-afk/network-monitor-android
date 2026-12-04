package com.myapps.networkmonitor.core.companion

import com.myapps.networkmonitor.core.model.TelecomAccountMetadata
import com.myapps.networkmonitor.core.model.TelecomCapturedRequest
import com.myapps.networkmonitor.core.model.TelecomMetricBucket
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionSyncTests {
    @Test
    fun `Telegram message formatting escapes HTML and poll validates allowed chat ID`() = runTest {
        val state = VodafoneAccountState(
            lastSyncAtEpochSec = 1_700_000_000L,
            metadata = TelecomAccountMetadata(
                msisdn = "010<script>123</script>",
                planName = "Flex & <Pro>",
                balanceAmount = 85.25,
                balanceCurrency = "EGP",
                remainingDataBytes = 4_500_000_000L,
                vfOnlyMinutesRemaining = 40.0,
                allNetMinutesRemaining = 210.0,
                gifts = listOf(TelecomMetricBucket("g1", "<b>Bonus</b>", remainingValue = 500.0, unitLabel = "MB")),
            ),
        )
        val html = VodafoneCompanionSyncClient.formatTelegramStatusMessage(state, effectiveDataBytes = 4_000_000_000L)
        assertFalse(html.contains("<script>"))
        assertTrue(html.contains("&lt;script&gt;"))
        assertTrue(html.contains("Flex &amp; &lt;Pro&gt;"))
        assertTrue(html.contains("4.00 GB"))

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path ?: ""
                return when {
                    p.contains("/sendMessage") -> {
                        val b = request.body.readUtf8()
                        assertTrue(b.contains("vf_refresh"))
                        MockResponse().setBody("""{"ok":true,"result":{"message_id":1}}""")
                    }
                    p.contains("/getUpdates") -> {
                        MockResponse().setBody(
                            """{"ok":true,"result":[{"update_id":100,"message":{"chat":{"id":99999},"text":"/vf"}},{"update_id":101,"message":{"chat":{"id":12345},"text":"/status"}},{"update_id":102,"callback_query":{"id":"cb1","from":{"id":12345},"data":"vf_refresh"}}]}"""
                        )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = VodafoneCompanionSyncClient(DirectHttpClientFactory().buildDirectInternetClient(), InMemorySecretVault())
            client.overrideTelegramBaseUrlForTests(server.url("/").toString())

            client.sendTelegramMessage("123:ABC", "12345", html, includeRefreshButton = true)
            val poll = client.pollTelegramCommands("123:ABC", allowedChatId = "12345", offset = 0)
            assertEquals(103, poll.nextUpdateId)
            // Update 100 from unauthorized chat 99999 MUST be dropped!
            assertEquals(2, poll.commands.size)
            assertEquals(VodafoneTelegramCommand.STATUS, poll.commands[0].command)
            assertEquals(VodafoneTelegramCommand.REFRESH, poll.commands[1].command)
            assertEquals("cb1", poll.commands[1].callbackQueryId)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `Cloudflare Worker sync pushes redacted or bundled state and fetches policy cleanly`() = runTest {
        val capturedBodies = mutableListOf<Pair<String, String>>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val auth = request.getHeader("Authorization")
                if (auth != "Bearer top-secret") return MockResponse().setResponseCode(401)
                val body = request.body.readUtf8()
                capturedBodies += (path to body)
                return when {
                    path.endsWith("/sync") -> MockResponse().setBody("""{"ok":true}""")
                    path.endsWith("/status") -> MockResponse().setBody("""{"ok":true,"status":{"balanceAmount":64.5,"balanceCurrency":"EGP","remainingDataBytes":2000000000,"lastSyncAt":"2026-12-01T10:00:00Z"}}""")
                    path.endsWith("/guard-policy") -> MockResponse().setBody("""{"policy":{"mode":"killswitch","autoKillSwitch":true,"cutoffMB":25,"dataSaverEnabled":true,"customBlockedDomains":["tiktok.com"]},"effectiveKillSwitchActive":true,"stats":{"totalQueries":50,"totalBlocked":5}}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = VodafoneCompanionSyncClient(DirectHttpClientFactory().buildDirectInternetClient(), InMemorySecretVault())
            val state = VodafoneAccountState(
                oauthSession = VodafoneOAuthSession(accessToken = "acc", refreshToken = "secret-ref-tok"),
                metadata = TelecomAccountMetadata(
                    msisdn = "01012345678",
                    balanceAmount = 64.5,
                    capturedRequests = listOf(TelecomCapturedRequest("usage", "curl 'https://web.vodafone.com.eg/services/dxl/usage'", 1_700_000_000L)),
                ),
            )
            val baseUrl = server.url("/").toString()

            val redactedRes = client.pushToCloudflareWorker(baseUrl, "top-secret", state, 1_500_000_000L, includeSyncBundle = false)
            assertTrue(redactedRes.ok)
            assertFalse(capturedBodies.last().second.contains("secret-ref-tok"))
            assertTrue(capturedBodies.last().second.contains("android-app"))

            val fullRes = client.pushToCloudflareWorker(baseUrl, "top-secret", state, 1_500_000_000L, includeSyncBundle = true)
            assertTrue(fullRes.ok)
            assertTrue(capturedBodies.last().second.contains("secret-ref-tok"))

            val (fetchedMeta, syncAt) = client.fetchFromCloudflareWorker(baseUrl, "top-secret", triggerRefresh = false)
            assertEquals(64.5, fetchedMeta.balanceAmount!!, 0.01)
            assertEquals(2_000_000_000L, fetchedMeta.remainingDataBytes)
            assertTrue((syncAt ?: 0L) > 0L)

            val policy = client.updateCloudflareGuardPolicy(
                baseUrl,
                "top-secret",
                mode = VodafoneGatewayMode.KILL_SWITCH.workerModeValue,
                customBlockedDomains = listOf("tiktok.com"),
            )
            assertEquals("killswitch", policy.mode)
            assertTrue(policy.effectiveKillSwitchActive)
        } finally {
            server.shutdown()
        }
    }
}
