package com.myapps.networkmonitor.core.monitoring

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.myapps.networkmonitor.core.database.AccountingCheckpointEntity
import com.myapps.networkmonitor.core.model.ConnectionType
import com.myapps.networkmonitor.core.model.HotspotClassifier
import com.myapps.networkmonitor.core.model.HotspotEnvironmentSnapshot
import com.myapps.networkmonitor.core.model.HotspotHostState
import com.myapps.networkmonitor.core.model.InterfaceCounters
import com.myapps.networkmonitor.core.model.LiveAppTraffic
import com.myapps.networkmonitor.core.model.MeasurementQuality
import com.myapps.networkmonitor.core.model.MeasurementSource
import com.myapps.networkmonitor.core.model.NetworkDisplayNameResolver
import com.myapps.networkmonitor.core.model.NetworkFingerprintCalculator
import com.myapps.networkmonitor.core.model.NetworkIdentity
import com.myapps.networkmonitor.core.model.NetworkNameAvailabilityReason
import com.myapps.networkmonitor.core.model.NetworkSnapshot
import com.myapps.networkmonitor.core.model.NetworkTransportType
import com.myapps.networkmonitor.core.model.PrivateIpGuard
import com.myapps.networkmonitor.core.model.SsidSanitizer
import com.myapps.networkmonitor.core.model.SubnetCalculator
import com.myapps.networkmonitor.core.model.TrafficRateCalculator
import com.myapps.networkmonitor.core.model.TrafficTick
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

data class ResolvedRoute(
    val interfaceName: String,
    val gatewayIp: String?,
    val localIp: String?,
    val subnetCidr: String?,
    val isVpnActive: Boolean,
    val isMetered: Boolean,
    val isConstrained: Boolean,
    val transportType: NetworkTransportType,
    val ssid: String?,
    val bssid: String?,
    val physicalNetwork: Network?,
    val carrierName: String? = null,
    val networkHandle: Long? = null,
    val nameUnavailableReason: NetworkNameAvailabilityReason = NetworkNameAvailabilityReason.NONE,
    val isRoaming: Boolean = false,
    val isValidated: Boolean = false,
    val hasInternet: Boolean = true,
    val subscriptionKey: String? = null,
    val hotspotHostState: HotspotHostState = HotspotHostState.UNKNOWN,
)

data class TrafficMeasurementSample(
    val tick: TrafficTick,
    val rawRxBytes: Long,
    val rawTxBytes: Long,
    val vpnOverlapRxBytes: Long,
    val vpnOverlapTxBytes: Long,
    val measurementSource: MeasurementSource,
    val measurementQuality: MeasurementQuality,
)

interface RouteIdentitySource {
    val connectivityVersion: StateFlow<Long>
    fun resolveCurrentRoute(): ResolvedRoute?
    fun isLocationServicesEnabled(): Boolean
    fun hasLocationPermissionForSsid(): Boolean
}

@Singleton
class AndroidTrafficMonitor @Inject constructor() {
    private val calculator = TrafficRateCalculator()

    fun resetBaseline() {
        calculator.resetBaseline()
    }

    fun seedFromCheckpoint(checkpoint: AccountingCheckpointEntity) {
        if (abs(currentBootIdMs() - checkpoint.bootIdMs) > BOOT_ID_TOLERANCE_MS) {
            return
        }
        calculator.seedBaseline(
            interfaceName = checkpoint.interfaceName,
            bytesIn = checkpoint.lastRawRx.coerceAtLeast(0L),
            bytesOut = checkpoint.lastRawTx.coerceAtLeast(0L),
            timestampNanos = SystemClock.elapsedRealtimeNanos(),
            vpnOverlapIn = checkpoint.lastVpnRx.coerceAtLeast(0L),
            vpnOverlapOut = checkpoint.lastVpnTx.coerceAtLeast(0L),
        )
    }

    fun currentBootIdMs(): Long = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun sample(route: ResolvedRoute?): TrafficTick? = sampleDetailed(route)?.tick

    fun sampleDetailed(
        route: ResolvedRoute?,
        ownVpnRunning: Boolean = false,
        ownVpnRxBytes: Long = 0L,
        ownVpnTxBytes: Long = 0L,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): TrafficMeasurementSample? {
        route ?: return null
        val isMobile = route.transportType == NetworkTransportType.CELLULAR
        val rx = if (isMobile) TrafficStats.getMobileRxBytes() else TrafficStats.getTotalRxBytes()
        val tx = if (isMobile) TrafficStats.getMobileTxBytes() else TrafficStats.getTotalTxBytes()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) {
            return null
        }

        val cleanRx = rx.coerceAtLeast(0L)
        val cleanTx = tx.coerceAtLeast(0L)
        // Mobile TrafficStats excludes tun0; Total TrafficStats includes tun0 alongside physical interfaces.
        val vpnRxOverlap = if (!isMobile && route.isVpnActive && ownVpnRunning) ownVpnRxBytes.coerceAtLeast(0L) else 0L
        val vpnTxOverlap = if (!isMobile && route.isVpnActive && ownVpnRunning) ownVpnTxBytes.coerceAtLeast(0L) else 0L

        val (source, quality) = when {
            isMobile -> MeasurementSource.TRAFFIC_STATS_MOBILE to MeasurementQuality.MEASURED
            route.isVpnActive -> MeasurementSource.TRAFFIC_STATS_TOTAL to MeasurementQuality.ESTIMATED
            else -> MeasurementSource.TRAFFIC_STATS_TOTAL to MeasurementQuality.MEASURED
        }

        val tick = calculator.sample(
            counters = InterfaceCounters(
                interfaceName = route.interfaceName,
                bytesIn = cleanRx,
                bytesOut = cleanTx,
                timestampNanos = SystemClock.elapsedRealtimeNanos(),
            ),
            nowEpochMs = nowEpochMs,
            vpnOverlapRxBytes = vpnRxOverlap,
            vpnOverlapTxBytes = vpnTxOverlap,
        )
        return TrafficMeasurementSample(
            tick = tick,
            rawRxBytes = cleanRx,
            rawTxBytes = cleanTx,
            vpnOverlapRxBytes = vpnRxOverlap,
            vpnOverlapTxBytes = vpnTxOverlap,
            measurementSource = source,
            measurementQuality = quality,
        )
    }

    companion object {
        private const val BOOT_ID_TOLERANCE_MS = 15_000L

        /**
         * Safely recovers gap traffic across short same-boot process restarts when network identity matches,
         * preventing double-counting and avoiding wrong attribution across unknown downtimes or reboots.
         */
        fun computeRecoverableSameBootGap(
            checkpoint: AccountingCheckpointEntity?,
            activeNetworkId: String,
            activeInterfaceName: String,
            currentBootIdMs: Long,
            currentRawRx: Long,
            currentRawTx: Long,
            currentVpnRx: Long = 0L,
            currentVpnTx: Long = 0L,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
            maxGapSeconds: Long = 1_800L,
        ): Pair<Long, Long>? {
            checkpoint ?: return null
            if (checkpoint.networkId != activeNetworkId || checkpoint.interfaceName != activeInterfaceName) return null
            if (abs(currentBootIdMs - checkpoint.bootIdMs) > BOOT_ID_TOLERANCE_MS) return null
            val elapsed = nowEpochSec - checkpoint.lastSampleEpoch
            if (elapsed !in 1..maxGapSeconds) return null
            if (currentRawRx < checkpoint.lastRawRx || currentRawTx < checkpoint.lastRawTx) return null

            val rawIn = currentRawRx - checkpoint.lastRawRx
            val rawOut = currentRawTx - checkpoint.lastRawTx
            val vpnIn = if (currentVpnRx >= checkpoint.lastVpnRx) currentVpnRx - checkpoint.lastVpnRx else 0L
            val vpnOut = if (currentVpnTx >= checkpoint.lastVpnTx) currentVpnTx - checkpoint.lastVpnTx else 0L
            return (rawIn - vpnIn).coerceAtLeast(0L) to (rawOut - vpnOut).coerceAtLeast(0L)
        }
    }
}

@Singleton
class AndroidRouteResolver @Inject constructor(
    @ApplicationContext private val context: Context,
) : RouteIdentitySource {
    private val cm: ConnectivityManager? =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private val wifiManager: WifiManager? =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val telephonyManager: TelephonyManager? =
        context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val locationManager: LocationManager? =
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    private val wifiInfoByHandle = ConcurrentHashMap<Long, WifiInfo>()
    private val registeredCallbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
    private val _connectivityVersion = MutableStateFlow(0L)
    override val connectivityVersion: StateFlow<Long> = _connectivityVersion.asStateFlow()

    init {
        registerReactiveCallbacks()
    }

    fun unregisterCallbacks() {
        val connectivity = cm ?: return
        for (cb in registeredCallbacks.toList()) {
            runCatching { connectivity.unregisterNetworkCallback(cb) }
        }
        registeredCallbacks.clear()
    }

    private fun handleAvailable(network: Network) {
        runCatching { cm?.getNetworkCapabilities(network) }.getOrNull()?.let { caps ->
            cacheCapabilitiesWifiInfo(network, caps)
        }
        bumpConnectivityVersion()
    }

    private fun handleLost(network: Network) {
        val handle = runCatching { network.networkHandle }.getOrNull()
        if (handle != null) wifiInfoByHandle.remove(handle)
        bumpConnectivityVersion()
    }

    @androidx.annotation.RequiresApi(31)
    private inner class LocationAwareCallback :
        ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        override fun onAvailable(network: Network) = handleAvailable(network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            cacheCapabilitiesWifiInfo(network, caps)
            bumpConnectivityVersion()
        }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = bumpConnectivityVersion()
        override fun onLost(network: Network) = handleLost(network)
        override fun onUnavailable() = bumpConnectivityVersion()
    }

    private inner class LegacyCallback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = handleAvailable(network)
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            cacheCapabilitiesWifiInfo(network, caps)
            bumpConnectivityVersion()
        }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = bumpConnectivityVersion()
        override fun onLost(network: Network) = handleLost(network)
        override fun onUnavailable() = bumpConnectivityVersion()
    }

    private fun buildNetworkCallback(): ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= 31) LocationAwareCallback() else LegacyCallback()

    private fun registerReactiveCallbacks() {
        val connectivity = cm ?: return
        runCatching {
            val cb = buildNetworkCallback()
            connectivity.registerDefaultNetworkCallback(cb)
            registeredCallbacks += cb
        }
        runCatching {
            val internetReq = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = buildNetworkCallback()
            connectivity.registerNetworkCallback(internetReq, cb)
            registeredCallbacks += cb
        }
    }

    private fun cacheCapabilitiesWifiInfo(network: Network, caps: NetworkCapabilities) {
        val handle = runCatching { network.networkHandle }.getOrNull() ?: return
        if (Build.VERSION.SDK_INT >= 29 && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            val info = caps.transportInfo as? WifiInfo
            if (info != null) {
                wifiInfoByHandle[handle] = info
            }
        } else {
            wifiInfoByHandle.remove(handle)
        }
    }

    private fun bumpConnectivityVersion() {
        _connectivityVersion.value = _connectivityVersion.value + 1L
    }

    @Suppress("DEPRECATION")
    override fun isLocationServicesEnabled(): Boolean {
        val lm = locationManager
        return if (Build.VERSION.SDK_INT >= 28) {
            runCatching { lm?.isLocationEnabled }.getOrNull() ?: true
        } else {
            val mode = runCatching {
                Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE)
            }.getOrDefault(Settings.Secure.LOCATION_MODE_OFF)
            mode != Settings.Secure.LOCATION_MODE_OFF
        }
    }

    override fun hasLocationPermissionForSsid(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    override fun resolveCurrentRoute(): ResolvedRoute? {
        val connectivity = cm ?: return null
        val activeNetwork = runCatching { connectivity.activeNetwork }.getOrNull() ?: return null
        val activeCaps = runCatching { connectivity.getNetworkCapabilities(activeNetwork) }.getOrNull() ?: return null
        val isVpnActive = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)

        var targetNetwork: Network = activeNetwork
        var targetCaps: NetworkCapabilities = activeCaps
        var physicalNetwork: Network? = if (isVpnActive) null else activeNetwork
        if (isVpnActive) {
            val physical = selectBestPhysicalNetwork(connectivity)
            if (physical != null) {
                targetNetwork = physical
                targetCaps = runCatching { connectivity.getNetworkCapabilities(physical) }.getOrNull() ?: activeCaps
                physicalNetwork = physical
            }
        }

        val linkProps: LinkProperties = runCatching { connectivity.getLinkProperties(targetNetwork) }.getOrNull()
            ?: return null
        val ifaceName = linkProps.interfaceName ?: "net0"

        var localIpv4: String? = null
        var subnetCidr: String? = null
        for (la in linkProps.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                localIpv4 = addr.hostAddress
                subnetCidr = localIpv4?.let { SubnetCalculator.calculateSubnetCidr(it, la.prefixLength) }
                break
            }
        }

        val gatewayIp = linkProps.routes.firstOrNull { route ->
            route.isDefaultRoute && route.gateway is Inet4Address
        }?.gateway?.hostAddress ?: linkProps.routes.firstOrNull { it.gateway is Inet4Address }?.gateway?.hostAddress

        val transport = mapTransportType(targetCaps)
        val handle = runCatching { targetNetwork.networkHandle }.getOrNull()
        val (ssid, bssid, reason) = readWifiMetadata(handle, targetCaps, transport)
        val carrierName = if (transport == NetworkTransportType.CELLULAR) readCarrierName() else null
        val subKey = if (transport == NetworkTransportType.CELLULAR) readSubscriptionKey() else null
        val isValidated = targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val hasInternet = targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isMetered = !targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isConstrained = !targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED) &&
            isMetered && transport == NetworkTransportType.CELLULAR
        val isRoaming = !targetCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) ||
            (transport == NetworkTransportType.CELLULAR && (runCatching { telephonyManager?.isNetworkRoaming }.getOrNull() ?: false))
        val hotspotHostState = detectHotspotHostState()

        return ResolvedRoute(
            interfaceName = ifaceName,
            gatewayIp = gatewayIp,
            localIp = localIpv4,
            subnetCidr = subnetCidr,
            isVpnActive = isVpnActive,
            isMetered = isMetered,
            isConstrained = isConstrained,
            transportType = transport,
            ssid = ssid,
            bssid = bssid,
            physicalNetwork = physicalNetwork,
            carrierName = carrierName,
            networkHandle = handle,
            nameUnavailableReason = reason,
            isRoaming = isRoaming,
            isValidated = isValidated,
            hasInternet = hasInternet,
            subscriptionKey = subKey,
            hotspotHostState = hotspotHostState,
        )
    }

    @Suppress("DEPRECATION")
    private fun selectBestPhysicalNetwork(connectivity: ConnectivityManager): Network? {
        val candidates = runCatching { connectivity.allNetworks }.getOrNull()?.toList().orEmpty()
        return candidates
            .asSequence()
            .mapNotNull { net ->
                val c = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull()
                if (c == null || c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ) {
                    null
                } else {
                    val transportPriority = when {
                        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 50
                        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 40
                        Build.VERSION.SDK_INT >= 31 && c.hasTransport(NetworkCapabilities.TRANSPORT_USB) -> 30
                        c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 20
                        c.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> 10
                        else -> -1
                    }
                    if (transportPriority < 0) {
                        null
                    } else {
                        val validatedBonus = if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 100 else 0
                        net to (validatedBonus + transportPriority)
                    }
                }
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun mapTransportType(caps: NetworkCapabilities): NetworkTransportType = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportType.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportType.CELLULAR
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransportType.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> NetworkTransportType.BLUETOOTH_PAN
        Build.VERSION.SDK_INT >= 31 && caps.hasTransport(NetworkCapabilities.TRANSPORT_USB) ->
            NetworkTransportType.USB_TETHERED
        else -> NetworkTransportType.OTHER
    }

    private fun readSubscriptionKey(): String? = runCatching {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        val opCode = telephonyManager?.simOperator?.takeIf { it.isNotBlank() }
        when {
            subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID && opCode != null -> "sub${subId}_$opCode"
            subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID -> "sub$subId"
            else -> opCode
        }
    }.getOrNull()

    private fun detectHotspotHostState(): HotspotHostState {
        val apState = runCatching {
            val wm = wifiManager ?: return@runCatching null
            val m = wm.javaClass.getMethod("getWifiApState")
            (m.invoke(wm) as? Int)
        }.getOrNull()
        if (apState != null) {
            return if (apState == WIFI_AP_STATE_ENABLED || apState == WIFI_AP_STATE_ENABLING) {
                HotspotHostState.ACTIVE
            } else {
                HotspotHostState.INACTIVE
            }
        }
        val ifaceHotspot = runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            ifaces.any { nif ->
                nif.isUp && !nif.isLoopback &&
                    (nif.name.startsWith("ap") || nif.name.startsWith("swlan") || nif.name.startsWith("rndis"))
            }
        }.getOrDefault(false)
        return if (ifaceHotspot) HotspotHostState.ACTIVE else HotspotHostState.UNKNOWN
    }

    private companion object {
        const val WIFI_AP_STATE_ENABLING = 12
        const val WIFI_AP_STATE_ENABLED = 13
    }

    private fun readCarrierName(): String? {
        val rawOp = runCatching { telephonyManager?.networkOperatorName }.getOrNull()
        val cleanOp = SsidSanitizer.sanitizeCarrierName(rawOp)
        if (cleanOp != null) return cleanOp
        val rawSim = runCatching { telephonyManager?.simOperatorName }.getOrNull()
        return SsidSanitizer.sanitizeCarrierName(rawSim)
    }

    @Suppress("DEPRECATION")
    private fun readWifiMetadata(
        networkHandle: Long?,
        caps: NetworkCapabilities,
        transport: NetworkTransportType,
    ): Triple<String?, String?, NetworkNameAvailabilityReason> {
        if (transport != NetworkTransportType.WIFI) {
            return Triple(null, null, NetworkNameAvailabilityReason.NONE)
        }
        val callbackInfo = networkHandle?.let { wifiInfoByHandle[it] }
        val directInfo = if (Build.VERSION.SDK_INT >= 29 && caps.transportInfo is WifiInfo) {
            caps.transportInfo as WifiInfo
        } else {
            null
        }
        val hasPerm = hasLocationPermissionForSsid()
        val locEnabled = isLocationServicesEnabled()

        var cleanSsid = SsidSanitizer.sanitize(callbackInfo?.ssid)
            ?: SsidSanitizer.sanitize(directInfo?.ssid)
        var rawBssid = callbackInfo?.bssid ?: directInfo?.bssid

        if (cleanSsid == null && hasPerm && locEnabled) {
            val mgrInfo = runCatching { wifiManager?.connectionInfo }.getOrNull()
            if (mgrInfo != null && (mgrInfo.supplicantState == SupplicantState.COMPLETED || mgrInfo.networkId >= 0)) {
                cleanSsid = SsidSanitizer.sanitize(mgrInfo.ssid)
                if (rawBssid.isNullOrBlank() || rawBssid == "02:00:00:00:00:00") {
                    rawBssid = mgrInfo.bssid
                }
            }
        }

        val cleanBssid = rawBssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
        val reason = when {
            cleanSsid != null -> NetworkNameAvailabilityReason.NONE
            !hasPerm -> NetworkNameAvailabilityReason.PERMISSION_DENIED
            !locEnabled -> NetworkNameAvailabilityReason.LOCATION_SERVICES_DISABLED
            else -> NetworkNameAvailabilityReason.SYSTEM_REDACTED
        }
        return Triple(cleanSsid, cleanBssid, reason)
    }

    fun readActiveDnsServers(network: Network? = null): List<String> {
        val connectivity = cm ?: return emptyList()
        val target = network ?: runCatching { connectivity.activeNetwork }.getOrNull() ?: return emptyList()
        return runCatching {
            connectivity.getLinkProperties(target)?.dnsServers?.mapNotNull { it.hostAddress }
        }.getOrNull() ?: emptyList()
    }
}

@Singleton
class AndroidNetworkIdentifier constructor(
    private val routeSource: RouteIdentitySource,
) {
    @Inject
    constructor(routeResolver: AndroidRouteResolver) : this(routeResolver as RouteIdentitySource)

    private val classifier = HotspotClassifier()
    private val _currentIdentity = MutableStateFlow<NetworkIdentity?>(null)
    val currentIdentity: StateFlow<NetworkIdentity?> = _currentIdentity.asStateFlow()

    private val _currentSnapshot = MutableStateFlow(disconnectedSnapshot())
    val currentSnapshot: StateFlow<NetworkSnapshot> = _currentSnapshot.asStateFlow()

    fun refreshFromSystem(
        userOverrideHotspot: Boolean? = null,
        userFriendlyName: String? = null,
        measurementSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
        measurementQuality: MeasurementQuality = MeasurementQuality.UNAVAILABLE,
    ): NetworkIdentity? = identifyCurrentNetwork(
        userOverrideHotspot = userOverrideHotspot,
        userFriendlyName = userFriendlyName,
        measurementSource = measurementSource,
        measurementQuality = measurementQuality,
    )

    fun identifyCurrentNetwork(
        userOverrideHotspot: Boolean? = null,
        userFriendlyName: String? = null,
        measurementSource: MeasurementSource = MeasurementSource.UNAVAILABLE,
        measurementQuality: MeasurementQuality = MeasurementQuality.UNAVAILABLE,
    ): NetworkIdentity? {
        val route = routeSource.resolveCurrentRoute()
        if (route == null) {
            _currentIdentity.value = null
            _currentSnapshot.value = disconnectedSnapshot()
            return null
        }

        val sanitizedSsid = if (route.transportType == NetworkTransportType.WIFI) {
            SsidSanitizer.sanitize(route.ssid)
        } else {
            null
        }
        val cleanCarrier = SsidSanitizer.sanitizeCarrierName(route.carrierName)

        val layered = NetworkFingerprintCalculator.computeLayeredIdentity(
            transportType = route.transportType,
            bssidOrGatewayMac = route.bssid,
            ssid = sanitizedSsid,
            carrierName = cleanCarrier,
            subscriptionKey = route.subscriptionKey,
            gatewayIp = route.gatewayIp,
            subnetCidr = route.subnetCidr,
            interfaceName = route.interfaceName,
        )

        val classification = classifier.classify(
            HotspotEnvironmentSnapshot(
                isMetered = route.isMetered,
                isConstrained = route.isConstrained,
                interfaceName = route.interfaceName,
                transportHint = route.transportType,
                isBluetoothPan = route.transportType == NetworkTransportType.BLUETOOTH_PAN,
                isUsbTethered = route.transportType == NetworkTransportType.USB_TETHERED,
                isCellular = route.transportType == NetworkTransportType.CELLULAR,
                gatewayIp = route.gatewayIp,
                subnetCidr = route.subnetCidr,
                ssid = sanitizedSsid,
                userOverride = userOverrideHotspot,
            )
        )

        val connectionType = when {
            route.isVpnActive && route.physicalNetwork == null && route.transportType == NetworkTransportType.OTHER ->
                ConnectionType.VPN_ONLY
            route.hotspotHostState == HotspotHostState.ACTIVE && route.transportType == NetworkTransportType.OTHER ->
                ConnectionType.HOTSPOT_HOST
            else -> ConnectionType.fromTransport(
                transportType = classification.transportType,
                isHotspotClient = classification.isHotspot,
                isHotspotHost = false,
                hasNetwork = true,
            )
        }

        val baseIdentity = NetworkIdentity(
            fingerprintId = layered.fingerprintId,
            gatewayMac = route.bssid,
            gatewayIp = route.gatewayIp,
            subnetCidr = route.subnetCidr,
            interfaceName = route.interfaceName,
            transportType = classification.transportType,
            ssid = sanitizedSsid,
            carrierName = cleanCarrier,
            isHotspot = classification.isHotspot,
            confidence = classification.confidence,
            score = classification.score,
            detectionReasons = classification.reasons,
            userFriendlyName = userFriendlyName,
            userOverrideHotspot = userOverrideHotspot,
            nameUnavailableReason = route.nameUnavailableReason,
            connectionType = connectionType,
            isVpnActive = route.isVpnActive,
            isMetered = route.isMetered,
            isRoaming = route.isRoaming,
            isValidated = route.isValidated,
            hotspotHostState = route.hotspotHostState,
            identitySource = layered.identitySource,
            identityConfidence = layered.identityConfidence,
            measurementSource = measurementSource,
            measurementQuality = measurementQuality,
        )
        val resolved = baseIdentity.copy(displayName = NetworkDisplayNameResolver.resolve(baseIdentity))
        _currentIdentity.value = resolved
        _currentSnapshot.value = resolved.toSnapshot(
            localIp = route.localIp,
            networkHandle = route.networkHandle,
            hasInternet = route.hasInternet,
        )
        return resolved
    }

    private fun disconnectedSnapshot(): NetworkSnapshot = NetworkSnapshot(
        stableIdentityId = null,
        displayName = "Disconnected",
        connectionType = ConnectionType.DISCONNECTED,
        underlyingTransport = null,
        hasInternet = false,
        nameUnavailableReason = NetworkNameAvailabilityReason.UNAVAILABLE,
        measurementSource = MeasurementSource.UNAVAILABLE,
        measurementQuality = MeasurementQuality.UNAVAILABLE,
    )
}

@Singleton
class AndroidPerAppTrafficMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val statsManager: NetworkStatsManager? =
        context.getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
    private val appOps: AppOpsManager? =
        context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
    private val pm = context.packageManager
    private val labelCache = LinkedHashMap<Int, Pair<String, String>>(128, 0.75f, true)
    private val baselineUidBytes = mutableMapOf<Int, Pair<Long, Long>>()
    private var lastSampleMs = 0L

    fun hasUsageStatsPermission(): Boolean {
        val ops = appOps ?: return false
        return runCatching {
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    fun resolveAppMetadata(uid: Int): Pair<String, String> {
        synchronized(labelCache) {
            labelCache[uid]?.let { return it }
            if (labelCache.size > 1024) labelCache.clear()
        }
        val pkgs = pm.getPackagesForUid(uid)
        val pkgName = pkgs?.firstOrNull() ?: "uid.$uid"
        val display = runCatching {
            val ai = pm.getApplicationInfo(pkgName, 0)
            pm.getApplicationLabel(ai).toString()
        }.getOrDefault(pkgName)
        val result = pkgName to display
        synchronized(labelCache) { labelCache[uid] = result }
        return result
    }

    @Suppress("DEPRECATION")
    suspend fun sampleLiveApps(
        isCellular: Boolean,
        pausedPackages: Set<String>,
        rulePackages: Set<String>,
        vpnUidTotals: Map<Int, Pair<Long, Long>> = emptyMap(),
    ): List<LiveAppTraffic> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val startMs = (now - 86_400_000L).coerceAtLeast(0L)
        val uidTotals = mutableMapOf<Int, Pair<Long, Long>>()

        val mgr = statsManager
        if (mgr != null && hasUsageStatsPermission()) {
            val netType = if (isCellular) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI
            runCatching {
                val stats = mgr.querySummary(netType, null, startMs, now)
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    val uid = bucket.uid
                    if (uid < Process.FIRST_APPLICATION_UID && uid !in vpnUidTotals) continue
                    val prev = uidTotals[uid] ?: (0L to 0L)
                    uidTotals[uid] = (prev.first + bucket.rxBytes) to (prev.second + bucket.txBytes)
                }
                stats.close()
            }
        }

        // Fuse live VPN UID counters for instant 1Hz resolution
        for ((uid, pair) in vpnUidTotals) {
            val existing = uidTotals[uid]
            if (existing == null) {
                uidTotals[uid] = pair
            } else {
                uidTotals[uid] = maxOf(existing.first, pair.first) to maxOf(existing.second, pair.second)
            }
        }

        val elapsedSec = if (lastSampleMs > 0L) ((now - lastSampleMs) / 1000.0).coerceAtLeast(0.5) else 1.0
        val result = mutableListOf<LiveAppTraffic>()
        for ((uid, curr) in uidTotals) {
            val prev = baselineUidBytes[uid]
            val deltaIn = if (prev != null && curr.first >= prev.first) curr.first - prev.first else 0L
            val deltaOut = if (prev != null && curr.second >= prev.second) curr.second - prev.second else 0L
            baselineUidBytes[uid] = curr

            val (pkgId, label) = resolveAppMetadata(uid)
            result += LiveAppTraffic(
                appId = pkgId,
                displayName = label,
                uid = uid,
                downloadRateBps = deltaIn / elapsedSec,
                uploadRateBps = deltaOut / elapsedSec,
                sessionBytesIn = curr.first,
                sessionBytesOut = curr.second,
                isPaused = pkgId in pausedPackages,
                hasActiveRule = pkgId in rulePackages,
            )
        }
        lastSampleMs = now
        result.sortedWith(
            compareByDescending<LiveAppTraffic> { it.downloadRateBps + it.uploadRateBps }
                .thenByDescending { it.sessionBytesIn + it.sessionBytesOut }
        )
    }
}

data class RouterTrafficCounters(
    val bytesReceived: Long,
    val bytesSent: Long,
    val controlUrl: String,
    val serviceType: String,
    val isMonthlyCounter: Boolean = false,
)

@Singleton
class UPnPRouterTrafficProbe @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val failedDiscoveryUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .connectTimeout(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
        .readTimeout(4000, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

    suspend fun probeGateway(
        gatewayIp: String,
        cachedControlUrl: String? = null,
        cachedServiceType: String? = null,
    ): RouterTrafficCounters? = withContext(Dispatchers.IO) {
        if (!PrivateIpGuard.isPrivateLocalIPv4(gatewayIp)) return@withContext null

        if (!cachedControlUrl.isNullOrBlank() && !cachedServiceType.isNullOrBlank()) {
            val fast = fetchCounters(cachedControlUrl, cachedServiceType)
            if (fast != null) {
                failedDiscoveryUntilMs.remove(gatewayIp)
                return@withContext fast
            }
        }

        val until = failedDiscoveryUntilMs[gatewayIp] ?: 0L
        if (cachedControlUrl == null && System.currentTimeMillis() < until) return@withContext null

        val descUrls = discoverSsdpDescriptionUrls(gatewayIp) + listOf(
            "http://$gatewayIp:1900/igd.xml",
            "http://$gatewayIp:5000/rootDesc.xml",
            "http://$gatewayIp:49152/igd.xml",
            "http://$gatewayIp:5431/dyndev/uuid:0000e068-20a0-00e0-20a0-48a8000808e0",
            "http://$gatewayIp:2869/upnphost/udhisapi.dll?content=uuid:root",
        )
        for (descUrl in descUrls.distinct()) {
            val xml = fetchString(descUrl) ?: continue
            val parsed = parseDeviceDescriptionXml(xml, descUrl) ?: continue
            val counters = fetchCounters(parsed.first, parsed.second)
            if (counters != null) {
                failedDiscoveryUntilMs.remove(gatewayIp)
                return@withContext counters
            }
        }

        // Unauthenticated Huawei HiLink fallback
        for (path in listOf("/api/monitoring/month_statistics", "/api/monitoring/traffic-statistics")) {
            val url = "http://$gatewayIp$path"
            val xml = fetchString(url) ?: continue
            val parsed = parseHiLinkTrafficXml(xml) ?: continue
            failedDiscoveryUntilMs.remove(gatewayIp)
            return@withContext RouterTrafficCounters(
                bytesReceived = parsed.first,
                bytesSent = parsed.second,
                controlUrl = url,
                serviceType = "HiLinkTrafficAPI",
                isMonthlyCounter = path.contains("month_statistics"),
            )
        }

        if (cachedControlUrl == null) {
            failedDiscoveryUntilMs[gatewayIp] = System.currentTimeMillis() + 600_000L
        }
        null
    }

    private fun fetchCounters(controlUrl: String, serviceType: String): RouterTrafficCounters? {
        if (serviceType == "HiLinkTrafficAPI") {
            val xml = fetchString(controlUrl) ?: return null
            val parsed = parseHiLinkTrafficXml(xml) ?: return null
            return RouterTrafficCounters(parsed.first, parsed.second, controlUrl, serviceType, controlUrl.contains("month_statistics"))
        }
        val rx = querySoapCounter(controlUrl, serviceType, "GetTotalBytesReceived", "NewTotalBytesReceived") ?: return null
        val tx = querySoapCounter(controlUrl, serviceType, "GetTotalBytesSent", "NewTotalBytesSent") ?: return null
        return RouterTrafficCounters(rx, tx, controlUrl, serviceType)
    }

    private fun querySoapCounter(controlUrl: String, serviceType: String, action: String, responseTag: String): Long? {
        val envelope = """
            <?xml version="1.0"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body><u:$action xmlns:u="$serviceType"></u:$action></s:Body>
            </s:Envelope>
        """.trimIndent()
        val req = Request.Builder()
            .url(controlUrl)
            .post(envelope.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
            .header("SOAPAction", "\"$serviceType#$action\"")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val xml = resp.body?.string() ?: return@use null
                extractXmlTag(xml, responseTag)?.toLongOrNull()
            }
        }.getOrNull()
    }

    private fun fetchString(url: String): String? = runCatching {
        httpClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }.getOrNull()

    private suspend fun discoverSsdpDescriptionUrls(gatewayIp: String): List<String> = withTimeoutOrNull(1300L) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return@withTimeoutOrNull emptyList()
        val lock = wifi.createMulticastLock("nm-ssdp-lock").apply { setReferenceCounted(false) }
        val found = mutableListOf<String>()
        try {
            lock.acquire()
            runCatching {
                val payload = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                        "HOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\n" +
                        "MX: 1\r\n" +
                        "ST: urn:schemas-upnp-org:service:WANCommonInterfaceConfig:1\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
                DatagramSocket().use { socket ->
                    socket.soTimeout = 1000
                    for (ip in listOf(gatewayIp, "239.255.255.250")) {
                        socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(ip), 1900))
                    }
                    val buf = ByteArray(4096)
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val msg = String(buf, 0, pkt.length, Charsets.UTF_8)
                    for (line in msg.split("\r\n")) {
                        if (line.trim().lowercase().startsWith("location:")) {
                            val loc = line.substringAfter(':').trim()
                            val host = runCatching { URI(loc).host }.getOrNull()
                            if (host == null || PrivateIpGuard.isPrivateLocalIPv4(host)) {
                                found += loc
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { if (lock.isHeld) lock.release() }
        }
        found
    } ?: emptyList()

    companion object {
        fun computeMonotonicDelta(previous: Long?, current: Long): Long {
            previous ?: return 0L
            if (current >= previous) return current - previous
            val uint32Max = 0xFFFF_FFFFL
            return if (previous in 3_500_000_000L..uint32Max) {
                (uint32Max + 1L - previous) + current
            } else {
                current
            }
        }

        fun parseHiLinkTrafficXml(xml: String): Pair<Long, Long>? {
            val md = extractXmlTag(xml, "CurrentMonthDownload")?.toLongOrNull()
            val mu = extractXmlTag(xml, "CurrentMonthUpload")?.toLongOrNull()
            if (md != null && mu != null) return md to mu
            val td = extractXmlTag(xml, "TotalDownload")?.toLongOrNull()
            val tu = extractXmlTag(xml, "TotalUpload")?.toLongOrNull()
            return if (td != null && tu != null) td to tu else null
        }

        fun parseDeviceDescriptionXml(xml: String, baseUrl: String): Pair<String, String>? {
            val serviceRegex = Regex("<service\\b[^>]*>(.*?)</service>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            val resolvedMatch = serviceRegex.findAll(xml).firstNotNullOfOrNull { m ->
                val block = m.groupValues[1]
                val svcType = extractXmlTag(block, "serviceType")
                val rawCtrl = extractXmlTag(block, "controlURL")
                val resolved = if (svcType != null && svcType.contains("WANCommonInterfaceConfig:") && rawCtrl != null) {
                    runCatching { URI(baseUrl).resolve(rawCtrl).toString() }.getOrNull()
                } else {
                    null
                }
                if (resolved != null && svcType != null) resolved to svcType else null
            }
            return resolvedMatch
        }

        private fun extractXmlTag(xml: String, tagName: String): String? {
            val esc = Regex.escape(tagName)
            val re = Regex("<(?:[A-Za-z0-9_]+:)?$esc\\b[^>]*>(.*?)</(?:[A-Za-z0-9_]+:)?$esc>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            return re.find(xml)?.groupValues?.get(1)?.trim()
        }
    }
}
