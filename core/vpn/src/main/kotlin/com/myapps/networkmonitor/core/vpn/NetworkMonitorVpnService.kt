package com.myapps.networkmonitor.core.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.myapps.networkmonitor.core.database.NetworkDatabaseRepository
import com.myapps.networkmonitor.core.model.AppRuleRecord
import com.myapps.networkmonitor.core.model.VodafoneGatewayMode
import dagger.Module
import dagger.Provides
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VpnGuardController @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _snapshot = MutableStateFlow(VpnGuardSnapshot())
    val snapshot: StateFlow<VpnGuardSnapshot> = _snapshot.asStateFlow()

    val rulesByPackage = ConcurrentHashMap<String, AppRuleRecord>()
    val shaper = TokenBucketShaper()
    private val uidBytes = ConcurrentHashMap<Int, Pair<Long, Long>>()
    private val uidToPackageCache = ConcurrentHashMap<Int, String>()
    private var localProxyServer: LocalHttpProxyServer? = null
    @Volatile
    var isHydratedFromPersistence: Boolean = false
        private set
    @Volatile
    private var rulesSetExternally: Boolean = false
    @Volatile
    private var modeSetExternally: Boolean = false

    suspend fun hydrateFromRepositoryIfNeeded(repository: NetworkDatabaseRepository) {
        if (isHydratedFromPersistence) return
        runCatching {
            if (!rulesSetExternally) {
                val rules = repository.getAppRules()
                if (rules.isNotEmpty()) {
                    applyAppRulesInternal(rules)
                }
            }
            if (!modeSetExternally) {
                val vfState = repository.loadVodafoneState()
                if (vfState != null) {
                    applyGuardModeInternal(
                        mode = vfState.gatewayConfig.mode,
                        customBlockedDomains = vfState.gatewayConfig.customBlockedDomains,
                    )
                }
            }
        }
        isHydratedFromPersistence = true
    }

    fun updateAppRules(rulesInput: List<AppRuleRecord>) {
        rulesSetExternally = true
        if (modeSetExternally) isHydratedFromPersistence = true
        applyAppRulesInternal(rulesInput)
    }

    private fun applyAppRulesInternal(rulesInput: List<AppRuleRecord>) {
        val oldLimitPackages = _snapshot.value.packageRateLimitsBps.keys
        val oldBlocked = _snapshot.value.blockedPackages
        rulesByPackage.clear()
        for (r in rulesInput) rulesByPackage[r.appId] = r
        val newBlocked = rulesInput.filter { it.hotspotShieldBlocked }.map { it.appId }.toSet()
        val newLimits = rulesInput.mapNotNull { r ->
            val lim = listOfNotNull(r.downloadLimitBps, r.uploadLimitBps).filter { it > 0L }.minOrNull()
            if (lim != null) r.appId to lim else null
        }.toMap()
        _snapshot.update { cur ->
            cur.copy(
                blockedPackages = newBlocked,
                packageRateLimitsBps = newLimits,
            )
        }
        val needsTunReconfig = _snapshot.value.isRunning &&
            (oldLimitPackages != newLimits.keys || oldBlocked != newBlocked)
        if (needsTunReconfig) {
            reconfigureIfRunning()
        }
    }

    fun setGlobalSpeedLimit(limitBps: Long?) {
        val clean = limitBps?.takeIf { it > 0L }
        val prev = _snapshot.value.globalSpeedLimitBps
        _snapshot.update { it.copy(globalSpeedLimitBps = clean, isDraining = false) }
        if (prev != clean) {
            if (_snapshot.value.isRunning) {
                reconfigureIfRunning()
            } else if (clean != null && prepareVpnIntent() == null) {
                startVpnService()
            }
        }
    }

    fun buildUidTunnelLimits(): Map<Int, AppTunnelLimit> {
        val out = HashMap<Int, AppTunnelLimit>()
        for (r in rulesByPackage.values) {
            val lim = listOfNotNull(r.downloadLimitBps, r.uploadLimitBps).filter { it > 0L }.minOrNull()
            if (!r.hotspotShieldBlocked && lim == null) continue
            val uid = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(r.appId, 0).uid
            }.getOrNull() ?: continue
            val candidate = AppTunnelLimit(blockAll = r.hotspotShieldBlocked, slowBps = lim)
            val prev = out[uid]
            if (prev == null || candidate.effectiveBps < prev.effectiveBps) {
                out[uid] = candidate
            }
        }
        return out
    }

    fun regulatedPackageNames(): Set<String> =
        (_snapshot.value.blockedPackages + _snapshot.value.packageRateLimitsBps.keys)

    private fun reconfigureIfRunning() {
        val intent = Intent(context, NetworkMonitorVpnService::class.java).apply {
            action = NetworkMonitorVpnService.ACTION_RECONFIGURE
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    fun setGuardMode(mode: VodafoneGatewayMode, customBlockedDomains: List<String> = _snapshot.value.customBlockedDomains) {
        modeSetExternally = true
        if (rulesSetExternally) isHydratedFromPersistence = true
        applyGuardModeInternal(mode, customBlockedDomains)
    }

    private fun applyGuardModeInternal(mode: VodafoneGatewayMode, customBlockedDomains: List<String>) {
        val prevMode = _snapshot.value.mode
        _snapshot.update { it.copy(mode = mode, customBlockedDomains = customBlockedDomains) }
        if (_snapshot.value.isRunning && prevMode != mode) {
            reconfigureIfRunning()
        }
    }

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    fun startVpnService() {
        val intent = Intent(context, NetworkMonitorVpnService::class.java).apply {
            action = NetworkMonitorVpnService.ACTION_START
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
    }

    fun stopVpnService() {
        val snap = _snapshot.value
        val activeBps = snap.tunnelDownloadBps + snap.tunnelUploadBps
        val actionName = if (snap.isRunning && activeBps >= 16_384L) {
            NetworkMonitorVpnService.ACTION_DRAIN_OR_STOP
        } else {
            NetworkMonitorVpnService.ACTION_STOP
        }
        val intent = Intent(context, NetworkMonitorVpnService::class.java).apply {
            action = actionName
        }
        runCatching { context.startService(intent) }
    }

    fun updateTunnelStats(stats: TunnelStatsSnapshot, draining: Boolean? = null) {
        _snapshot.update { cur ->
            cur.copy(
                tunnelDownloadBps = stats.dlBps,
                tunnelUploadBps = stats.ulBps,
                activeTcpFlows = stats.tcpOpen,
                activeUdpFlows = stats.udpOpen,
                quicDrops = stats.quicDrops,
                retransmits = stats.retransmits,
                isDraining = draining ?: cur.isDraining,
            )
        }
    }

    fun startLocalProxy(port: Int = 18890, listenOnLan: Boolean = false): Int {
        localProxyServer?.stop()
        val srv = LocalHttpProxyServer(
            policyProvider = { _snapshot.value.mode to _snapshot.value.customBlockedDomains },
            onDomainTraffic = ::recordDomainTraffic,
        )
        val bound = srv.start(port, listenOnLan)
        localProxyServer = srv
        _snapshot.update { it.copy(proxyPort = bound) }
        return bound
    }

    fun stopLocalProxy() {
        localProxyServer?.stop()
        localProxyServer = null
        _snapshot.update { it.copy(proxyPort = null) }
    }

    fun setVpnRunning(running: Boolean) {
        _snapshot.update { cur ->
            if (running) {
                cur.copy(isRunning = true)
            } else {
                cur.copy(
                    isRunning = false,
                    isDraining = false,
                    tunnelDownloadBps = 0L,
                    tunnelUploadBps = 0L,
                    activeTcpFlows = 0,
                    activeUdpFlows = 0,
                )
            }
        }
    }

    fun resolvePackageForUid(uid: Int): String? =
        uidToPackageCache.computeIfAbsent(uid) {
            runCatching { context.packageManager.getPackagesForUid(uid)?.firstOrNull() }.getOrNull() ?: ""
        }.takeIf { it.isNotEmpty() }

    fun recordUidPacket(uid: Int, rxBytes: Long, txBytes: Long) {
        uidBytes.compute(uid) { _, cur ->
            val prev = cur ?: (0L to 0L)
            (prev.first + rxBytes) to (prev.second + txBytes)
        }
        _snapshot.update { it.copy(perUidBytes = uidBytes.toMap()) }
    }

    fun recordDomainTraffic(domain: String, bytesDelta: Long, blocked: Boolean) {
        val clean = VodafoneGuardPolicyEngine.cleanHost(domain)
        val now = Instant.now().epochSecond
        _snapshot.update { cur ->
            val nextUsage = cur.domainUsage.toMutableMap()
            val prev = nextUsage[clean] ?: GatewayDomainUsage(clean)
            nextUsage[clean] = prev.copy(
                bytesTransferred = prev.bytesTransferred + bytesDelta,
                blockedCount = prev.blockedCount + if (blocked) 1 else 0,
                lastSeenEpochSec = now,
            )
            cur.copy(
                domainUsage = nextUsage,
                totalInterceptedBytes = cur.totalInterceptedBytes + bytesDelta,
                blockedPacketsCount = cur.blockedPacketsCount + if (blocked) 1L else 0L,
            )
        }
    }

    fun evictExpiredSessions() {
        uidBytes.clear()
        shaper.reset()
        _snapshot.update { it.copy(perUidBytes = emptyMap()) }
    }
}

class LocalHttpProxyServer(
    private val policyProvider: () -> Pair<VodafoneGatewayMode, List<String>>,
    private val onDomainTraffic: (domain: String, bytes: Long, blocked: Boolean) -> Unit = { _, _, _ -> },
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private var scope: CoroutineScope? = null

    fun start(port: Int = 18890, listenOnLan: Boolean = false): Int {
        if (running.get()) return serverSocket?.localPort ?: port
        val bindAddr = if (listenOnLan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
        val ss = ServerSocket(port, 64, bindAddr)
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serverSocket = ss
        scope = newScope
        running.set(true)
        newScope.launch {
            while (running.get() && isActive) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                launch { handleClient(client) }
            }
        }
        return ss.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
    }

    private suspend fun handleClient(client: Socket) {
        runCatching {
            client.use { sock ->
                sock.soTimeout = 10_000
                val input = BufferedInputStream(sock.getInputStream())
                val output = sock.getOutputStream()
                val headerBlock = readHeaders(input) ?: return
                val lines = headerBlock.split("\r\n")
                val reqLine = lines.firstOrNull() ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val target = parts[1]

                val (rawHost, port) = parseTargetHostAndPort(method, target, lines)
                val (mode, customDomains) = policyProvider()
                val decision = VodafoneGuardPolicyEngine.evaluateHostPolicy(
                    rawHost = rawHost.orEmpty(),
                    mode = mode,
                    customBlockedDomains = customDomains,
                    allowLoopback = false,
                )
                if (!decision.allowed || rawHost.isNullOrBlank()) {
                    onDomainTraffic(rawHost ?: "unknown", 0L, true)
                    output.write(
                        "HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\nBlocked by Vodafone Guard (${decision.reason})".toByteArray()
                    )
                    output.flush()
                    return
                }

                Socket().use { upstream ->
                    upstream.connect(InetSocketAddress(rawHost, port), 10_000)
                    upstream.soTimeout = 15_000
                    if (method == "CONNECT") {
                        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                        output.flush()
                    } else {
                        upstream.getOutputStream().write("$headerBlock\r\n\r\n".toByteArray())
                        upstream.getOutputStream().flush()
                    }
                    relayBidirectional(rawHost, input, output, upstream.getInputStream(), upstream.getOutputStream())
                }
            }
        }
    }

    private fun parseTargetHostAndPort(method: String, target: String, lines: List<String>): Pair<String?, Int> {
        if (method == "CONNECT") {
            return if (target.startsWith("[")) {
                val closeIdx = target.indexOf(']')
                val host = if (closeIdx > 1) target.substring(1, closeIdx) else null
                val port = target.substringAfter("]:", "443").toIntOrNull() ?: 443
                host to port
            } else {
                val host = target.substringBefore(':').takeIf { it.isNotBlank() }
                val port = target.substringAfter(':', "443").toIntOrNull() ?: 443
                host to port
            }
        }
        val uri = runCatching { URI(target) }.getOrNull()
        if (uri?.host != null) {
            val defaultPort = if (uri.scheme.equals("https", true)) 443 else 80
            val p = if (uri.port > 0) uri.port else defaultPort
            return uri.host to p
        }
        val hostHeaderVal = lines.firstOrNull { it.lowercase().startsWith("host:") }?.substringAfter(':')?.trim()
        if (hostHeaderVal.isNullOrBlank()) return null to 80
        return if (hostHeaderVal.startsWith("[")) {
            val closeIdx = hostHeaderVal.indexOf(']')
            val h = if (closeIdx > 1) hostHeaderVal.substring(1, closeIdx) else null
            val p = hostHeaderVal.substringAfter("]:", "80").toIntOrNull() ?: 80
            h to p
        } else {
            val h = hostHeaderVal.substringBefore(':')
            val p = hostHeaderVal.substringAfter(':', "80").toIntOrNull() ?: 80
            h to p
        }
    }

    private suspend fun relayBidirectional(
        host: String,
        clientIn: InputStream,
        clientOut: OutputStream,
        upIn: InputStream,
        upOut: OutputStream,
    ) = coroutineScope {
        val job1 = launch(Dispatchers.IO) { pipe(host, clientIn, upOut) }
        val job2 = launch(Dispatchers.IO) { pipe(host, upIn, clientOut) }
        job1.join()
        job2.join()
    }

    private fun pipe(host: String, input: InputStream, output: OutputStream) {
        val buf = ByteArray(16_384)
        while (true) {
            val n = runCatching { input.read(buf) }.getOrDefault(-1)
            if (n <= 0) break
            val wrote = runCatching {
                output.write(buf, 0, n)
                output.flush()
                onDomainTraffic(host, n.toLong(), false)
                true
            }.getOrDefault(false)
            if (!wrote) break
        }
    }

    private fun readHeaders(input: InputStream): String? {
        val sb = StringBuilder()
        var lastFour = 0
        while (sb.length < 16_384) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            lastFour = ((lastFour shl 8) or (b and 0xFF))
            if (lastFour == 0x0D0A0D0A) return sb.toString().removeSuffix("\r\n\r\n")
        }
        return null
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VpnServiceEntryPoint {
    fun vpnGuardController(): VpnGuardController
    fun repository(): NetworkDatabaseRepository
}

/**
 * Safe non-root Android VpnService implementing:
 * - MONITOR / DATA_SAVER: DNS-intercept TUN (10.88.0.1/32) forwarding allowed DNS queries via
 *   `protect(DatagramSocket)` while keeping all non-DNS TCP/UDP traffic on native kernel sockets
 *   (zero connectivity breakage!), returning RFC 1035 NXDOMAIN for blocked domains/apps.
 * - KILL_SWITCH: Fail-closed 0.0.0.0/0 + ::/0 blackhole TUN excluding NetworkMonitor itself
 *   (and Telegram if installed) so Vodafone sync & Telegram alerts remain live while blocking all other apps.
 */
class NetworkMonitorVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.myapps.networkmonitor.vpn.START"
        const val ACTION_RECONFIGURE = "com.myapps.networkmonitor.vpn.RECONFIGURE"
        const val ACTION_STOP = "com.myapps.networkmonitor.vpn.STOP"
        const val ACTION_DRAIN_OR_STOP = "com.myapps.networkmonitor.vpn.DRAIN_OR_STOP"
        private const val VPN_CHANNEL_ID = "nm_vpn_guard"
        private const val NOTIF_ID_VPN = 1002
        private const val SYNTHETIC_VPN_CLIENT_IP = "10.88.0.2"
        private const val SYNTHETIC_VPN_DNS_IP = "10.88.0.1"
        private const val DRAIN_QUIET_BPS = 16_384L
        private val UPSTREAM_DNS_SERVERS = listOf("1.1.1.1", "185.228.168.168")
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var readerJob: Job? = null
    private var drainJob: Job? = null
    private var tunnelRelay: UserSpaceTunnelRelay? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val controller: VpnGuardController by lazy {
        EntryPointAccessors.fromApplication(applicationContext, VpnServiceEntryPoint::class.java).vpnGuardController()
    }
    private val repository: NetworkDatabaseRepository by lazy {
        EntryPointAccessors.fromApplication(applicationContext, VpnServiceEntryPoint::class.java).repository()
    }
    private val tunLock = Any()
    private var startupJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DRAIN_OR_STOP -> {
                handleDrainOrStop()
                return START_STICKY
            }
            ACTION_STOP -> {
                startupJob?.cancel()
                stopVpn()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RECONFIGURE -> {
                startupJob?.cancel()
                stopVpn()
                launchStartVpn()
            }
            else -> {
                drainJob?.cancel()
                controller.updateTunnelStats(TunnelRuntimeStats.snapshot(), draining = false)
                launchStartVpn()
            }
        }
        return START_STICKY
    }

    private fun launchStartVpn() {
        val initialMode = controller.snapshot.value.mode
        if (!promoteToForeground(initialMode)) return
        startupJob?.cancel()
        startupJob = serviceScope.launch {
            controller.hydrateFromRepositoryIfNeeded(repository)
            startVpn()
        }
    }

    override fun onRevoke() {
        stopVpn()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        startupJob?.cancel()
        stopVpn()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleDrainOrStop() {
        val relay = tunnelRelay
        if (relay == null) {
            stopVpn()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (drainJob?.isActive == true) return
        relay.updateGlobalRateBps(1_000_000_000L)
        controller.updateTunnelStats(TunnelRuntimeStats.snapshot(), draining = true)
        drainJob = serviceScope.launch {
            var quietTicks = 0
            val deadlineMs = System.currentTimeMillis() + 300_000L
            while (System.currentTimeMillis() < deadlineMs) {
                kotlinx.coroutines.delay(2_000L)
                val snap = controller.snapshot.value
                if (!snap.isDraining) return@launch
                if (snap.tunnelDownloadBps + snap.tunnelUploadBps < DRAIN_QUIET_BPS) {
                    if (++quietTicks >= 2) break
                } else {
                    quietTicks = 0
                }
            }
            stopVpn()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun startVpn() {
        val callerJob = currentCoroutineContext()[Job]
        if (synchronized(tunLock) { tunInterface != null }) return
        val snap = controller.snapshot.value
        val mode = snap.mode
        val needsFullRelay = mode != VodafoneGatewayMode.KILL_SWITCH &&
            (snap.globalSpeedLimitBps != null || snap.packageRateLimitsBps.isNotEmpty() || snap.blockedPackages.isNotEmpty())
        if (mode == VodafoneGatewayMode.BYPASS && !needsFullRelay) {
            stopVpn()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // Re-update foreground notification after hydrating persisted mode
        promoteToForeground(mode)

        val builder = Builder()
            .setSession("NetworkMonitor Guard (${mode.wireValue})")
            .setMtu(1500)

        var perAppOnly = false
        if (mode == VodafoneGatewayMode.KILL_SWITCH) {
            builder.addAddress(SYNTHETIC_VPN_CLIENT_IP, 30)
                .addDnsServer(SYNTHETIC_VPN_DNS_IP)
                .addAddress("fd00:88::2", 126)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
            runCatching { builder.addDisallowedApplication(packageName) }
            runCatching { builder.addDisallowedApplication("org.telegram.messenger") }
        } else if (needsFullRelay) {
            builder.addAddress("10.255.0.2", 32)
                .addAddress("fd00:1:2::2", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .setBlocking(true)
            val regulated = controller.regulatedPackageNames().filter { it != packageName }
            perAppOnly = snap.globalSpeedLimitBps == null &&
                mode == VodafoneGatewayMode.MONITOR &&
                snap.customBlockedDomains.isEmpty() &&
                regulated.isNotEmpty()
            var allowedCount = 0
            if (perAppOnly) {
                for (pkg in regulated) {
                    runCatching {
                        builder.addAllowedApplication(pkg)
                        allowedCount++
                    }
                }
            }
            if (!perAppOnly || allowedCount == 0) {
                perAppOnly = false
                runCatching { builder.addDisallowedApplication(packageName) }
            }
            for (dns in UpstreamDnsDiscoverer.discoverIpv4Servers(this)) {
                runCatching { builder.addDnsServer(dns) }
            }
        } else {
            builder.addAddress(SYNTHETIC_VPN_CLIENT_IP, 30)
                .addDnsServer(SYNTHETIC_VPN_DNS_IP)
                .addRoute(SYNTHETIC_VPN_DNS_IP, 32)
            runCatching { builder.addDisallowedApplication(packageName) }
        }

        val pfd = runCatching { builder.establish() }.getOrNull() ?: run {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        synchronized(tunLock) {
            if (callerJob?.isActive == false || !serviceScope.isActive || tunInterface != null) {
                runCatching { pfd.close() }
                return
            }
            tunInterface = pfd
        }
        controller.setVpnRunning(true)

        if (needsFullRelay) {
            val relay = UserSpaceTunnelRelay(
                vpn = this,
                pfd = pfd,
                initialGlobalRateBps = snap.globalSpeedLimitBps,
                perAppOnly = perAppOnly,
                uidLimitProvider = { controller.buildUidTunnelLimits() },
                policyProvider = {
                    val cur = controller.snapshot.value
                    cur.mode to cur.customBlockedDomains
                },
                onStatsPublished = { stats -> controller.updateTunnelStats(stats) },
                onDomainTraffic = { domain, bytes, blocked -> controller.recordDomainTraffic(domain, bytes, blocked) },
                onUidTraffic = { uid, rx, tx -> controller.recordUidPacket(uid, rx, tx) },
            )
            tunnelRelay = relay
            relay.start()
            return
        }

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            stopVpn()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        TunnelRuntimeStats.beginSession()
        readerJob = serviceScope.launch {
            runTunLoop(pfd, cm)
        }
    }

    private suspend fun runTunLoop(pfd: ParcelFileDescriptor, cm: ConnectivityManager) {
        FileInputStream(pfd.fileDescriptor).use { input ->
            FileOutputStream(pfd.fileDescriptor).use { output ->
                val packet = ByteArray(32_768)
                while (serviceScope.isActive) {
                    val len = runCatching { input.read(packet) }.getOrDefault(-1)
                    if (len < 0) break
                    if (len > 0) {
                        processTunPacket(packet, len, cm, output)
                    }
                }
            }
        }
    }

    private fun processTunPacket(
        packet: ByteArray,
        len: Int,
        cm: ConnectivityManager,
        output: FileOutputStream,
    ) {
        val parsed = PacketInspector.parseIpPacket(packet, len) ?: return
        val uid = resolveOwnerUid(cm, parsed)
        val pkg = uid?.let { controller.resolvePackageForUid(it) }
        val snap = controller.snapshot.value

        if (snap.mode == VodafoneGatewayMode.KILL_SWITCH) {
            handleKillSwitchPacket(packet, len, parsed, pkg, uid, output)
            return
        }

        if (parsed.ipVersion == 4 && parsed.protocol == ParsedIpPacket.PROTO_UDP && parsed.dstPort == 53) {
            handleDnsInterceptPacket(packet, len, parsed, pkg, uid, snap, output)
        }
    }

    private fun handleKillSwitchPacket(
        packet: ByteArray,
        len: Int,
        parsed: ParsedIpPacket,
        pkg: String?,
        uid: Int?,
        output: FileOutputStream,
    ) {
        val hostHint = if (parsed.dstPort == 53 && parsed.protocol == ParsedIpPacket.PROTO_UDP) {
            PacketInspector.extractDnsQueryDomain(packet, parsed.payloadOffset, parsed.payloadLength)
        } else {
            null
        }
        if (hostHint != null && VodafoneGuardPolicyEngine.isWhitelistedHost(hostHint)) {
            forwardDnsPacket(packet, parsed, hostHint, uid, output)
        } else {
            controller.recordDomainTraffic(hostHint ?: (pkg ?: "uid:${uid ?: -1}"), len.toLong(), blocked = true)
        }
    }

    private fun handleDnsInterceptPacket(
        packet: ByteArray,
        len: Int,
        parsed: ParsedIpPacket,
        pkg: String?,
        uid: Int?,
        snap: VpnGuardSnapshot,
        output: FileOutputStream,
    ) {
        val domain = PacketInspector.extractDnsQueryDomain(packet, parsed.payloadOffset, parsed.payloadLength)
        val decision = VodafoneGuardPolicyEngine.evaluatePacketPolicy(
            uid = uid,
            packageName = pkg,
            rulesByApp = controller.rulesByPackage,
            mode = snap.mode,
            hostHeaderOrSni = domain,
            dstPort = 53,
            customBlockedDomains = snap.customBlockedDomains,
            packetBytes = len,
            shaper = controller.shaper,
        )
        if (!decision.allowed) {
            controller.recordDomainTraffic(domain ?: (pkg ?: "blocked-dns"), len.toLong(), blocked = true)
            val nxDns = PacketInspector.buildDnsNxDomainResponse(packet, parsed.payloadOffset, parsed.payloadLength)
            val srcPort = parsed.srcPort
            if (nxDns != null && srcPort != null && parsed.srcAddress is Inet4Address && parsed.dstAddress is Inet4Address) {
                val replyPkt = PacketInspector.buildIpv4UdpPacket(
                    srcIp = parsed.dstAddress.address,
                    dstIp = parsed.srcAddress.address,
                    srcPort = 53,
                    dstPort = srcPort,
                    udpPayload = nxDns,
                )
                runCatching { output.write(replyPkt) }
            }
        } else {
            forwardDnsPacket(packet, parsed, domain ?: "dns", uid, output)
        }
    }

    private fun forwardDnsPacket(
        rawPacket: ByteArray,
        parsed: ParsedIpPacket,
        domainLabel: String,
        uid: Int?,
        tunOutput: FileOutputStream,
    ) {
        val srcPort = parsed.srcPort ?: return
        if (parsed.srcAddress !is Inet4Address || parsed.dstAddress !is Inet4Address) return
        if (parsed.payloadLength <= 0 || parsed.payloadOffset + parsed.payloadLength > rawPacket.size) return
        val dnsQuery = rawPacket.copyOfRange(parsed.payloadOffset, parsed.payloadOffset + parsed.payloadLength)

        val responseDns = queryUpstreamDnsProtected(dnsQuery) ?: return
        val replyPkt = PacketInspector.buildIpv4UdpPacket(
            srcIp = parsed.dstAddress.address,
            dstIp = parsed.srcAddress.address,
            srcPort = 53,
            dstPort = srcPort,
            udpPayload = responseDns,
        )
        runCatching { tunOutput.write(replyPkt) }
        controller.recordDomainTraffic(domainLabel, (dnsQuery.size + responseDns.size).toLong(), blocked = false)
        if (uid != null) {
            controller.recordUidPacket(uid, responseDns.size.toLong(), dnsQuery.size.toLong())
        }
    }

    private fun queryUpstreamDnsProtected(dnsQuery: ByteArray): ByteArray? {
        for (upstream in UPSTREAM_DNS_SERVERS) {
            val reply = runCatching {
                DatagramSocket().use { sock ->
                    if (!protect(sock)) return@use null
                    sock.soTimeout = 2000
                    val addr = InetAddress.getByName(upstream)
                    sock.send(DatagramPacket(dnsQuery, dnsQuery.size, addr, 53))
                    val recvBuf = ByteArray(1500)
                    val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
                    sock.receive(recvPkt)
                    recvBuf.copyOf(recvPkt.length)
                }
            }.getOrNull()
            if (reply != null && reply.isNotEmpty()) return reply
        }
        return null
    }

    private fun promoteToForeground(mode: VodafoneGatewayMode): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(VPN_CHANNEL_ID, "Local VPN Guard", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val notif: Notification = NotificationCompat.Builder(this, VPN_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("NetworkMonitor VPN Guard")
            .setContentText("Active Mode: ${mode.arabicLabel}")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID_VPN, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID_VPN, notif)
            }
            true
        }.getOrElse { err ->
            android.util.Log.w("NetworkMonitorVpn", "VPN foreground promote failed: ${err.javaClass.simpleName}: ${err.message}")
            stopSelf()
            false
        }
    }

    private fun resolveOwnerUid(cm: ConnectivityManager, parsed: ParsedIpPacket): Int? {
        if (Build.VERSION.SDK_INT < 29 || parsed.srcPort == null || parsed.dstPort == null) return null
        return runCatching {
            val uid = cm.getConnectionOwnerUid(
                parsed.protocol,
                InetSocketAddress(parsed.srcAddress, parsed.srcPort),
                InetSocketAddress(parsed.dstAddress, parsed.dstPort),
            )
            uid.takeIf { it != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && it >= 0 }
        }.getOrNull()
    }

    private fun stopVpn() {
        val (oldRelay, oldTun) = synchronized(tunLock) {
            drainJob?.cancel()
            drainJob = null
            readerJob?.cancel()
            readerJob = null
            val relay = tunnelRelay
            tunnelRelay = null
            val tun = tunInterface
            tunInterface = null
            relay to tun
        }
        if (oldRelay != null) {
            Thread {
                runCatching { oldRelay.resetAllFlows() }
                runCatching { oldRelay.stop() }
            }.apply {
                isDaemon = true
                start()
            }
        }
        runCatching { oldTun?.close() }
        TunnelRuntimeStats.endSession()
        controller.setVpnRunning(false)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object VpnModule {
    @Provides
    @Singleton
    fun provideVpnGuardController(
        @ApplicationContext context: Context,
    ): VpnGuardController = VpnGuardController(context)
}
