package com.myapps.networkmonitor.core.vpn

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

data class ParsedIpPacket(
    val ipVersion: Int,
    val protocol: Int,
    val srcAddress: InetAddress,
    val dstAddress: InetAddress,
    val srcPort: Int?,
    val dstPort: Int?,
    val payloadOffset: Int,
    val payloadLength: Int,
) {
    companion object {
        const val PROTO_TCP = 6
        const val PROTO_UDP = 17
    }
}

object PacketInspector {
    fun parseIpPacket(packet: ByteArray, length: Int = packet.size): ParsedIpPacket? {
        if (length < 20 || packet.size < length) return null
        val version = (packet[0].toInt() and 0xF0) ushr 4
        return when (version) {
            4 -> parseIpv4(packet, length)
            6 -> parseIpv6(packet, length)
            else -> null
        }
    }

    private fun parseIpv4(packet: ByteArray, length: Int): ParsedIpPacket? {
        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || length < ihl) return null
        val totalLen = (((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)).coerceAtMost(length)
        if (totalLen < ihl) return null
        val proto = packet[9].toInt() and 0xFF
        val src = runCatching { Inet4Address.getByAddress(packet.copyOfRange(12, 16)) }.getOrNull() ?: return null
        val dst = runCatching { Inet4Address.getByAddress(packet.copyOfRange(16, 20)) }.getOrNull() ?: return null
        return extractTransport(4, proto, src, dst, packet, ihl, totalLen)
    }

    private fun parseIpv6(packet: ByteArray, length: Int): ParsedIpPacket? {
        if (length < 40) return null
        val payloadLen = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
        val totalLen = (40 + payloadLen).coerceAtMost(length)
        var nextHeader = packet[6].toInt() and 0xFF
        val src = runCatching { Inet6Address.getByAddress(packet.copyOfRange(8, 24)) }.getOrNull() ?: return null
        val dst = runCatching { Inet6Address.getByAddress(packet.copyOfRange(24, 40)) }.getOrNull() ?: return null

        var offset = 40
        var hops = 0
        // Walk IPv6 extension headers (Hop-by-Hop=0, Routing=43, Fragment=44, DestOpts=60)
        while (nextHeader in setOf(0, 43, 44, 60) && offset + 8 <= totalLen && hops < 4) {
            val extLen = if (nextHeader == 44) 8 else ((packet[offset + 1].toInt() and 0xFF) + 1) * 8
            nextHeader = packet[offset].toInt() and 0xFF
            offset += extLen
            hops++
        }
        return extractTransport(6, nextHeader, src, dst, packet, offset, totalLen)
    }

    private fun extractTransport(
        ipVersion: Int,
        proto: Int,
        src: InetAddress,
        dst: InetAddress,
        packet: ByteArray,
        transportOffset: Int,
        totalLen: Int,
    ): ParsedIpPacket {
        if ((proto == ParsedIpPacket.PROTO_TCP || proto == ParsedIpPacket.PROTO_UDP) && transportOffset + 8 <= totalLen) {
            val srcPort = ((packet[transportOffset].toInt() and 0xFF) shl 8) or (packet[transportOffset + 1].toInt() and 0xFF)
            val dstPort = ((packet[transportOffset + 2].toInt() and 0xFF) shl 8) or (packet[transportOffset + 3].toInt() and 0xFF)
            val payloadOff = if (proto == ParsedIpPacket.PROTO_TCP && transportOffset + 12 < totalLen) {
                val dataOffset = ((packet[transportOffset + 12].toInt() and 0xF0) ushr 4) * 4
                (transportOffset + dataOffset.coerceAtLeast(20)).coerceAtMost(totalLen)
            } else {
                (transportOffset + 8).coerceAtMost(totalLen)
            }
            return ParsedIpPacket(
                ipVersion = ipVersion,
                protocol = proto,
                srcAddress = src,
                dstAddress = dst,
                srcPort = srcPort,
                dstPort = dstPort,
                payloadOffset = payloadOff,
                payloadLength = (totalLen - payloadOff).coerceAtLeast(0),
            )
        }
        return ParsedIpPacket(
            ipVersion = ipVersion,
            protocol = proto,
            srcAddress = src,
            dstAddress = dst,
            srcPort = null,
            dstPort = null,
            payloadOffset = transportOffset.coerceAtMost(totalLen),
            payloadLength = (totalLen - transportOffset).coerceAtLeast(0),
        )
    }

    fun extractDnsQueryDomain(packet: ByteArray, offset: Int, length: Int): String? {
        if (length < 13 || offset + length > packet.size) return null
        val qdCount = ((packet[offset + 4].toInt() and 0xFF) shl 8) or (packet[offset + 5].toInt() and 0xFF)
        if (qdCount < 1) return null
        var pos = offset + 12
        val end = offset + length
        val labels = mutableListOf<String>()
        var guards = 0
        while (pos < end && guards < 32) {
            val labelLen = packet[pos].toInt() and 0xFF
            if (labelLen == 0) break
            if ((labelLen and 0xC0) != 0) return null
            pos += 1
            if (pos + labelLen > end) return null
            labels += String(packet, pos, labelLen, Charsets.US_ASCII)
            pos += labelLen
            guards++
        }
        return if (labels.isEmpty()) null else labels.joinToString(".").lowercase(Locale.US)
    }

    fun extractTlsSniHostname(packet: ByteArray, offset: Int, length: Int): String? {
        if (length < 43 || offset + length > packet.size) return null
        if ((packet[offset].toInt() and 0xFF) != 0x16) return null // TLS Handshake record
        val hsOffset = offset + 5
        if (hsOffset + 38 >= offset + length) return null
        if ((packet[hsOffset].toInt() and 0xFF) != 0x01) return null // ClientHello

        var pos = hsOffset + 4 + 2 + 32 // type+len(4), version(2), random(32)
        val end = offset + length
        if (pos >= end) return null

        val sessionIdLen = packet[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen
        if (pos + 2 > end) return null

        val cipherSuitesLen = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
        pos += 2 + cipherSuitesLen
        if (pos >= end) return null

        val compMethodsLen = packet[pos].toInt() and 0xFF
        pos += 1 + compMethodsLen
        if (pos + 2 > end) return null

        val extensionsLen = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
        pos += 2
        val extEnd = (pos + extensionsLen).coerceAtMost(end)

        while (pos + 4 <= extEnd) {
            val extType = ((packet[pos].toInt() and 0xFF) shl 8) or (packet[pos + 1].toInt() and 0xFF)
            val extLen = ((packet[pos + 2].toInt() and 0xFF) shl 8) or (packet[pos + 3].toInt() and 0xFF)
            pos += 4
            if (pos + extLen > extEnd) return null
            if (extType == 0 && extLen >= 5) { // server_name extension
                val nameType = packet[pos + 2].toInt() and 0xFF
                val nameLen = ((packet[pos + 3].toInt() and 0xFF) shl 8) or (packet[pos + 4].toInt() and 0xFF)
                if (nameType == 0 && pos + 5 + nameLen <= pos + extLen) {
                    return String(packet, pos + 5, nameLen, Charsets.US_ASCII).lowercase(Locale.US)
                }
            }
            pos += extLen
        }
        return null
    }

    /**
     * Synthesize a minimal RFC 1035 DNS NXDOMAIN response for a blocked query payload.
     */
    fun buildDnsNxDomainResponse(packet: ByteArray, offset: Int, length: Int): ByteArray? {
        if (length < 12 || offset + length > packet.size) return null
        val qdCount = ((packet[offset + 4].toInt() and 0xFF) shl 8) or (packet[offset + 5].toInt() and 0xFF)
        if (qdCount < 1) return null
        var qEnd = offset + 12
        val end = offset + length
        var labels = 0
        while (qEnd < end && labels < 64) {
            val l = packet[qEnd].toInt() and 0xFF
            qEnd += 1
            if (l == 0) break
            if ((l and 0xC0) != 0 || qEnd + l > end) return null
            qEnd += l
            labels++
        }
        if (qEnd + 4 > end) return null
        val questionBytes = packet.copyOfRange(offset + 12, qEnd + 4)
        val out = ByteArray(12 + questionBytes.size)
        out[0] = packet[offset]
        out[1] = packet[offset + 1]
        val rdBit = packet[offset + 2].toInt() and 0x01
        out[2] = (0x80 or rdBit).toByte() // QR=1, preserve RD
        out[3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        out[4] = 0
        out[5] = 1 // QDCOUNT = 1
        System.arraycopy(questionBytes, 0, out, 12, questionBytes.size)
        return out
    }

    /**
     * Wrap a UDP payload in a valid IPv4 + UDP packet with computed RFC 791 IPv4 header checksum.
     */
    fun buildIpv4UdpPacket(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        udpPayload: ByteArray,
    ): ByteArray {
        require(srcIp.size == 4 && dstIp.size == 4) { "IPv4 addresses must be 4 bytes" }
        val udpLen = 8 + udpPayload.size
        val totalLen = 20 + udpLen
        val out = ByteArray(totalLen)
        out[0] = 0x45 // IPv4, IHL=5 (20 bytes)
        out[2] = ((totalLen ushr 8) and 0xFF).toByte()
        out[3] = (totalLen and 0xFF).toByte()
        out[6] = 0x40 // DF
        out[8] = 64 // TTL
        out[9] = ParsedIpPacket.PROTO_UDP.toByte()
        System.arraycopy(srcIp, 0, out, 12, 4)
        System.arraycopy(dstIp, 0, out, 16, 4)

        val checksum = computeIpv4HeaderChecksum(out, 20)
        out[10] = ((checksum ushr 8) and 0xFF).toByte()
        out[11] = (checksum and 0xFF).toByte()

        out[20] = ((srcPort ushr 8) and 0xFF).toByte()
        out[21] = (srcPort and 0xFF).toByte()
        out[22] = ((dstPort ushr 8) and 0xFF).toByte()
        out[23] = (dstPort and 0xFF).toByte()
        out[24] = ((udpLen ushr 8) and 0xFF).toByte()
        out[25] = (udpLen and 0xFF).toByte()
        // UDP checksum 0 is valid in IPv4 (RFC 768)
        System.arraycopy(udpPayload, 0, out, 28, udpPayload.size)
        return out
    }

    fun computeIpv4HeaderChecksum(header: ByteArray, ihl: Int): Int {
        var sum = 0
        var i = 0
        while (i + 1 < ihl) {
            if (i == 10) {
                i += 2
                continue
            }
            val word = ((header[i].toInt() and 0xFF) shl 8) or (header[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }
}
