package com.myapps.networkmonitor.core.vpn

import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class GatewayDomainUsage(
    val domain: String,
    val bytesTransferred: Long = 0L,
    val blockedCount: Int = 0,
    val lastSeenEpochSec: Long = 0L,
)

data class VpnGuardSnapshot(
    val isRunning: Boolean = false,
    val proxyPort: Int? = null,
    val mode: VodafoneGatewayMode = VodafoneGatewayMode.MONITOR,
    val blockedPackages: Set<String> = emptySet(),
    val packageRateLimitsBps: Map<String, Long> = emptyMap(),
    val globalSpeedLimitBps: Long? = null,
    val customBlockedDomains: List<String> = emptyList(),
    val totalInterceptedBytes: Long = 0L,
    val blockedPacketsCount: Long = 0L,
    val tunnelDownloadBps: Long = 0L,
    val tunnelUploadBps: Long = 0L,
    val activeTcpFlows: Int = 0,
    val activeUdpFlows: Int = 0,
    val quicDrops: Long = 0L,
    val retransmits: Long = 0L,
    val isDraining: Boolean = false,
    val domainUsage: Map<String, GatewayDomainUsage> = emptyMap(),
    val perUidBytes: Map<Int, Pair<Long, Long>> = emptyMap(),
)

data class PolicyDecision(
    val allowed: Boolean,
    val reason: String,
)

class TokenBucketShaper {
    private class BucketState(
        var tokens: Double,
        var lastRefillNs: Long,
    )

    private val buckets = ConcurrentHashMap<Int, BucketState>()

    fun allowPacket(uid: Int, packetBytes: Int, limitBps: Long, nowNs: Long = System.nanoTime()): Boolean {
        if (limitBps <= 0L) return true
        val bytes = packetBytes.coerceAtLeast(1).toDouble()
        val burstCapacity = maxOf(limitBps.toDouble() * 1.5, 16_384.0)
        val bucket = buckets.computeIfAbsent(uid) {
            BucketState(tokens = burstCapacity, lastRefillNs = nowNs)
        }
        synchronized(bucket) {
            val elapsedSec = ((nowNs - bucket.lastRefillNs).coerceAtLeast(0L)) / 1_000_000_000.0
            if (elapsedSec > 0.0) {
                bucket.tokens = minOf(burstCapacity, bucket.tokens + elapsedSec * limitBps.toDouble())
                bucket.lastRefillNs = nowNs
            }
            return if (bucket.tokens >= bytes) {
                bucket.tokens -= bytes
                true
            } else {
                false
            }
        }
    }

    fun clearBucket(uid: Int) {
        buckets.remove(uid)
    }

    fun reset() {
        buckets.clear()
    }
}

object VodafoneGuardPolicyEngine {
    val essentialWhitelistSuffixes: List<String> = listOf(
        "vodafone.com.eg",
        "workers.dev",
        "api.telegram.org",
        "telegram.org",
        "cloudflare-dns.com",
    )

    val defaultDataSaverBlockedSuffixes: List<String> = listOf(
        "mesu.apple.com",
        "swcdn.apple.com",
        "updates.cdn-apple.com",
        "updates-http.cdn-apple.com",
        "appldnld.apple.com",
        "gdmf.apple.com",
        "xp.apple.com",
        "icloud-content.com",
        "backup.icloud.com",
        "metrics.icloud.com",
        "app-measurement.com",
        "ota.googlezip.net",
        "firebaselogging-pa.googleapis.com",
    )

    fun cleanHost(raw: String): String {
        var host = raw.trim().lowercase(Locale.US)
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.drop(1).dropLast(1)
        }
        return host.trimEnd('.')
    }

    fun hostMatches(host: String, suffix: String): Boolean {
        val h = cleanHost(host)
        val s = cleanHost(suffix)
        if (h.isEmpty() || s.isEmpty()) return false
        return h == s || h.endsWith(".$s")
    }

    fun isLoopbackHost(rawHost: String): Boolean {
        val h = cleanHost(rawHost)
        return h in setOf("127.0.0.1", "::1", "localhost")
    }

    fun isWhitelistedHost(rawHost: String): Boolean {
        val h = cleanHost(rawHost)
        return essentialWhitelistSuffixes.any { hostMatches(h, it) }
    }

    fun evaluateHostPolicy(
        rawHost: String,
        mode: VodafoneGatewayMode,
        customBlockedDomains: List<String>,
        allowLoopback: Boolean = false,
    ): PolicyDecision {
        val h = cleanHost(rawHost)
        if (isLoopbackHost(h)) {
            return if (allowLoopback && mode != VodafoneGatewayMode.KILL_SWITCH) {
                PolicyDecision(true, "loopback_allowed")
            } else {
                PolicyDecision(false, "loopback_blocked")
            }
        }
        if (isWhitelistedHost(h)) return PolicyDecision(true, "whitelist")
        if (mode == VodafoneGatewayMode.KILL_SWITCH) return PolicyDecision(false, "killswitch")
        if (customBlockedDomains.any { hostMatches(h, it) }) return PolicyDecision(false, "custom_block")
        if (mode == VodafoneGatewayMode.DATA_SAVER && defaultDataSaverBlockedSuffixes.any { hostMatches(h, it) }) {
            return PolicyDecision(false, "data_saver")
        }
        return PolicyDecision(true, "default_allow")
    }

    fun evaluatePacketPolicy(
        uid: Int?,
        packageName: String?,
        rulesByApp: Map<String, AppRuleRecord>,
        mode: VodafoneGatewayMode,
        hostHeaderOrSni: String?,
        dstPort: Int?,
        customBlockedDomains: List<String>,
        packetBytes: Int,
        shaper: TokenBucketShaper,
        nowNs: Long = System.nanoTime(),
    ): PolicyDecision {
        // Explicit per-app rule check first
        val rule = packageName?.let { rulesByApp[it] }
        if (rule?.hotspotShieldBlocked == true) {
            return PolicyDecision(false, "app_blocked:$packageName")
        }
        // Host/SNI policy if hostname known (always allow whitelist domains even in KILL_SWITCH)
        if (!hostHeaderOrSni.isNullOrBlank()) {
            val hostDecision = evaluateHostPolicy(hostHeaderOrSni, mode, customBlockedDomains)
            if (!hostDecision.allowed) return hostDecision
            if (hostDecision.reason == "whitelist") return hostDecision
        } else if (mode == VodafoneGatewayMode.KILL_SWITCH) {
            // Drop general non-essential UDP/TCP traffic unless host is whitelisted
            if (dstPort != 53) return PolicyDecision(false, "killswitch")
        }

        // Force DoT port 853 drop when active DNS filtering is running so SNI/DNS inspection stays effective
        if (dstPort == 853 && mode != VodafoneGatewayMode.BYPASS) {
            return PolicyDecision(false, "dot_bypass_blocked")
        }

        // Per-app token bucket shaping (take tightest active limit)
        if (uid != null && rule != null) {
            val limitBps = listOfNotNull(rule.downloadLimitBps, rule.uploadLimitBps)
                .filter { it > 0L }
                .minOrNull()
            if (limitBps != null && !shaper.allowPacket(uid, packetBytes, limitBps, nowNs)) {
                return PolicyDecision(false, "throttled:$packageName")
            }
        }
        return PolicyDecision(true, "allowed")
    }
}
