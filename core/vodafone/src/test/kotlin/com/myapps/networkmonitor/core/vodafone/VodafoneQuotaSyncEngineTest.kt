package com.myapps.networkmonitor.core.vodafone

import com.myapps.networkmonitor.core.model.TelecomCapturedRequest
import com.myapps.networkmonitor.core.model.VodafoneAccountState
import com.myapps.networkmonitor.core.model.VodafoneOAuthSession
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class VodafoneQuotaSyncEngineTest {
    @Test
    fun `shell tokenizer, cURL parser, splitter, and MSISDN normalizer handle Chrome Copy-as-cURL accurately`() {
        val multi = """
            curl 'https://web.vodafone.com.eg/services/dxl/usageManagement/v2/usageConsumptionReport?msisdn=01012345678' \
              -H 'Authorization: Bearer tok1' \
              -H $'Cookie: a=1;\nb=2'
            curl https://example.com/quota -X POST --json '{"test":true}'
        """.trimIndent()
        val blocks = VodafoneShellAndCurl.splitMultipleCurlCommands(multi)
        assertEquals(2, blocks.size)

        val first = VodafoneShellAndCurl.parseCurlOrUrl(blocks[0])
        assertEquals("GET", first.method)
        assertEquals("Bearer tok1", first.headers["Authorization"])
        assertEquals("a=1;\nb=2", first.headers["Cookie"])

        val second = VodafoneShellAndCurl.parseCurlOrUrl(blocks[1])
        assertEquals("POST", second.method)
        assertEquals("application/json", second.headers["Content-Type"])

        assertEquals("01012345678", VodafoneShellAndCurl.normalizeValidMsisdn("1012345678"))
        assertEquals("01012345678", VodafoneShellAndCurl.normalizeValidMsisdn("201012345678"))
        assertNull(VodafoneShellAndCurl.normalizeValidMsisdn("01912345678"))

        assertTrue(VodafoneShellAndCurl.isValidVodafoneApiEndpoint("https://web.vodafone.com.eg/services/dxl/usageManagement/v2/usageConsumptionReport?msisdn=01012345678"))
        assertFalse(VodafoneShellAndCurl.isValidVodafoneApiEndpoint("https://web.vodafone.com.eg/assets/i18n/ar.json"))
        assertFalse(VodafoneShellAndCurl.isValidVodafoneApiEndpoint("http://web.vodafone.com.eg/services/dxl/usage"))
        assertFalse(VodafoneShellAndCurl.isValidVodafoneApiEndpoint("https://evilvodafone.com/services/dxl/usage"))
        assertFalse(VodafoneShellAndCurl.isValidVodafoneApiEndpoint("https://vodafone.com.eg.evil.org/services/dxl/usage"))
    }

    @Test
    fun `VodafoneParsers decodes Arabic numerals, DXL usageConsumption, BalanceDetails, and DOM text`() {
        assertEquals("24.5 جيجا", VodafoneParsers.normalizeArabicNumerals("٢٤٫٥ جيجا"))

        val usageJson = """
            {
              "@type": "usageConsumptionReport",
              "bucket": [
                {
                  "name": "Home Wireless 140GB",
                  "usageType": "data",
                  "remainingValue": {"amount": 42.5, "units": "GB"},
                  "initialValue": {"amount": 140.0, "units": "GB"},
                  "validFor": {"endDateTime": "1800000000000"}
                },
                {
                  "name": "دقائق فودافون",
                  "usageType": "voice",
                  "remainingValue": {"amount": 120, "units": "Min"},
                  "initialValue": {"amount": 300, "units": "Min"}
                },
                {
                  "name": "فليكسات كل الشبكات",
                  "usageType": "voice",
                  "remainingValue": {"amount": 450, "units": "Flex"},
                  "initialValue": {"amount": 1000, "units": "Flex"}
                }
              ]
            }
        """.trimIndent()
        val parsed = VodafoneParsers.extractTelecomMetadata(usageJson, nowEpochSec = 1799000000L)
        assertNotNull(parsed)
        assertEquals(42_500_000_000L, parsed!!.remainingDataBytes)
        assertEquals(140_000_000_000L, parsed.totalDataBytes)
        assertEquals(120.0, parsed.vfOnlyMinutesRemaining!!, 0.01)
        assertEquals(450.0, parsed.allNetMinutesRemaining!!, 0.01)

        val domText = "متبقي ٨٥.٢ جيجا من أصل ١٤٠ جيجا • الرصيد الحالي: ١٥٢.٧٥ ج.م • باقي ٢٥٠ فليكس من أصل ٥٠٠ • يتجدد خلال ١٢ يوم"
        val domParsed = VodafoneParsers.extractTelecomMetadataFromVisibleText(domText)
        assertNotNull(domParsed)
        assertEquals(85_200_000_000L, domParsed!!.remainingDataBytes)
        assertEquals(152.75, domParsed.balanceAmount!!, 0.01)
        assertEquals(250.0, domParsed.minutesRemaining!!, 0.01)
        assertEquals(12, domParsed.remainingDays)
    }

    @Test
    fun `HAR importer ranks website OAuth client above mini-apps and deduplicates DXL endpoints`() {
        val fakeJwtPayload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"exp":1899999999,"preferred_username":"01099887766"}""".toByteArray())
        val fakeJwt = "hdr.$fakeJwtPayload.sig"
        val har = """
            {
              "log": {
                "entries": [
                  {
                    "startedDateTime": "2026-12-01T10:00:00Z",
                    "request": {
                      "method": "POST",
                      "url": "https://web.vodafone.com.eg/auth/realms/vf-realm/protocol/openid-connect/token",
                      "headers": [],
                      "postData": {"text": "client_id=mini-apps&grant_type=refresh_token"}
                    },
                    "response": {
                      "status": 200,
                      "content": {"text": "{\"access_token\":\"$fakeJwt\",\"refresh_token\":\"mini-ref\"}"}
                    }
                  },
                  {
                    "startedDateTime": "2026-12-01T10:01:00Z",
                    "request": {
                      "method": "POST",
                      "url": "https://web.vodafone.com.eg/auth/realms/vf-realm/protocol/openid-connect/token",
                      "headers": [],
                      "postData": {"text": "client_id=website&grant_type=password"}
                    },
                    "response": {
                      "status": 200,
                      "content": {"text": "{\"access_token\":\"$fakeJwt\",\"refresh_token\":\"site-ref\"}"}
                    }
                  },
                  {
                    "startedDateTime": "2026-12-01T10:02:00Z",
                    "request": {
                      "method": "GET",
                      "url": "https://web.vodafone.com.eg/services/dxl/balanceManagement/v2/BalanceDetails?msisdn=01099887766",
                      "headers": [{"name": "Cookie", "value": "vf_sess=xyz"}]
                    },
                    "response": {
                      "status": 200,
                      "content": {"text": "{\"balanceDetails\":[{\"balanceType\":\"Main\",\"amount\":{\"amount\":99.5,\"units\":\"ج.م\"}}]}"}
                    }
                  }
                ]
              }
            }
        """.trimIndent()
        val res = VodafoneParsers.importVodafoneHar(har.toByteArray())
        assertEquals("website", res.oauthSession?.clientId)
        assertEquals("site-ref", res.oauthSession?.refreshToken)
        assertEquals("01099887766", res.msisdn)
        assertEquals(1, res.importedEndpointCount)
        assertEquals(99.5, res.parsedMetadata.balanceAmount!!, 0.01)
    }

    @Test
    fun `VodafoneQuotaSyncEngine refreshes expired token on 401 and parses retry response`() = runTest {
        val server = MockWebServer()
        var refCount = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                return when {
                    path.startsWith("/token") -> {
                        refCount++
                        MockResponse().setBody("""{"access_token":"fresh-access-tok","refresh_token":"fresh-ref-tok"}""")
                    }
                    path.startsWith("/services/dxl/usage") -> {
                        val auth = request.getHeader("Authorization")
                        if (auth != "Bearer fresh-access-tok") {
                            MockResponse().setResponseCode(401)
                        } else {
                            MockResponse().setBody("""{"@type":"usageConsumptionReport","bucket":[{"name":"Data","usageType":"data","remainingValue":{"amount":12.0,"units":"GB"},"initialValue":{"amount":50.0,"units":"GB"}}]}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val engine = VodafoneQuotaSyncEngine(DirectHttpClientFactory().buildDirectInternetClient()).apply {
                allowLoopbackForTests = true
            }
            // Spoofed domain must NEVER receive OAuth Bearer token or Cookies
            val spoofReq = engine.buildVodafoneRequest(
                "curl 'https://evilvodafone.com/services/dxl/usage'",
                VodafoneOAuthSession(accessToken = "secret-bearer", cookiesHeader = "sid=1", msisdn = "01012345678"),
            )
            assertNull(spoofReq.header("Authorization"))
            assertNull(spoofReq.header("Cookie"))
            assertNull(spoofReq.header("msisdn"))
            val state = VodafoneAccountState(
                oauthSession = VodafoneOAuthSession(
                    tokenEndpoint = server.url("/token").toString(),
                    clientId = "website",
                    accessToken = "stale-tok",
                    refreshToken = "old-ref",
                ),
                metadata = com.myapps.networkmonitor.core.model.TelecomAccountMetadata(
                    capturedRequests = listOf(
                        TelecomCapturedRequest("usage", "curl '${server.url("/services/dxl/usage")}'", 1_700_000_000L)
                    )
                ),
            )
            val outcome = engine.syncVodafoneAccount(state, nowEpochSec = 1_700_000_100L)
            assertEquals(1, refCount)
            assertEquals(1, outcome.succeededRequestCount)
            assertEquals(0, outcome.authFailureCount)
            assertEquals("fresh-access-tok", outcome.updatedOAuthSession?.accessToken)
            assertEquals(12_000_000_000L, outcome.metadata.remainingDataBytes)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `AndroidIspWebBridge parses captured fetch JSON payload cleanly`() {
        val captured = mutableListOf<CapturedWebEvent>()
        val bridge = AndroidIspWebBridge { captured += it }
        bridge.postMessage(
            """{"kind":"api","url":"https://web.vodafone.com.eg/services/dxl/pim/product","method":"GET","headers":{"Authorization":"Bearer x"},"responseText":"{}"}"""
        )
        assertEquals(1, captured.size)
        assertEquals("api", captured.first().kind)
        assertTrue(IspWebCaptureScript.CAPTURE_JS.contains("AndroidIspBridge.postMessage"))
    }
}
