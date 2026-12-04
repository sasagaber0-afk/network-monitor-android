package com.myapps.networkmonitor.core.network

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket

class CoreNetworkTests {
    @Test
    fun `DNS query encoder and compressed response parser handle A and AAAA records`() {
        val query = UdpDnsResolver.encodeDnsQuery("dns.google", UdpDnsResolver.QTYPE_A, txId = 0x1234)
        assertEquals(0x12, query[0].toInt() and 0xFF)
        assertEquals(0x34, query[1].toInt() and 0xFF)
        assertEquals(1, ((query[4].toInt() and 0xFF) shl 8) or (query[5].toInt() and 0xFF))

        // Build synthetic DNS response with pointer compression (0xC0 0x0C) and A record 8.8.8.8
        val resp = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x12, 0x34, 0x81.toByte(), 0x80.toByte())) // ID + QR=1, NOERROR
            write(byteArrayOf(0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00)) // 1 Q, 1 AN
            write(byteArrayOf(3, 'd'.code.toByte(), 'n'.code.toByte(), 's'.code.toByte(), 6))
            write("google".toByteArray(Charsets.US_ASCII))
            write(byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x01)) // QTYPE=A, QCLASS=IN
            write(byteArrayOf(0xC0.toByte(), 0x0C)) // Pointer to offset 12
            write(byteArrayOf(0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 60)) // TYPE=A, IN, TTL=60
            write(byteArrayOf(0x00, 0x04, 8, 8, 8, 8)) // RDLENGTH=4, 8.8.8.8
        }.toByteArray()

        assertEquals(listOf("8.8.8.8"), UdpDnsResolver.parseDnsResponseIps(resp))

        // Non-zero RCODE (NXDOMAIN = 3) returns empty
        val nxResp = resp.copyOf().apply { this[3] = ((this[3].toInt() and 0xF0) or 3).toByte() }
        assertTrue(UdpDnsResolver.parseDnsResponseIps(nxResp).isEmpty())
    }

    @Test
    fun `DNS domain normalizer and block-IP safety guard protect LAN and CleanBrowsing IPs`() {
        assertEquals("doh.opendns.com", UdpDnsResolver.normalizeDomain("https://DOH.OpenDNS.com/dns-query"))
        assertNull(UdpDnsResolver.normalizeDomain("not a host"))

        assertFalse(UdpDnsResolver.isSafeToBlockIp("192.168.8.1"))
        assertFalse(UdpDnsResolver.isSafeToBlockIp("10.0.0.1"))
        assertFalse(UdpDnsResolver.isSafeToBlockIp("127.0.0.1"))
        assertFalse(UdpDnsResolver.isSafeToBlockIp("::1"))
        assertFalse(UdpDnsResolver.isSafeToBlockIp("185.228.168.168")) // CleanBrowsing Family
        assertFalse(UdpDnsResolver.isSafeToBlockIp("185.228.169.9"))
        assertTrue(UdpDnsResolver.isSafeToBlockIp("1.1.1.1"))
        assertTrue(UdpDnsResolver.isSafeToBlockIp("104.16.249.249"))
    }

    @Test
    fun `TCP connect RTT measures loopback socket and rejects blank hosts`() = runTest {
        val factory = DirectHttpClientFactory()
        val engine = NetworkDiagnosticsEngine(factory.buildDirectInternetClient())

        assertNull(engine.measureTcpConnectRtt("", 443))

        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val rtt = engine.measureTcpConnectRtt("127.0.0.1", server.localPort, timeoutMs = 1000)
            assertNotNull(rtt)
            assertTrue(rtt!! >= 0.0)
        }
    }

    @Test
    fun `Public IP lookup and speed test work against MockWebServer`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"success":true,"ip":"197.55.12.34","city":"Cairo","country":"Egypt","connection":{"isp":"Vodafone Egypt","org":"VF-EG"}}"""
                )
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(65_536) { 0x41 }))
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))

            val engine = NetworkDiagnosticsEngine(DirectHttpClientFactory().buildDirectInternetClient())
            val info = engine.fetchPublicIpInfo(server.url("/ip").toString())
            assertNotNull(info)
            assertEquals("197.55.12.34", info!!.ip)
            assertEquals("Vodafone Egypt", info.isp)
            assertEquals("Cairo", info.city)

            val phases = mutableListOf<String>()
            val speed = engine.runSpeedTest(
                downUrl = server.url("/down").toString(),
                upUrl = server.url("/up").toString(),
            ) { phases += it.phase }

            assertNull(speed.error)
            assertEquals("Completed", speed.phase)
            assertTrue((speed.downloadBps ?: 0.0) > 0.0)
            assertTrue((speed.uploadBps ?: 0.0) > 0.0)
            assertTrue(phases.isNotEmpty())
        } finally {
            server.shutdown()
        }
    }
}
