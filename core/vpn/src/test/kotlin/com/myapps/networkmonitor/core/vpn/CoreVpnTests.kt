package com.myapps.networkmonitor.core.vpn

import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket

class CoreVpnTests {
    @Test
    fun `PacketInspector parses IPv4 UDP DNS query and IPv6 header chain cleanly`() {
        // Construct minimal 20-byte IPv4 header + 8-byte UDP header + DNS query for updates.apple.com
        val dnsPayload = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x11, 0x22, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            write(7); write("updates".toByteArray())
            write(5); write("apple".toByteArray())
            write(3); write("com".toByteArray())
            write(0)
            write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        }.toByteArray()

        val totalLen = 20 + 8 + dnsPayload.size
        val pkt = ByteArray(totalLen).apply {
            this[0] = 0x45 // v4, IHL=5
            this[2] = ((totalLen ushr 8) and 0xFF).toByte()
            this[3] = (totalLen and 0xFF).toByte()
            this[9] = 17 // UDP
            // src 10.88.0.2 -> dst 8.8.8.8
            this[12] = 10; this[13] = 88; this[14] = 0; this[15] = 2
            this[16] = 8; this[17] = 8; this[18] = 8; this[19] = 8
            // src port 51000, dst port 53
            this[20] = (51000 ushr 8).toByte(); this[21] = (51000 and 0xFF).toByte()
            this[22] = 0; this[23] = 53
            System.arraycopy(dnsPayload, 0, this, 28, dnsPayload.size)
        }

        val parsed = PacketInspector.parseIpPacket(pkt)
        assertNotNull(parsed)
        assertEquals(4, parsed!!.ipVersion)
        assertEquals(53, parsed.dstPort)
        assertEquals("updates.apple.com", PacketInspector.extractDnsQueryDomain(pkt, parsed.payloadOffset, parsed.payloadLength))

        // Minimal 40-byte IPv6 TCP packet to port 443 with TLS ClientHello SNI "api.tiktok.com"
        val sniHost = "api.tiktok.com".toByteArray(Charsets.US_ASCII)
        val sniExtLen = 5 + sniHost.size
        val extsTotalLen = 4 + sniExtLen
        val chLen = 2 + 32 + 1 + 2 + 1 + 2 + extsTotalLen
        val tlsPayload = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x16, 0x03, 0x01, ((chLen + 4) ushr 8).toByte(), ((chLen + 4) and 0xFF).toByte()))
            write(byteArrayOf(0x01, 0x00, (chLen ushr 8).toByte(), (chLen and 0xFF).toByte()))
            write(byteArrayOf(0x03, 0x03)) // TLS 1.2
            write(ByteArray(32)) // random
            write(0) // session id len = 0
            write(byteArrayOf(0x00, 0x00)) // cipher suites len = 0
            write(0) // compression len = 0
            write(byteArrayOf((extsTotalLen ushr 8).toByte(), (extsTotalLen and 0xFF).toByte()))
            write(byteArrayOf(0x00, 0x00, (sniExtLen ushr 8).toByte(), (sniExtLen and 0xFF).toByte()))
            write(byteArrayOf(((sniHost.size + 3) ushr 8).toByte(), ((sniHost.size + 3) and 0xFF).toByte()))
            write(0) // host_name
            write(byteArrayOf((sniHost.size ushr 8).toByte(), (sniHost.size and 0xFF).toByte()))
            write(sniHost)
        }.toByteArray()

        val v6Len = 20 + tlsPayload.size
        val pkt6 = ByteArray(40 + v6Len).apply {
            this[0] = 0x60 // v6
            this[4] = (v6Len ushr 8).toByte(); this[5] = (v6Len and 0xFF).toByte()
            this[6] = 6 // TCP
            this[40] = 0x30; this[41] = 0x00 // src port
            this[42] = 0x01; this[43] = 0xBB.toByte() // dst port 443
            this[52] = 0x50 // data offset = 20 bytes
            System.arraycopy(tlsPayload, 0, this, 60, tlsPayload.size)
        }
        val parsed6 = PacketInspector.parseIpPacket(pkt6)
        assertNotNull(parsed6)
        assertEquals(6, parsed6!!.ipVersion)
        assertEquals(443, parsed6.dstPort)
        assertEquals("api.tiktok.com", PacketInspector.extractTlsSniHostname(pkt6, parsed6.payloadOffset, parsed6.payloadLength))
    }

    @Test
    fun `VodafoneGuardPolicyEngine enforces whitelist in killswitch, blocks DataSaver telemetry, and shapes per-app rates`() {
        assertTrue(VodafoneGuardPolicyEngine.evaluateHostPolicy("web.vodafone.com.eg", VodafoneGatewayMode.KILL_SWITCH, listOf("vodafone.com.eg")).allowed)
        assertTrue(VodafoneGuardPolicyEngine.evaluateHostPolicy("api.telegram.org", VodafoneGatewayMode.KILL_SWITCH, emptyList()).allowed)
        assertFalse(VodafoneGuardPolicyEngine.evaluateHostPolicy("youtube.com", VodafoneGatewayMode.KILL_SWITCH, emptyList()).allowed)
        assertFalse(VodafoneGuardPolicyEngine.evaluateHostPolicy("swcdn.apple.com", VodafoneGatewayMode.DATA_SAVER, emptyList()).allowed)
        assertFalse(VodafoneGuardPolicyEngine.evaluateHostPolicy("sub.blocked.org", VodafoneGatewayMode.MONITOR, listOf("blocked.org")).allowed)

        val shaper = TokenBucketShaper()
        val rules = mapOf("com.heavy.app" to AppRuleRecord(appId = "com.heavy.app", displayName = "Heavy App", downloadLimitBps = 20_000L))
        // Exceeding burst of max(20k * 1.5 = 30k, 16384) = 30k across packets drops packet 3 at same timestamp
        val d1 = VodafoneGuardPolicyEngine.evaluatePacketPolicy(1001, "com.heavy.app", rules, VodafoneGatewayMode.MONITOR, "cdn.heavy.app", 443, emptyList(), 20_000, shaper, nowNs = 1_000_000L)
        assertTrue(d1.allowed)
        val d2 = VodafoneGuardPolicyEngine.evaluatePacketPolicy(1001, "com.heavy.app", rules, VodafoneGatewayMode.MONITOR, "cdn.heavy.app", 443, emptyList(), 20_000, shaper, nowNs = 1_000_000L)
        assertFalse(d2.allowed)
        assertTrue(d2.reason.startsWith("throttled"))

        // After 1.5s elapsed, tokens refill to allow again
        val d3 = VodafoneGuardPolicyEngine.evaluatePacketPolicy(1001, "com.heavy.app", rules, VodafoneGatewayMode.MONITOR, "cdn.heavy.app", 443, emptyList(), 15_000, shaper, nowNs = 1_501_000_000L)
        assertTrue(d3.allowed)
    }

    @Test
    fun `LocalHttpProxyServer rejects blocked CONNECT targets with HTTP 403 and supports clean restart`() {
        val srv = LocalHttpProxyServer(policyProvider = { VodafoneGatewayMode.KILL_SWITCH to emptyList() })
        val port = srv.start(port = 0, listenOnLan = false)
        try {
            Socket("127.0.0.1", port).use { sock ->
                sock.getOutputStream().write("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n\r\n".toByteArray())
                sock.getOutputStream().flush()
                val firstLine = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                assertTrue(firstLine.contains("403 Forbidden"))
            }
            // Loopback target must also be blocked in KILL_SWITCH
            assertFalse(VodafoneGuardPolicyEngine.evaluateHostPolicy("127.0.0.1", VodafoneGatewayMode.KILL_SWITCH, emptyList()).allowed)
        } finally {
            srv.stop()
        }
        // Verify restartability on the same instance after stop()
        val port2 = srv.start(port = 0, listenOnLan = false)
        try {
            Socket("127.0.0.1", port2).use { sock ->
                sock.getOutputStream().write("CONNECT blocked.org:443 HTTP/1.1\r\nHost: blocked.org:443\r\n\r\n".toByteArray())
                sock.getOutputStream().flush()
                val firstLine = BufferedReader(InputStreamReader(sock.getInputStream())).readLine()
                assertTrue(firstLine.contains("403 Forbidden"))
            }
        } finally {
            srv.stop()
        }
    }

    @Test
    fun `PacketInspector synthesizes valid RFC 1035 NXDOMAIN IPv4 UDP reply and walks IPv6 Hop-by-Hop extension header`() {
        val dnsQuery = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            write(3); write("ads".toByteArray())
            write(7); write("example".toByteArray())
            write(3); write("com".toByteArray())
            write(0)
            write(byteArrayOf(0x00, 0x01, 0x00, 0x01))
        }.toByteArray()

        val nx = PacketInspector.buildDnsNxDomainResponse(dnsQuery, 0, dnsQuery.size)
        assertNotNull(nx)
        assertEquals(0xAB.toByte(), nx!![0])
        assertEquals(0xCD.toByte(), nx[1])
        assertEquals(0x81.toByte(), nx[2]) // QR=1, RD=1
        assertEquals(0x83.toByte(), nx[3]) // RA=1, RCODE=3 (NXDOMAIN)

        val pkt = PacketInspector.buildIpv4UdpPacket(
            srcIp = byteArrayOf(10, 88, 0, 1),
            dstIp = byteArrayOf(10, 88, 0, 2),
            srcPort = 53,
            dstPort = 54321,
            udpPayload = nx,
        )
        val parsed = PacketInspector.parseIpPacket(pkt)
        assertNotNull(parsed)
        assertEquals(4, parsed!!.ipVersion)
        assertEquals(53, parsed.srcPort)
        assertEquals(54321, parsed.dstPort)
        assertEquals("10.88.0.1", parsed.srcAddress.hostAddress)
        assertEquals("10.88.0.2", parsed.dstAddress.hostAddress)
        // Recomputing RFC 791 checksum across header including stored checksum must complement to 0
        var sum = 0
        for (i in 0 until 20 step 2) {
            sum += ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
        }
        while ((sum ushr 16) != 0) sum = (sum and 0xFFFF) + (sum ushr 16)
        assertEquals(0xFFFF, sum)

        // IPv6 with 8-byte Hop-by-Hop extension header (NextHeader=0 -> UDP=17)
        val extLen = 8
        val udpPayload = ByteArray(4)
        val v6Ext = ByteArray(40 + extLen + 8 + udpPayload.size).apply {
            this[0] = 0x60
            val pLen = extLen + 8 + udpPayload.size
            this[4] = (pLen ushr 8).toByte(); this[5] = (pLen and 0xFF).toByte()
            this[6] = 0 // Hop-by-Hop extension header
            this[40] = 17 // Next Header inside extension = UDP
            this[41] = 0 // Ext header length = (0+1)*8 = 8 bytes
            this[48] = 0x10; this[49] = 0x00 // srcPort 4096
            this[50] = 0x00; this[51] = 0x35 // dstPort 53
        }
        val parsedExt = PacketInspector.parseIpPacket(v6Ext)
        assertNotNull(parsedExt)
        assertEquals(6, parsedExt!!.ipVersion)
        assertEquals(ParsedIpPacket.PROTO_UDP, parsedExt.protocol)
        assertEquals(53, parsedExt.dstPort)
    }
}
