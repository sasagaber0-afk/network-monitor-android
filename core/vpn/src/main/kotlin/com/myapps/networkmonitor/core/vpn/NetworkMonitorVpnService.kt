package com.myapps.networkmonitor.core.vpn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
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

    fun updateAppRules(rules: List<AppRuleRecord>) {
        rulesByPackage.clear()
        for (r in rules) rulesByPackage[r.packageName] = r
        _snapshot.update { cur ->
            cur.copy(
                blockedPackages = rules.filter { it.isBlocked }.map { it.packageName }.toSet(),
                packageRateLimitsBps = rules.mapNotNull { r ->
                    val lim = listOfNotNull(r.downloadLimitBps, r.uploadLimitBps).filter { it > 0L }.minOrNull()
                    if (lim != null) r.packageName to lim else null
                }.toMap(),
            )
        }
    }

    fun setGuardMode(mode: VodafoneGatewayMode, customBlockedDomains: List<String> = _snapshot.value.customBlockedDomains) {
        _snapshot.update { it.copy(mode = mode, customBlockedDomains = customBlockedDomains) }
    }

    fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

    fun startVpnService() {
        val intent = Intent(context, NetworkMonitorVpnService::class.java).apply {
            action = NetworkMonitorVpnService.ACTION_START
        }
        context.startService(intent)
    }

    fun stopVpnService() {
        val intent = Intent(context, NetworkMonitorVpnService::class.java).apply {
            action = NetworkMonitorVpnService.ACTION_STOP
        }
        context.startService(intent)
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
        _snapshot.update { it.copy(isRunning = running) }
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(port: Int = 18890, listenOnLan: Boolean = false): Int {
        if (running.get()) return serverSocket?.localPort ?: port
        val bindAddr = if (listenOnLan) InetAddress.getByName("0.0.0.0") else InetAddress.getByName("127.0.0.1")
        val ss = ServerSocket(port, 64, bindAddr)
        serverSocket = ss
        running.set(true)
        scope.launch {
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
        scope.cancel()
    }

    private fun handleClient(client: Socket) {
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

            val hostHeader = lines.firstOrNull { it.lowercase().startsWith("host:") }
                ?.substringAfter(':')?.trim()?.substringBefore(':')
            val rawHost = if (method == "CONNECT") target.substringBefore(':') else (hostHeader ?: extractHostFromUrl(target))
            val port = if (method == "CONNECT") target.substringAfter(':', "443").toIntOrNull() ?: 443 else 80

            val (mode, customDomains) = policyProvider()
            val decision = VodafoneGuardPolicyEngine.evaluateHostPolicy(rawHost.orEmpty(), mode, customDomains)
            if (!decision.allowed || rawHost.isNullOrBlank()) {
                onDomainTraffic(rawHost ?: "unknown", 0L, true)
                output.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\nBlocked by Vodafone Guard (${decision.reason})".toByteArray())
                output.flush()
                return
            }

            runCatching {
                Socket(rawHost, port).use { upstream ->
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

    private fun relayBidirectional(
        host: String,
        clientIn: InputStream,
        clientOut: OutputStream,
        upIn: InputStream,
        upOut: OutputStream,
    ) {
        val cToU = Thread { pipe(host, clientIn, upOut) }
        cToU.start()
        pipe(host, upIn, clientOut)
        runCatching { cToU.join(1000) }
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

    private fun extractHostFromUrl(url: String): String? =
        runCatching { java.net.URI(url).host }.getOrNull()
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface VpnServiceEntryPoint {
    fun vpnGuardController(): VpnGuardController
}

class NetworkMonitorVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.myapps.networkmonitor.vpn.START"
        const val ACTION_STOP = "com.myapps.networkmonitor.vpn.STOP"
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var readerJob: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val controller: VpnGuardController by lazy {
        EntryPointAccessors.fromApplication(applicationContext, VpnServiceEntryPoint::class.java).vpnGuardController()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpn()
            stopSelf()
            return START_NOT_STICKY
        }
        startVpn()
        return START_STICKY
    }

    override fun onDestroy() {
        stopVpn()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpn() {
        if (tunInterface != null) return
        val builder = Builder()
            .setSession("NetworkMonitor Guard VPN")
            .setMtu(1500)
            .addAddress("10.88.0.2", 30)
            .addAddress("fd00:88::2", 126)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer("185.228.168.168")
        runCatching { builder.addDisallowedApplication(packageName) }

        val pfd = runCatching { builder.establish() }.getOrNull() ?: return
        tunInterface = pfd
        controller.setVpnRunning(true)

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        readerJob = serviceScope.launch {
            FileInputStream(pfd.fileDescriptor).use { input ->
                val out = FileOutputStream(pfd.fileDescriptor)
                val packet = ByteArray(32_768)
                while (isActive) {
                    val len = runCatching { input.read(packet) }.getOrDefault(-1)
                    if (len < 0) break
                    val parsed = if (len > 0) PacketInspector.parseIpPacket(packet, len) else null
                    if (parsed != null) {
                        val uid = resolveOwnerUid(cm, parsed)
                        val pkg = uid?.let { controller.resolvePackageForUid(it) }
                        val hostHint = when {
                            parsed.dstPort == 53 && parsed.protocol == ParsedIpPacket.PROTO_UDP ->
                                PacketInspector.extractDnsQueryDomain(packet, parsed.payloadOffset, parsed.payloadLength)
                            parsed.dstPort == 443 && parsed.protocol == ParsedIpPacket.PROTO_TCP ->
                                PacketInspector.extractTlsSniHostname(packet, parsed.payloadOffset, parsed.payloadLength)
                            else -> null
                        }

                        val snap = controller.snapshot.value
                        val decision = VodafoneGuardPolicyEngine.evaluatePacketPolicy(
                            uid = uid,
                            packageName = pkg,
                            rulesByApp = controller.rulesByPackage,
                            mode = snap.mode,
                            hostHeaderOrSni = hostHint,
                            dstPort = parsed.dstPort,
                            customBlockedDomains = snap.customBlockedDomains,
                            packetBytes = len,
                            shaper = controller.shaper,
                        )

                        if (uid != null && decision.allowed) {
                            controller.recordUidPacket(uid, 0L, len.toLong())
                        }
                        if (!decision.allowed && hostHint != null) {
                            controller.recordDomainTraffic(hostHint, len.toLong(), blocked = true)
                        } else if (!decision.allowed) {
                            controller.recordDomainTraffic("uid:${uid ?: -1}", len.toLong(), blocked = true)
                        }
                        if (decision.allowed) {
                            runCatching { out.write(packet, 0, len) }
                        }
                    }
                }
            }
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
        readerJob?.cancel()
        readerJob = null
        runCatching { tunInterface?.close() }
        tunInterface = null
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
