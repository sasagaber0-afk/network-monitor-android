package com.myapps.networkmonitor.core.monitoring

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.myapps.networkmonitor.core.model.InterfaceCounters
import com.myapps.networkmonitor.core.model.TrafficRateCalculator
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CoreMonitoringTests {
    @Test
    fun `UPnP XML parser extracts WANCommonInterfaceConfig control URL and HiLink monthly counters`() {
        val descXml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:Layer3Forwarding:1</serviceType>
                    <controlURL>/ctl/L3</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1</serviceType>
                    <controlURL>/ctl/CmnIfCfg</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val parsed = UPnPRouterTrafficProbe.parseDeviceDescriptionXml(descXml, "http://192.168.8.1:1900/igd.xml")
        assertEquals("http://192.168.8.1:1900/ctl/CmnIfCfg" to "urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1", parsed)

        val hiLinkXml = "<response><CurrentMonthDownload>1048576</CurrentMonthDownload><CurrentMonthUpload>262144</CurrentMonthUpload></response>"
        assertEquals(1_048_576L to 262_144L, UPnPRouterTrafficProbe.parseHiLinkTrafficXml(hiLinkXml))
        assertNull(UPnPRouterTrafficProbe.parseHiLinkTrafficXml("<response><Empty/></response>"))
    }

    @Test
    fun `Monotonic delta handles UInt32 rollover and reboot resets`() {
        assertEquals(0L, UPnPRouterTrafficProbe.computeMonotonicDelta(null, 500L))
        assertEquals(200L, UPnPRouterTrafficProbe.computeMonotonicDelta(1000L, 1200L))

        // Wraparound across 32-bit boundary (~4GB -> small positive)
        val rolledDelta = UPnPRouterTrafficProbe.computeMonotonicDelta(4_294_967_000L, 500L)
        assertEquals(796L, rolledDelta)

        // Reboot/reset well below wraparound zone
        assertEquals(150L, UPnPRouterTrafficProbe.computeMonotonicDelta(500_000L, 150L))
    }

    @Test
    fun `UPnP probeGateway reads SOAP counters and HiLink endpoint via MockWebServer`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val probe = UPnPRouterTrafficProbe(ctx)
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("<u:GetTotalBytesReceivedResponse><NewTotalBytesReceived>9000</NewTotalBytesReceived></u:GetTotalBytesReceivedResponse>"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("<u:GetTotalBytesSentResponse><NewTotalBytesSent>3000</NewTotalBytesSent></u:GetTotalBytesSentResponse>"))

            val soapCounters = probe.probeGateway(
                gatewayIp = "192.168.8.1",
                cachedControlUrl = server.url("/ctl/CmnIfCfg").toString(),
                cachedServiceType = "urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1",
            )
            assertNotNull(soapCounters)
            assertEquals(9000L, soapCounters!!.bytesReceived)
            assertEquals(3000L, soapCounters.bytesSent)

            server.enqueue(MockResponse().setResponseCode(200).setBody("<response><CurrentMonthDownload>777</CurrentMonthDownload><CurrentMonthUpload>111</CurrentMonthUpload></response>"))
            val hiLink = probe.probeGateway(
                gatewayIp = "192.168.8.1",
                cachedControlUrl = server.url("/api/monitoring/month_statistics").toString(),
                cachedServiceType = "HiLinkTrafficAPI",
            )
            assertNotNull(hiLink)
            assertTrue(hiLink!!.isMonthlyCounter)
            assertEquals(777L, hiLink.bytesReceived)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `TrafficRateCalculator baseline handles interface switches safely`() {
        val calc = TrafficRateCalculator()
        val first = calc.sample(InterfaceCounters("wlan0", 1000L, 500L, timestampNanos = 1_000_000_000L), 1000L)
        assertEquals(0L, first.bytesInDelta)
        val second = calc.sample(InterfaceCounters("wlan0", 3000L, 1500L, timestampNanos = 2_000_000_000L), 2000L)
        assertEquals(2000L, second.bytesInDelta)
        assertEquals(2000.0, second.bytesInPerSec, 0.1)

        // Switching interface to cellular rmnet0 must reset baseline with zero bogus spike
        val switched = calc.sample(InterfaceCounters("rmnet0", 900_000L, 400_000L, timestampNanos = 3_000_000_000L), 3000L)
        assertEquals("rmnet0", switched.interfaceName)
        assertEquals(0L, switched.bytesInDelta)
        assertEquals(0L, switched.bytesOutDelta)
        val nextOnCellular = calc.sample(InterfaceCounters("rmnet0", 905_000L, 401_000L, timestampNanos = 4_000_000_000L), 4000L)
        assertEquals(5000L, nextOnCellular.bytesInDelta)
        assertEquals(1000L, nextOnCellular.bytesOutDelta)
    }
}
