package com.myapps.networkmonitor.core.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UserSpaceTunnelRelayTests {

    @Test
    fun `bucket allows initial burst then reports debt wait`() {
        val b = BandwidthBucket(100_000L)
        val t0 = 1_000_000_000L
        assertEquals(0L, b.takeWaitMs(1_000, t0))
        val wait = b.takeWaitMs(1_000_000, t0)
        assertTrue("expected ~9.6s debt, got $wait", wait in 9_000L..10_500L)
    }

    @Test
    fun `bucket wait is capped at thirty seconds`() {
        val b = BandwidthBucket(1_024L)
        assertEquals(30_000L, b.takeWaitMs(10_000_000, 1L))
    }

    @Test
    fun `udp datagrams are dropped when bucket is empty`() {
        val b = BandwidthBucket(10_000L)
        val now = 5_000_000_000L
        assertTrue(b.tryTake(3_000, now))
        assertFalse(b.tryTake(3_000, now))
        assertFalse(b.hasRoom(3_000, now))
    }

    @Test
    fun `dual udp gate requires room in both buckets`() {
        val app = BandwidthBucket(1_024L)
        val global = BandwidthBucket(1_000_000L)
        assertTrue(tryDualUdp(app, global, 100))
        assertFalse(tryDualUdp(app, global, 100_000))
        assertTrue(tryDualUdp(null, global, 100))
        assertTrue(tryDualUdp(null, null, 100))
    }

    @Test
    fun `packet field helpers round trip`() {
        val b = ByteArray(8)
        Ipv4PacketCodec.p16(b, 0, 0xABCD)
        Ipv4PacketCodec.p32(b, 2, 0x01020304)
        assertEquals(0xABCD, Ipv4PacketCodec.u16(b, 0))
        assertEquals(0x01020304, Ipv4PacketCodec.i32(b, 2))
    }

    private fun checksumIsValid(b: ByteArray, off: Int, len: Int, init: Long): Boolean {
        var s = init
        var i = off
        while (i + 1 < off + len) {
            s += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < off + len) s += (b[i].toInt() and 0xFF) shl 8
        while ((s shr 16) != 0L) s = (s and 0xFFFF) + (s shr 16)
        return (s and 0xFFFF) == 0xFFFFL
    }

    @Test
    fun `ipv4 header and tcp checksums verify`() {
        val src = 0x0A000002
        val dst = 0x5DB8D822
        val pkt = Ipv4PacketCodec.tcp(src, dst, 40000, 443, 1, 0, 2, 65535, null, 1400)
        assertTrue(checksumIsValid(pkt, 0, 20, 0L))
        val tcpLen = pkt.size - 20
        val pseudo = ((src ushr 16) and 0xFFFF).toLong() + (src and 0xFFFF) + ((dst ushr 16) and 0xFFFF) + (dst and 0xFFFF) + 6 + tcpLen
        assertTrue(checksumIsValid(pkt, 20, tcpLen, pseudo))
    }

    @Test
    fun `udp checksums verify for odd and even lengths`() {
        val src = 0x0A000002
        val dst = 0x08080808
        for (len in listOf(0, 1, 4, 5, 100)) {
            val data = ByteArray(len) { (it * 7).toByte() }
            val pkt = Ipv4PacketCodec.udp(src, dst, 5555, 53, data, 0, len)
            assertEquals(28 + len, pkt.size)
            val udpLen = 8 + len
            val pseudo = ((src ushr 16) and 0xFFFF).toLong() + (src and 0xFFFF) + ((dst ushr 16) and 0xFFFF) + (dst and 0xFFFF) + 17 + udpLen
            assertTrue("len=$len", checksumIsValid(pkt, 20, udpLen, pseudo))
        }
    }

    private fun dnsQuery(type: Int, name: List<String> = listOf("example", "com")): ByteArray {
        val out = ArrayList<Byte>()
        listOf(0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0).forEach { out.add(it.toByte()) }
        for (label in name) {
            out.add(label.length.toByte())
            label.forEach { out.add(it.code.toByte()) }
        }
        out.add(0)
        out.add((type shr 8).toByte())
        out.add(type.toByte())
        out.add(0)
        out.add(1)
        return out.toByteArray()
    }

    @Test
    fun `aaaa query gets an empty no error reply`() {
        val q = dnsQuery(28)
        val r = Ipv4PacketCodec.buildEmptyAaaaDnsReply(q, 0, q.size)
        assertNotNull(r)
        assertEquals(0x12, r!![0].toInt() and 0xFF)
        assertTrue((r[2].toInt() and 0x80) != 0)
        assertEquals(0, r[3].toInt() and 0x0F)
        for (i in 6..11) assertEquals(0, r[i].toInt())
    }

    @Test
    fun `a query is not answered locally`() {
        val q = dnsQuery(1)
        assertNull(Ipv4PacketCodec.buildEmptyAaaaDnsReply(q, 0, q.size))
    }

    @Test
    fun `app tunnel limit models block versus slow`() {
        val block = AppTunnelLimit(blockAll = true, slowBps = null)
        val slow = AppTunnelLimit(blockAll = false, slowBps = 64_000L)
        assertEquals(0L, block.effectiveBps)
        assertEquals(64_000L, slow.effectiveBps)
        assertTrue(slow.isSlowOnly)
        assertNotNull(slow.down)
        assertNull(block.down)
    }
}
