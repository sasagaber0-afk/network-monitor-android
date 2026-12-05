package com.myapps.networkmonitor.core.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class TunnelStatsSnapshot(
    val dlBps: Long = 0L,
    val ulBps: Long = 0L,
    val tcpOpen: Int = 0,
    val udpOpen: Int = 0,
    val dlPayloadBytes: Long = 0L,
    val ulPayloadBytes: Long = 0L,
    val quicDrops: Long = 0L,
    val retransmits: Long = 0L,
)

object TunnelRuntimeStats {
    val dlPayload = AtomicLong(0L)
    val ulPayload = AtomicLong(0L)
    val quicDrops = AtomicLong(0L)
    val retransmits = AtomicLong(0L)

    @Volatile var dlBps: Long = 0L
    @Volatile var ulBps: Long = 0L
    @Volatile var tcpOpen: Int = 0
    @Volatile var udpOpen: Int = 0

    fun beginSession() {
        dlPayload.set(0L)
        ulPayload.set(0L)
        quicDrops.set(0L)
        retransmits.set(0L)
        dlBps = 0L
        ulBps = 0L
        tcpOpen = 0
        udpOpen = 0
    }

    fun endSession() {
        dlPayload.set(0L)
        ulPayload.set(0L)
        quicDrops.set(0L)
        retransmits.set(0L)
        dlBps = 0L
        ulBps = 0L
        tcpOpen = 0
        udpOpen = 0
    }

    fun snapshot(): TunnelStatsSnapshot = TunnelStatsSnapshot(
        dlBps = dlBps,
        ulBps = ulBps,
        tcpOpen = tcpOpen,
        udpOpen = udpOpen,
        dlPayloadBytes = dlPayload.get(),
        ulPayloadBytes = ulPayload.get(),
        quicDrops = quicDrops.get(),
        retransmits = retransmits.get(),
    )
}

class BandwidthBucket(initialBytesPerSec: Long) {
    @Volatile
    private var rateBytesPerSec: Double = initialBytesPerSec.coerceAtLeast(1024L).toDouble()
    private var tokens: Double = maxOf(rateBytesPerSec * 0.2, 4000.0)
    private var lastRefillNs: Long = System.nanoTime()

    fun setRateBps(bytesPerSec: Long) {
        rateBytesPerSec = bytesPerSec.coerceAtLeast(1024L).toDouble()
    }

    private fun refill(nowNs: Long) {
        val dtSec = ((nowNs - lastRefillNs).coerceAtLeast(0L)) / 1_000_000_000.0
        lastRefillNs = nowNs
        val cap = maxOf(rateBytesPerSec * 0.2, 4000.0)
        tokens = minOf(cap, tokens + dtSec * rateBytesPerSec)
    }

    fun takeWaitMs(bytes: Int, nowNs: Long = System.nanoTime()): Long = synchronized(this) {
        refill(nowNs)
        tokens -= bytes
        if (tokens < 0.0) {
            minOf(30_000.0, (-tokens / rateBytesPerSec) * 1000.0).toLong()
        } else {
            0L
        }
    }

    @Synchronized
    fun hasRoom(bytes: Int, nowNs: Long = System.nanoTime()): Boolean {
        refill(nowNs)
        return tokens >= bytes
    }

    @Synchronized
    fun tryTake(bytes: Int, nowNs: Long = System.nanoTime()): Boolean {
        refill(nowNs)
        return if (tokens >= bytes) {
            tokens -= bytes
            true
        } else {
            false
        }
    }
}

internal fun sleepQuietly(ms: Long) {
    if (ms <= 0L) return
    try {
        Thread.sleep(ms)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

internal fun dualThrottle(appBucket: BandwidthBucket?, globalBucket: BandwidthBucket?, bytes: Int) {
    val waitApp = appBucket?.takeWaitMs(bytes) ?: 0L
    val waitGlobal = globalBucket?.takeWaitMs(bytes) ?: 0L
    sleepQuietly(maxOf(waitApp, waitGlobal))
}

internal fun tryDualUdp(appBucket: BandwidthBucket?, globalBucket: BandwidthBucket?, bytes: Int): Boolean {
    if (appBucket != null && !appBucket.hasRoom(bytes)) return false
    if (globalBucket != null && !globalBucket.hasRoom(bytes)) return false
    val okApp = appBucket?.tryTake(bytes) ?: true
    val okGlobal = globalBucket?.tryTake(bytes) ?: true
    return okApp && okGlobal
}

internal object Ipv4PacketCodec {
    private val packetIds = AtomicInteger(1)

    fun u16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    fun i32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    fun p16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte()
        b[o + 1] = v.toByte()
    }

    fun p32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte()
        b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte()
        b[o + 3] = v.toByte()
    }

    fun ipBytes(ip: Int): ByteArray = byteArrayOf(
        (ip ushr 24).toByte(), (ip ushr 16).toByte(), (ip ushr 8).toByte(), ip.toByte()
    )

    private fun onesComplementChecksum(b: ByteArray, off: Int, len: Int, initSum: Long): Int {
        var sum = initSum
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    private fun pseudoHeaderSum(src: Int, dst: Int, proto: Int, len: Int): Long =
        ((src ushr 16) and 0xFFFF).toLong() + (src and 0xFFFF).toLong() +
            ((dst ushr 16) and 0xFFFF).toLong() + (dst and 0xFFFF).toLong() + proto + len

    private fun writeIpv4Header(b: ByteArray, total: Int, proto: Int, src: Int, dst: Int) {
        b[0] = 0x45
        b[1] = 0
        p16(b, 2, total)
        p16(b, 4, packetIds.getAndIncrement() and 0xFFFF)
        p16(b, 6, 0x4000)
        b[8] = 64
        b[9] = proto.toByte()
        p16(b, 10, 0)
        p32(b, 12, src)
        p32(b, 16, dst)
        p16(b, 10, onesComplementChecksum(b, 0, 20, 0L))
    }

    fun tcp(
        src: Int,
        dst: Int,
        sp: Int,
        dp: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        win: Int,
        data: ByteArray?,
        mss: Int,
    ): ByteArray {
        val optLen = if (mss > 0) 4 else 0
        val dataLen = data?.size ?: 0
        val tcpHeaderLen = 20 + optLen
        val total = 20 + tcpHeaderLen + dataLen
        val b = ByteArray(total)
        writeIpv4Header(b, total, 6, src, dst)
        val t = 20
        p16(b, t, sp)
        p16(b, t + 2, dp)
        p32(b, t + 4, seq)
        p32(b, t + 8, ack)
        b[t + 12] = ((tcpHeaderLen / 4) shl 4).toByte()
        b[t + 13] = flags.toByte()
        p16(b, t + 14, win.coerceIn(0, 65535))
        if (mss > 0) {
            b[t + 20] = 2
            b[t + 21] = 4
            p16(b, t + 22, mss)
        }
        if (dataLen > 0 && data != null) {
            System.arraycopy(data, 0, b, t + tcpHeaderLen, dataLen)
        }
        p16(b, t + 16, 0)
        p16(b, t + 16, onesComplementChecksum(b, t, tcpHeaderLen + dataLen, pseudoHeaderSum(src, dst, 6, tcpHeaderLen + dataLen)))
        return b
    }

    fun udp(src: Int, dst: Int, sp: Int, dp: Int, data: ByteArray, off: Int, len: Int): ByteArray {
        val total = 28 + len
        val b = ByteArray(total)
        writeIpv4Header(b, total, 17, src, dst)
        p16(b, 20, sp)
        p16(b, 22, dp)
        p16(b, 24, 8 + len)
        System.arraycopy(data, off, b, 28, len)
        p16(b, 26, 0)
        var csum = onesComplementChecksum(b, 20, 8 + len, pseudoHeaderSum(src, dst, 17, 8 + len))
        if (csum == 0) csum = 0xFFFF
        p16(b, 26, csum)
        return b
    }

    fun buildEmptyAaaaDnsReply(query: ByteArray, offset: Int, length: Int): ByteArray? {
        if (length < 17 || offset + length > query.size) return null
        if (u16(query, offset + 4) != 1) return null
        var qIdx = offset + 12
        val end = offset + length
        while (qIdx < end) {
            val labelLen = query[qIdx].toInt() and 0xFF
            if (labelLen == 0) break
            if ((labelLen and 0xC0) != 0) return null
            qIdx += labelLen + 1
        }
        if (qIdx + 5 > end) return null
        if (u16(query, qIdx + 1) != 28) return null
        val reply = query.copyOfRange(offset, qIdx + 5)
        reply[2] = (reply[2].toInt() or 0x80).toByte()
        reply[3] = 0x80.toByte()
        for (i in 6..11) reply[i] = 0
        return reply
    }
}

object UpstreamDnsDiscoverer {
    @Suppress("DEPRECATION")
    fun discoverIpv4Servers(context: Context): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            cm.allNetworks
                .asSequence()
                .filter { net ->
                    val caps = cm.getNetworkCapabilities(net)
                    caps != null &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
                .mapNotNull { cm.getLinkProperties(it) }
                .flatMap { it.dnsServers.asSequence() }
                .filterIsInstance<Inet4Address>()
                .forEach { dns -> if (out.none { it == dns }) out.add(dns) }
        }
        if (out.isEmpty()) {
            runCatching {
                out.add(InetAddress.getByName("1.1.1.1"))
                out.add(InetAddress.getByName("8.8.8.8"))
            }
        }
        return out.take(2)
    }
}

class AppTunnelLimit(val blockAll: Boolean, slowBps: Long?) {
    val isSlowOnly: Boolean = !blockAll && slowBps != null && slowBps > 0L
    val down: BandwidthBucket? = slowBps?.takeIf { !blockAll && it > 0L }?.let { BandwidthBucket(it) }
    val up: BandwidthBucket? = slowBps?.takeIf { !blockAll && it > 0L }?.let { BandwidthBucket(it) }
    val effectiveBps: Long = if (blockAll) 0L else (slowBps ?: Long.MAX_VALUE)
}

private const val F_FIN = 1
private const val F_SYN = 2
private const val F_RST = 4
private const val F_PSH = 8
private const val F_ACK = 16
private const val MY_MSS = 1400
private const val UP_BUF = 131072
private const val MAX_TCP_FLOWS = 256
private const val MAX_UDP_FLOWS = 128
private const val IDLE_TCP_MS = 1_800_000L
private const val INITIAL_RTO_MS = 300L
private val EMPTY_BYTES = ByteArray(0)

private class TcpSeg(val seq: Int, val data: ByteArray, val fin: Boolean) {
    val len: Int get() = data.size + (if (fin) 1 else 0)
}

private class TcpFlowState(
    val key: Long,
    val appIp: Int,
    val appPort: Int,
    val dstIp: Int,
    val dstPort: Int,
    val appIsn: Int,
) {
    val lock = ReentrantLock()
    val cond: Condition = lock.newCondition()
    @Volatile var state: Int = 0
    @Volatile var sock: Socket? = null
    var rcvNxt: Int = appIsn + 1
    var sndUna: Int = 0
    var sndNxt: Int = 0
    var appWnd: Int = 65535
    var mss: Int = 536
    val unacked = ArrayDeque<TcpSeg>()
    var finSent = false
    var finAcked = false
    var appFin = false
    var upBytes = 0
    var lastAdv = 65535
    @Volatile var lastActive = System.currentTimeMillis()
    @Volatile var lastProgress = lastActive
    var rto = INITIAL_RTO_MS
    var dupAcks = 0
    var closeAt = 0L
    val upQueue = LinkedBlockingQueue<ByteArray>()
    @Volatile var appLimit: AppTunnelLimit? = null
    @Volatile var ownerUid: Int = -1
}

private class UdpFlowState(
    val key: Long,
    val appIp: Int,
    val appPort: Int,
    val dstIp: Int,
    val dstPort: Int,
    val sock: DatagramSocket,
    @Volatile var appLimit: AppTunnelLimit?,
    @Volatile var ownerKnown: Boolean,
    @Volatile var ownerUid: Int = -1,
) {
    var ownerTries = 0
    @Volatile var lastActive = System.currentTimeMillis()
    val idleTimeoutMs = if (dstPort == 53) 3_000L else 60_000L
}

class UserSpaceTunnelRelay(
    private val vpn: VpnService,
    private val pfd: ParcelFileDescriptor,
    initialGlobalRateBps: Long?,
    private val perAppOnly: Boolean,
    private val uidLimitProvider: () -> Map<Int, AppTunnelLimit>,
    private val policyProvider: () -> Pair<VodafoneGatewayMode, List<String>>,
    private val onStatsPublished: (TunnelStatsSnapshot) -> Unit,
    private val onDomainTraffic: (domain: String, bytes: Long, blocked: Boolean) -> Unit,
    private val onUidTraffic: (uid: Int, rxBytes: Long, txBytes: Long) -> Unit = { _, _, _ -> },
) {
    @Volatile private var running = true
    @Volatile private var downGlobal: BandwidthBucket? = initialGlobalRateBps?.takeIf { it > 0L }?.let { BandwidthBucket(it) }
    @Volatile private var upGlobal: BandwidthBucket? = initialGlobalRateBps?.takeIf { it > 0L }?.let { BandwidthBucket(it) }

    private val cm: ConnectivityManager? = vpn.getSystemService(ConnectivityManager::class.java)
    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)
    private val writeLock = Any()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nm-flow").also { it.isDaemon = true } }
    private val housekeeper: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nm-sweep").also { it.isDaemon = true } }
    private val tcpFlows = ConcurrentHashMap<Long, TcpFlowState>()
    private val udpFlows = ConcurrentHashMap<Long, UdpFlowState>()
    private val rnd = Random()
    private var readerThread: Thread? = null

    private var lastStatsNs = System.nanoTime()
    private var lastDlCount = 0L
    private var lastUlCount = 0L

    fun updateGlobalRateBps(rateBps: Long?) {
        if (rateBps == null || rateBps <= 0L) {
            downGlobal = null
            upGlobal = null
            return
        }
        val d = downGlobal
        val u = upGlobal
        if (d == null || u == null) {
            downGlobal = BandwidthBucket(rateBps)
            upGlobal = BandwidthBucket(rateBps)
        } else {
            d.setRateBps(rateBps)
            u.setRateBps(rateBps)
        }
    }

    fun start() {
        TunnelRuntimeStats.beginSession()
        readerThread = Thread({ readLoop() }, "nm-tun").also {
            it.isDaemon = true
            it.start()
        }
        housekeeper.scheduleWithFixedDelay({ runCatching { sweepAndPublish() } }, 250, 250, TimeUnit.MILLISECONDS)
    }

    fun resetAllFlows() {
        for (c in tcpFlows.values.toList()) {
            runCatching { closeTcp(c, sendRst = true) }
        }
    }

    fun stop() {
        running = false
        TunnelRuntimeStats.endSession()
        runCatching { housekeeper.shutdownNow() }
        closeAllFlows()
        runCatching { pool.shutdownNow() }
        readerThread?.interrupt()
    }

    private fun exec(block: () -> Unit) {
        runCatching { pool.execute { runCatching(block) } }
    }

    private fun writeTunPacket(pkt: ByteArray) {
        if (!running) return
        runCatching {
            synchronized(writeLock) { output.write(pkt) }
        }
    }

    private fun readLoop() {
        val buf = ByteArray(32_768)
        runCatching {
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                if (n < 20) continue
                runCatching { dispatchIpv4(buf, n) }
            }
        }
    }

    private fun dispatchIpv4(b: ByteArray, n: Int) {
        if (((b[0].toInt() and 0xF0) shr 4) != 4) return
        val ihl = (b[0].toInt() and 0x0F) * 4
        if (ihl < 20 || n < ihl) return
        val total = minOf(n, Ipv4PacketCodec.u16(b, 2))
        if (total < ihl || (Ipv4PacketCodec.u16(b, 6) and 0x3FFF) != 0) return
        val proto = b[9].toInt() and 0xFF
        val src = Ipv4PacketCodec.i32(b, 12)
        val dst = Ipv4PacketCodec.i32(b, 16)
        when (proto) {
            6 -> onTcpPacket(b, ihl, total, src, dst)
            17 -> onUdpPacket(b, ihl, total, src, dst)
        }
    }

    private class OwnerResolution(val limit: AppTunnelLimit?, val known: Boolean, val uid: Int = -1)

    private fun resolveOwnerLimit(proto: Int, aIp: Int, aPort: Int, dIp: Int, dPort: Int, tries: Int): OwnerResolution {
        val limits = uidLimitProvider()
        val connMgr = cm ?: return OwnerResolution(if (limits.isEmpty()) null else fallbackStrictest(limits), limits.isEmpty(), -1)
        if (Build.VERSION.SDK_INT < 29) {
            return OwnerResolution(if (limits.isEmpty()) null else fallbackStrictest(limits), limits.isEmpty(), -1)
        }

        var uid = -1
        for (i in 0 until tries) {
            uid = queryUidApi29(connMgr, proto, aIp, aPort, dIp, dPort)
            if (uid >= 0 || i == tries - 1) break
            sleepQuietly(15)
        }
        val own = limits[uid]
        if (own != null) return OwnerResolution(own, true, uid)
        return OwnerResolution(if (limits.isEmpty()) null else fallbackStrictest(limits), uid >= 0, uid)
    }

    private fun fallbackStrictest(limits: Map<Int, AppTunnelLimit>): AppTunnelLimit? =
        if (perAppOnly) limits.values.minByOrNull { it.effectiveBps } else null

    private fun queryUidApi29(connMgr: ConnectivityManager, proto: Int, aIp: Int, aPort: Int, dIp: Int, dPort: Int): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return runCatching {
            val local = InetSocketAddress(InetAddress.getByAddress(Ipv4PacketCodec.ipBytes(aIp)), aPort)
            val remote = InetSocketAddress(InetAddress.getByAddress(Ipv4PacketCodec.ipBytes(dIp)), dPort)
            var u = connMgr.getConnectionOwnerUid(proto, local, remote)
            if (u < 0 && proto == 17) {
                u = connMgr.getConnectionOwnerUid(proto, local, InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0))
            }
            u
        }.getOrDefault(-1)
    }

    private fun advWin(c: TcpFlowState): Int {
        val w = (UP_BUF - c.upBytes).coerceIn(0, 65535)
        c.lastAdv = w
        return w
    }

    private fun sendAck(c: TcpFlowState) {
        writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, c.sndNxt, c.rcvNxt, F_ACK, advWin(c), null, 0))
    }

    private fun resend(c: TcpFlowState, s: TcpSeg) {
        TunnelRuntimeStats.retransmits.incrementAndGet()
        val fl = (if (s.fin) F_FIN else F_PSH) or F_ACK
        writeTunPacket(
            Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, s.seq, c.rcvNxt, fl, advWin(c), if (s.fin) null else s.data, 0)
        )
    }

    private fun onTcpPacket(b: ByteArray, ihl: Int, total: Int, src: Int, dst: Int) {
        if (total - ihl < 20) return
        val sp = Ipv4PacketCodec.u16(b, ihl)
        val dp = Ipv4PacketCodec.u16(b, ihl + 2)
        val seq = Ipv4PacketCodec.i32(b, ihl + 4)
        val ack = Ipv4PacketCodec.i32(b, ihl + 8)
        val doff = ((b[ihl + 12].toInt() and 0xF0) shr 4) * 4
        val fl = b[ihl + 13].toInt() and 0xFF
        val win = Ipv4PacketCodec.u16(b, ihl + 14)
        if (doff < 20 || ihl + doff > total) return
        val payloadOffset = ihl + doff
        val payloadLen = total - payloadOffset
        val key = (sp.toLong() shl 48) or (dp.toLong() shl 32) or (dst.toLong() and 0xFFFFFFFFL)
        val flow = tcpFlows[key]

        if ((fl and F_SYN) != 0 && (fl and F_ACK) == 0) {
            handleTcpSyn(b, ihl, doff, key, src, dst, sp, dp, seq, flow)
            return
        }
        if (flow == null) {
            sendResetForUnknownTcp(src, dst, sp, dp, seq, ack, fl, payloadLen)
            return
        }
        if ((fl and F_RST) != 0) {
            closeTcp(flow, sendRst = false)
            return
        }
        if (flow.state != 1) return
        processOpenTcpSegment(flow, b, payloadOffset, payloadLen, seq, ack, fl, win)
    }

    private fun handleTcpSyn(
        b: ByteArray,
        ihl: Int,
        doff: Int,
        key: Long,
        src: Int,
        dst: Int,
        sp: Int,
        dp: Int,
        seq: Int,
        existing: TcpFlowState?,
    ) {
        if (existing != null && existing.appIsn == seq) return
        if (existing != null) closeTcp(existing, sendRst = false)
        if (tcpFlows.size >= MAX_TCP_FLOWS) {
            writeTunPacket(Ipv4PacketCodec.tcp(dst, src, dp, sp, 0, seq + 1, F_RST or F_ACK, 0, null, 0))
            return
        }
        val nc = TcpFlowState(key, src, sp, dst, dp, seq)
        nc.mss = parseClientMss(b, ihl + 20, ihl + doff)
        tcpFlows[key] = nc
        exec { connectTcp(nc) }
    }

    private fun parseClientMss(b: ByteArray, start: Int, end: Int): Int {
        var o = start
        var mss = 536
        var keepReading = true
        while (keepReading && o < end) {
            val kind = b[o].toInt() and 0xFF
            when {
                kind == 0 -> keepReading = false
                kind == 1 -> o++
                o + 1 >= end -> keepReading = false
                else -> {
                    val len = b[o + 1].toInt() and 0xFF
                    if (len < 2) {
                        keepReading = false
                    } else {
                        if (kind == 2 && len == 4 && o + 3 < end) {
                            mss = minOf(MY_MSS, Ipv4PacketCodec.u16(b, o + 2)).coerceAtLeast(88)
                        }
                        o += len
                    }
                }
            }
        }
        return mss
    }

    private fun sendResetForUnknownTcp(src: Int, dst: Int, sp: Int, dp: Int, seq: Int, ack: Int, fl: Int, payloadLen: Int) {
        if ((fl and F_RST) != 0) return
        if ((fl and F_ACK) != 0) {
            writeTunPacket(Ipv4PacketCodec.tcp(dst, src, dp, sp, ack, 0, F_RST, 0, null, 0))
        } else {
            val add = payloadLen + (if ((fl and F_FIN) != 0) 1 else 0)
            writeTunPacket(Ipv4PacketCodec.tcp(dst, src, dp, sp, 0, seq + add, F_RST or F_ACK, 0, null, 0))
        }
    }

    private fun processOpenTcpSegment(
        c: TcpFlowState,
        b: ByteArray,
        po: Int,
        pl: Int,
        seq: Int,
        ack: Int,
        fl: Int,
        win: Int,
    ) {
        c.lock.withLock {
            val now = System.currentTimeMillis()
            c.lastActive = now
            if ((fl and F_ACK) != 0) handleTcpAck(c, ack, pl, fl, win, now)
            if (pl > 0) {
                val offset = seq - c.rcvNxt
                val skip = if (offset < 0 && offset + pl > 0) -offset else 0
                val inOrder = offset == 0 || skip > 0
                if (inOrder && c.upBytes + (pl - skip) <= UP_BUF) {
                    val data = b.copyOfRange(po + skip, po + pl)
                    c.rcvNxt += data.size
                    c.upBytes += data.size
                    c.upQueue.add(data)
                }
                sendAck(c)
            } else if ((fl and F_FIN) == 0 && (seq - c.rcvNxt) < 0) {
                sendAck(c)
            }
            if ((fl and F_FIN) != 0 && !c.appFin && (seq + pl) == c.rcvNxt) {
                c.appFin = true
                c.rcvNxt += 1
                c.upQueue.add(EMPTY_BYTES)
                sendAck(c)
            }
        }
    }

    private fun handleTcpAck(c: TcpFlowState, ack: Int, pl: Int, fl: Int, win: Int, now: Long) {
        val prevUna = c.sndUna
        if ((ack - c.sndUna) > 0 && (ack - c.sndNxt) <= 0) {
            while (true) {
                val head = c.unacked.peekFirst() ?: break
                if ((head.seq + head.len - ack) <= 0) c.unacked.pollFirst() else break
            }
            c.sndUna = ack
            c.lastProgress = now
            c.dupAcks = 0
            c.rto = INITIAL_RTO_MS
            if (c.finSent && ack == c.sndNxt) {
                c.finAcked = true
                c.closeAt = now + 60_000L
            }
        }
        if (pl == 0 && (fl and (F_SYN or F_FIN)) == 0 && ack == prevUna && win == c.appWnd) {
            val first = c.unacked.peekFirst()
            if (first != null && ++c.dupAcks == 3) {
                c.lastProgress = now
                resend(c, first)
            }
        }
        c.appWnd = win
        c.cond.signalAll()
    }

    private fun connectTcp(c: TcpFlowState) {
        val owner = resolveOwnerLimit(6, c.appIp, c.appPort, c.dstIp, c.dstPort, 4)
        c.ownerUid = owner.uid
        val lim = owner.limit
        if (lim?.blockAll == true) {
            if (c.state == 0) {
                writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, 0, c.appIsn + 1, F_RST or F_ACK, 0, null, 0))
            }
            c.state = 2
            tcpFlows.remove(c.key, c)
            return
        }
        c.appLimit = lim
        val sock = Socket()
        val connected = runCatching {
            sock.receiveBufferSize = 65536
            if (!vpn.protect(sock)) throw IOException("VpnService.protect failed")
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(InetAddress.getByAddress(Ipv4PacketCodec.ipBytes(c.dstIp)), c.dstPort), 8000)
            true
        }.getOrElse { false }

        if (!connected) {
            runCatching { sock.close() }
            if (c.state == 0) {
                writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, 0, c.appIsn + 1, F_RST or F_ACK, 0, null, 0))
            }
            c.state = 2
            tcpFlows.remove(c.key, c)
            return
        }

        var accepted = false
        c.lock.withLock {
            if (c.state == 0 && running) {
                val isn = rnd.nextInt()
                c.sock = sock
                c.sndUna = isn
                c.sndNxt = isn + 1
                c.state = 1
                c.lastActive = System.currentTimeMillis()
                c.lastProgress = c.lastActive
                writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, isn, c.rcvNxt, F_SYN or F_ACK, advWin(c), null, MY_MSS))
                accepted = true
            }
        }
        if (!accepted) {
            runCatching { sock.close() }
            return
        }
        exec { writerLoop(c, sock) }
        exec { pumpLoop(c, sock) }
        if (!owner.known) {
            exec {
                sleepQuietly(300)
                val rechecked = resolveOwnerLimit(6, c.appIp, c.appPort, c.dstIp, c.dstPort, 1)
                if (rechecked.uid >= 0) c.ownerUid = rechecked.uid
                val nextLimit = rechecked.limit
                if (nextLimit != null && c.state == 1) {
                    if (nextLimit.blockAll) closeTcp(c, sendRst = true) else c.appLimit = nextLimit
                }
            }
        }
    }

    private fun writerLoop(c: TcpFlowState, sock: Socket) {
        try {
            val out = sock.getOutputStream()
            while (running) {
                val d = c.upQueue.take()
                if (d.isEmpty()) {
                    runCatching { sock.shutdownOutput() }
                    break
                }
                if (c.state == 2) break
                dualThrottle(c.appLimit?.up, upGlobal, d.size)
                out.write(d)
                TunnelRuntimeStats.ulPayload.addAndGet(d.size.toLong())
                if (c.ownerUid >= 0) onUidTraffic(c.ownerUid, 0L, d.size.toLong())
                c.lock.withLock {
                    c.upBytes -= d.size
                    if (c.lastAdv < 16384) sendAck(c)
                }
            }
        } catch (_: Exception) {
            closeTcp(c, sendRst = true)
        }
    }

    private fun pumpLoop(c: TcpFlowState, sock: Socket) {
        val buf = ByteArray(16_384)
        try {
            val inp = sock.getInputStream()
            while (running && c.state == 1) {
                val n = inp.read(buf)
                if (n < 0) {
                    sendFin(c)
                    return
                }
                if (n > 0) {
                    c.lastActive = System.currentTimeMillis()
                    sendServerData(c, buf, n)
                }
            }
        } catch (_: Exception) {
            if (c.state == 1) closeTcp(c, sendRst = true)
        }
    }

    private fun sendServerData(c: TcpFlowState, buf: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val len = minOf(c.mss, n - off)
            var ready = false
            c.lock.withLock {
                while (c.state == 1 && running) {
                    val inflight = c.sndNxt - c.sndUna
                    if (inflight == 0 || inflight + len <= c.appWnd) {
                        ready = true
                        break
                    }
                    c.cond.await(300, TimeUnit.MILLISECONDS)
                }
            }
            if (!ready) return
            dualThrottle(c.appLimit?.down, downGlobal, len)
            TunnelRuntimeStats.dlPayload.addAndGet(len.toLong())
            if (c.ownerUid >= 0) onUidTraffic(c.ownerUid, len.toLong(), 0L)
            c.lock.withLock {
                if (c.state != 1) return
                val data = buf.copyOfRange(off, off + len)
                val seg = TcpSeg(c.sndNxt, data, false)
                if (c.unacked.isEmpty()) c.lastProgress = System.currentTimeMillis()
                c.unacked.addLast(seg)
                c.sndNxt += len
                writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, seg.seq, c.rcvNxt, F_ACK or F_PSH, advWin(c), data, 0))
            }
            off += len
        }
    }

    private fun sendFin(c: TcpFlowState) {
        c.lock.withLock {
            if (c.state != 1 || c.finSent) return
            c.finSent = true
            val seg = TcpSeg(c.sndNxt, EMPTY_BYTES, true)
            if (c.unacked.isEmpty()) c.lastProgress = System.currentTimeMillis()
            c.unacked.addLast(seg)
            c.sndNxt += 1
            writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, seg.seq, c.rcvNxt, F_FIN or F_ACK, advWin(c), null, 0))
        }
    }

    private fun closeTcp(c: TcpFlowState, sendRst: Boolean) {
        c.lock.withLock {
            if (c.state != 2) {
                val wasOpen = c.state == 1
                c.state = 2
                if (sendRst && wasOpen) {
                    writeTunPacket(Ipv4PacketCodec.tcp(c.dstIp, c.appIp, c.dstPort, c.appPort, c.sndNxt, c.rcvNxt, F_RST or F_ACK, 0, null, 0))
                }
                c.upQueue.offer(EMPTY_BYTES)
                c.cond.signalAll()
            }
        }
        tcpFlows.remove(c.key, c)
        runCatching { c.sock?.close() }
    }

    private fun onUdpPacket(b: ByteArray, ihl: Int, total: Int, src: Int, dst: Int) {
        if (total - ihl < 8) return
        val sp = Ipv4PacketCodec.u16(b, ihl)
        val dp = Ipv4PacketCodec.u16(b, ihl + 2)
        val po = ihl + 8
        val pl = minOf(Ipv4PacketCodec.u16(b, ihl + 4) - 8, total - po)
        if (pl < 0) return

        if (dp == 443) {
            TunnelRuntimeStats.quicDrops.incrementAndGet()
            return
        }
        if (dp == 53 && handleLocalDnsPolicies(b, po, pl, src, dst, sp, dp)) {
            return
        }

        val key = (sp.toLong() shl 48) or (dp.toLong() shl 32) or (dst.toLong() and 0xFFFFFFFFL)
        var flow = udpFlows[key]
        if (flow == null) {
            val maxAllowed = if (dp == 53) MAX_UDP_FLOWS * 4 else MAX_UDP_FLOWS
            if (udpFlows.size >= maxAllowed) return
            var lim: AppTunnelLimit? = null
            var known = true
            var resolvedUid = -1
            if (dp != 53) {
                val r = resolveOwnerLimit(17, src, sp, dst, dp, 2)
                lim = r.limit
                known = r.known
                resolvedUid = r.uid
                if (lim?.blockAll == true || !tryDualUdp(lim?.up, upGlobal, pl)) return
            }
            val s = DatagramSocket()
            val connected = runCatching {
                if (!vpn.protect(s)) throw IOException("VpnService.protect failed")
                s.connect(InetSocketAddress(InetAddress.getByAddress(Ipv4PacketCodec.ipBytes(dst)), dp))
                true
            }.getOrDefault(false)
            if (!connected) {
                runCatching { s.close() }
                return
            }
            val nf = UdpFlowState(key, src, sp, dst, dp, s, lim, known, resolvedUid)
            udpFlows[key] = nf
            exec { udpReadLoop(nf) }
            flow = nf
        } else if (dp != 53) {
            if (!flow.ownerKnown && flow.ownerTries < 6) {
                flow.ownerTries++
                val r = resolveOwnerLimit(17, src, sp, dst, dp, 1)
                if (r.known) flow.ownerKnown = true
                if (r.uid >= 0) flow.ownerUid = r.uid
                val newLim = r.limit
                if (newLim != null) {
                    if (newLim.blockAll) {
                        closeUdp(key, flow)
                        return
                    }
                    flow.appLimit = newLim
                }
            }
            if (!tryDualUdp(flow.appLimit?.up, upGlobal, pl)) return
        }

        flow.lastActive = System.currentTimeMillis()
        runCatching {
            flow.sock.send(DatagramPacket(b, po, pl))
            TunnelRuntimeStats.ulPayload.addAndGet(pl.toLong())
            if (flow.ownerUid >= 0) onUidTraffic(flow.ownerUid, 0L, pl.toLong())
        }.onFailure {
            closeUdp(key, flow)
        }
    }

    private fun handleLocalDnsPolicies(b: ByteArray, po: Int, pl: Int, src: Int, dst: Int, sp: Int, dp: Int): Boolean {
        val domain = PacketInspector.extractDnsQueryDomain(b, po, pl)
        if (domain != null) {
            val (mode, customDomains) = policyProvider()
            val decision = VodafoneGuardPolicyEngine.evaluateHostPolicy(domain, mode, customDomains)
            if (!decision.allowed) {
                onDomainTraffic(domain, pl.toLong(), true)
                val nx = PacketInspector.buildDnsNxDomainResponse(b, po, pl) ?: return true
                writeTunPacket(Ipv4PacketCodec.udp(dst, src, dp, sp, nx, 0, nx.size))
                return true
            }
        }
        val aaaa = Ipv4PacketCodec.buildEmptyAaaaDnsReply(b, po, pl)
        if (aaaa != null) {
            writeTunPacket(Ipv4PacketCodec.udp(dst, src, dp, sp, aaaa, 0, aaaa.size))
            return true
        }
        return false
    }

    private fun udpReadLoop(f: UdpFlowState) {
        val buf = ByteArray(if (f.dstPort == 53) 4096 else 16384)
        try {
            f.sock.soTimeout = if (f.dstPort == 53) 1000 else 5000
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    f.sock.receive(p)
                    f.lastActive = System.currentTimeMillis()
                    val len = p.length
                    if (len > 1472 && f.dstPort == 53 && len >= 12) {
                        val cut = 512
                        buf[2] = (buf[2].toInt() or 0x02).toByte()
                        writeTunPacket(Ipv4PacketCodec.udp(f.dstIp, f.appIp, f.dstPort, f.appPort, buf, 0, cut))
                        TunnelRuntimeStats.dlPayload.addAndGet(cut.toLong())
                        if (f.ownerUid >= 0) onUidTraffic(f.ownerUid, cut.toLong(), 0L)
                    } else if (len <= 1472 && (f.dstPort == 53 || tryDualUdp(f.appLimit?.down, downGlobal, len))) {
                        writeTunPacket(Ipv4PacketCodec.udp(f.dstIp, f.appIp, f.dstPort, f.appPort, buf, 0, len))
                        TunnelRuntimeStats.dlPayload.addAndGet(len.toLong())
                        if (f.ownerUid >= 0) onUidTraffic(f.ownerUid, len.toLong(), 0L)
                    }
                } catch (_: SocketTimeoutException) {
                    if (System.currentTimeMillis() - f.lastActive >= f.idleTimeoutMs) break
                }
            }
        } catch (_: Exception) {
        } finally {
            closeUdp(f.key, f)
        }
    }

    private fun closeUdp(key: Long, f: UdpFlowState) {
        udpFlows.remove(key, f)
        runCatching { f.sock.close() }
    }

    private fun sweepAndPublish() {
        val nowMs = System.currentTimeMillis()
        for (c in tcpFlows.values) {
            var kill = false
            c.lock.withLock {
                if (c.state == 1) {
                    val s = c.unacked.peekFirst()
                    if (s != null && nowMs - c.lastProgress >= c.rto) {
                        c.lastProgress = nowMs
                        c.rto = minOf(c.rto * 2, 8000L)
                        resend(c, s)
                    }
                    if ((c.finAcked && c.appFin) || (c.closeAt != 0L && nowMs > c.closeAt) || (nowMs - c.lastActive > IDLE_TCP_MS)) {
                        kill = true
                    }
                } else if (c.state == 0 && nowMs - c.lastActive > 20_000L) {
                    kill = true
                }
            }
            if (kill) closeTcp(c, sendRst = false)
        }
        for ((k, u) in udpFlows.entries.toList()) {
            if (nowMs - u.lastActive > u.idleTimeoutMs + 2000L) closeUdp(k, u)
        }

        TunnelRuntimeStats.tcpOpen = tcpFlows.size
        TunnelRuntimeStats.udpOpen = udpFlows.size
        val nowNs = System.nanoTime()
        val dtSec = (nowNs - lastStatsNs) / 1_000_000_000.0
        if (dtSec >= 1.0) {
            val d = TunnelRuntimeStats.dlPayload.get()
            val u = TunnelRuntimeStats.ulPayload.get()
            TunnelRuntimeStats.dlBps = smoothRate(TunnelRuntimeStats.dlBps, (d - lastDlCount) / dtSec)
            TunnelRuntimeStats.ulBps = smoothRate(TunnelRuntimeStats.ulBps, (u - lastUlCount) / dtSec)
            lastStatsNs = nowNs
            lastDlCount = d
            lastUlCount = u
            onStatsPublished(TunnelRuntimeStats.snapshot())
        }
    }

    private fun smoothRate(old: Long, nowRate: Double): Long {
        val v = if (old <= 0L) nowRate else (old * 0.4 + nowRate * 0.6)
        return if (v < 1.0) 0L else v.toLong()
    }

    private fun closeAllFlows() {
        for (c in tcpFlows.values.toList()) closeTcp(c, sendRst = false)
        for ((k, u) in udpFlows.entries.toList()) closeUdp(k, u)
    }
}
