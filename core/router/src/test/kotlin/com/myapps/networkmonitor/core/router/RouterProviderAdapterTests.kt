package com.myapps.networkmonitor.core.router

import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import com.myapps.networkmonitor.core.network.UdpDnsResolver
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

class RouterProviderAdapterTests {

    @Test
    fun `RouterProviderRegistry detects Huawei HiLink, generic HTML gateway, unsupported or public IP, and disconnected`() = runTest {
        val huaweiServer = MockWebServer()
        huaweiServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/webserver/SesTokInfo" ->
                    MockResponse().setBody("<response><SesInfo>s=1</SesInfo><TokInfo>t=1</TokInfo></response>")
                "/api/monitoring/status" ->
                    MockResponse().setBody("<response><ConnectionStatus>901</ConnectionStatus><SignalIcon>4</SignalIcon><maxsignal>5</maxsignal><CurrentNetworkTypeEx>1011</CurrentNetworkTypeEx></response>")
                "/api/device/basic_information" ->
                    MockResponse().setBody("<response><devicename>B535-933</devicename><spreadname_en>Huawei 4G Router</spreadname_en></response>")
                "/api/monitoring/traffic-statistics" ->
                    MockResponse().setBody("<response><TotalDownload>1000</TotalDownload><TotalUpload>200</TotalUpload></response>")
                "/api/monitoring/month_statistics" ->
                    MockResponse().setBody("<response><CurrentMonthDownload>1000</CurrentMonthDownload><CurrentMonthUpload>200</CurrentMonthUpload></response>")
                else -> MockResponse().setBody("<response></response>")
            }
        }
        val genericServer = MockWebServer()
        genericServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Server", "TP-LINK HTTPD/1.0")
                .setBody("<html><head><title>TP-Link Archer AX50</title></head><body>Login</body></html>"),
        )

        huaweiServer.start()
        genericServer.start()
        try {
            val httpFactory = DirectHttpClientFactory()
            val hiLinkClient = HuaweiHiLinkClient(httpFactory, UdpDnsResolver(), InMemorySecretVault())
            hiLinkClient.registerTestBaseUrl("192.168.8.1", huaweiServer.url("/").toString())

            val genericAdapter = GenericGatewayRouterAdapter(httpFactory)
            genericAdapter.registerTestBaseUrl("192.168.0.1", genericServer.url("/").toString())

            val registry = RouterProviderRegistry(
                huaweiAdapter = HuaweiHiLinkRouterAdapter(hiLinkClient),
                genericAdapter = genericAdapter,
            )

            // 1. Disconnected
            val disconnected = registry.fetchRouterInfo(gatewayIp = null)
            assertEquals(RouterSupportState.DISCONNECTED, disconnected.supportState)
            assertFalse(disconnected.isHuaweiHiLink)
            assertTrue(disconnected.capabilities.isEmpty())

            // 2. Huawei HiLink gateway
            val huawei = registry.fetchRouterInfo(gatewayIp = "192.168.8.1")
            assertEquals(RouterSupportState.SUPPORTED_HILINK, huawei.supportState)
            assertTrue(huawei.isHuaweiHiLink)
            assertEquals("Huawei", huawei.vendorName)
            assertEquals("Huawei 4G Router", huawei.modelName)
            assertTrue(huawei.hasCapability(RouterCapability.DEVICE_BLOCK))
            assertTrue(huawei.hasCapability(RouterCapability.DNS_FILTER))

            // 3. Generic TP-Link router falls back gracefully without HiLink capabilities
            val tplink = registry.fetchRouterInfo(gatewayIp = "192.168.0.1")
            assertEquals(RouterSupportState.LIMITED_GENERIC_GATEWAY, tplink.supportState)
            assertFalse(tplink.isHuaweiHiLink)
            assertEquals("TP-Link", tplink.vendorName)
            assertEquals("TP-Link Archer AX50", tplink.modelName)
            assertTrue(tplink.capabilities.isEmpty())

            // 4. Non-private IP is rejected safely as unsupported
            val publicIp = registry.fetchRouterInfo(gatewayIp = "8.8.8.8")
            assertEquals(RouterSupportState.UNSUPPORTED_GATEWAY, publicIp.supportState)
            assertFalse(publicIp.isHuaweiHiLink)
        } finally {
            huaweiServer.shutdown()
            genericServer.shutdown()
        }
    }
}
