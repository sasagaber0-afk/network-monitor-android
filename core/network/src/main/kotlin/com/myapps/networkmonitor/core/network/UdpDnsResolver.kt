package com.myapps.networkmonitor.core.network

import android.net.Network
import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.PrivateIpGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

data class CleanBrowsingVerificationResult(
    val gatewayIp: String,
    val adultBlocked: Boolean,
    val googleSafeSearchActive: Boolean,
    val summaryMessage: String,
)

/**
 * Pure Kotlin RFC 1035 DNS-over-UDP resolver & CleanBrowsing SafeSearch verifier
 * replacing macOS `/usr/bin/dig` subprocess calls without needing shell binaries.
 */
@Singleton
class UdpDnsResolver @Inject constructor() {
    suspend fun resolveDomainIpsBounded(
        domains: List<String>,
        dnsServer: String = "1.1.1.1",
        timeoutMs: Long = 3500L,
        bindNetwork: Network? = null,
    ): Set<String> = withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            val cleanDomains = domains.mapNotNull { normalizeDomain(it) }.distinct()
            val allTargets = cleanDomains.flatMap { dom ->
                if (dom.startsWith("www.")) listOf(dom) else listOf(dom, "www.$dom")
            }.distinct()

            val tasks = allTargets.flatMap { host ->
                listOf(
                    async(Dispatchers.IO) { queryIps(host, QTYPE_A, dnsServer, 2000, bindNetwork) },
                    async(Dispatchers.IO) { queryIps(host, QTYPE_AAAA, dnsServer, 2000, bindNetwork) },
                )
            }
            tasks.awaitAll().flatten().filter { isSafeToBlockIp(it) }.toSet()
        }
    } ?: emptySet()

    suspend fun verifyCleanBrowsingOnRouter(
        gatewayIp: String,
        wifiNetwork: Network? = null,
    ): CleanBrowsingVerificationResult = withContext(Dispatchers.IO) {
        if (!PrivateIpGuard.isPrivateLocalIPv4(gatewayIp)) {
            return@withContext CleanBrowsingVerificationResult(
                gatewayIp,
                adultBlocked = false,
                googleSafeSearchActive = false,
                summaryMessage = "Gateway IP is not private LAN ($gatewayIp).",
            )
        }
        val adultIps = withTimeoutOrNull(3000L) {
            queryIps("adultexample.com", QTYPE_A, gatewayIp, 2000, wifiNetwork)
        } ?: emptyList()
        val adultBlocked = adultIps.isEmpty() || adultIps.all { it == "0.0.0.0" || it == "127.0.0.1" }

        val googleIps = withTimeoutOrNull(3000L) {
            queryIps("www.google.com", QTYPE_A, gatewayIp, 2000, wifiNetwork)
        } ?: emptyList()
        val safeSearch = googleIps.any { it == "216.239.38.120" }

        val summary = buildString {
            append(if (adultBlocked) "✅ الحظر العائلي فعّال (adultexample blocked)" else "⚠️ الحظر العائلي لم يوقف الاختبار")
            append(" • ")
            append(if (safeSearch) "✅ Google SafeSearch مفعل (216.239.38.120)" else "ℹ️ Google SafeSearch: ${googleIps.firstOrNull() ?: "غير محدد"}")
        }
        CleanBrowsingVerificationResult(gatewayIp, adultBlocked, safeSearch, summary)
    }

    fun queryIps(
        domain: String,
        qType: Int,
        dnsServerIp: String,
        soTimeoutMs: Int = 2000,
        bindNetwork: Network? = null,
    ): List<String> = runCatching {
        val packetBytes = encodeDnsQuery(domain, qType)
        DatagramSocket().use { socket ->
            socket.soTimeout = soTimeoutMs
            bindNetwork?.bindSocket(socket)
            val serverAddr = InetAddress.getByName(dnsServerIp)
            socket.send(DatagramPacket(packetBytes, packetBytes.size, serverAddr, 53))
            val recvBuf = ByteArray(1500)
            val respPacket = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(respPacket)
            parseDnsResponseIps(recvBuf.copyOf(respPacket.length))
        }
    }.getOrDefault(emptyList())

    companion object {
        const val QTYPE_A = 1
        const val QTYPE_AAAA = 28

        fun normalizeDomain(raw: String): String? {
            var d = raw.trim().lowercase(Locale.US)
            d = d.removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore(':').trim('.')
            if (d.isEmpty() || !d.contains('.') || d.any { it.isWhitespace() }) return null
            return d
        }

        fun isSafeToBlockIp(ip: String): Boolean {
            val clean = ip.trim().lowercase(Locale.US)
            if (clean.isEmpty() || clean == "0.0.0.0" || clean == "::" || clean == "::1") return false
            if (PrivateIpGuard.isPrivateLocalIPv4(clean) || PrivateIpGuard.isLoopbackAddress(clean)) return false
            if (clean.startsWith("fe80:") || clean.startsWith("fc") || clean.startsWith("fd")) return false
            if (clean in CleanBrowsingPreset.protectedDnsIps) return false
            if (clean.startsWith("185.228.168.") || clean.startsWith("185.228.169.")) return false
            return true
        }

        fun encodeDnsQuery(domain: String, qType: Int, txId: Int = Random.nextInt(1, 65535)): ByteArray {
            val out = ByteArrayOutputStream()
            // 12-byte Header: ID, Flags (RD=1 -> 0x0100), QDCOUNT=1, AN/NS/AR=0
            out.write((txId ushr 8) and 0xFF); out.write(txId and 0xFF)
            out.write(0x01); out.write(0x00)
            out.write(0x00); out.write(0x01)
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            out.write(0x00); out.write(0x00)
            for (label in domain.trim('.').split('.')) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                if (bytes.size > 63 || bytes.isEmpty()) continue
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0x00)
            out.write((qType ushr 8) and 0xFF); out.write(qType and 0xFF)
            out.write(0x00); out.write(0x01) // QCLASS = IN
            return out.toByteArray()
        }

        fun parseDnsResponseIps(packet: ByteArray): List<String> {
            if (packet.size < 12) return emptyList()
            val rcode = packet[3].toInt() and 0x0F
            if (rcode != 0) return emptyList()
            val qdCount = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
            val anCount = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
            var offset = 12

            fun skipName(): Int {
                var pos = offset
                var jumps = 0
                while (pos < packet.size && jumps < 20) {
                    val len = packet[pos].toInt() and 0xFF
                    if (len == 0) return pos + 1
                    if ((len and 0xC0) == 0xC0) return pos + 2
                    pos += 1 + len
                    jumps++
                }
                return packet.size
            }

            repeat(qdCount) {
                offset = skipName() + 4
                if (offset > packet.size) return emptyList()
            }

            val ips = mutableListOf<String>()
            repeat(anCount) {
                if (offset >= packet.size) return@repeat
                offset = skipName()
                if (offset + 10 > packet.size) return@repeat
                val rType = ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)
                val rdLength = ((packet[offset + 8].toInt() and 0xFF) shl 8) or (packet[offset + 9].toInt() and 0xFF)
                offset += 10
                if (offset + rdLength > packet.size) return@repeat
                if (rType == QTYPE_A && rdLength == 4) {
                    val raw = packet.copyOfRange(offset, offset + 4)
                    Inet4Address.getByAddress(raw).hostAddress?.let { ips += it }
                } else if (rType == QTYPE_AAAA && rdLength == 16) {
                    val raw = packet.copyOfRange(offset, offset + 16)
                    Inet6Address.getByAddress(raw).hostAddress?.let { ips += it }
                }
                offset += rdLength
            }
            return ips
        }
    }
}
