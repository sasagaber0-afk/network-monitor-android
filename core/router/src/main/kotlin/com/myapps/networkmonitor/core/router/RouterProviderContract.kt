package com.myapps.networkmonitor.core.router

import android.net.Network
import com.myapps.networkmonitor.core.model.PrivateIpGuard
import com.myapps.networkmonitor.core.model.RouterTelemetrySnapshot
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

enum class RouterCapability {
    DEVICE_LIST,
    DEVICE_TRAFFIC,
    DEVICE_BLOCK,
    SIGNAL_METRICS,
    BAND_MODE,
    DNS_FILTER,
    DHCP_CONFIG,
    SMS_INBOX,
    QUOTA_STATS,
    REBOOT,
    ANTENNA_MODE,
}

enum class RouterSupportState {
    SUPPORTED_HILINK,
    LIMITED_GENERIC_GATEWAY,
    UNSUPPORTED_GATEWAY,
    DISCONNECTED,
}

data class GenericRouterInfo(
    val gatewayIp: String? = null,
    val providerId: String = "none",
    val vendorName: String = "Unknown",
    val modelName: String = "Router",
    val firmwareVersion: String? = null,
    val connectionStatus: String = "Unavailable",
    val wanIp: String? = null,
    val connectedDeviceCount: Int? = null,
    val supportState: RouterSupportState = RouterSupportState.UNSUPPORTED_GATEWAY,
    val capabilities: Set<RouterCapability> = emptySet(),
    val rawTelemetry: RouterTelemetrySnapshot? = null,
    val unavailableReason: String? = null,
) {
    val isHuaweiHiLink: Boolean get() = supportState == RouterSupportState.SUPPORTED_HILINK
    fun hasCapability(capability: RouterCapability): Boolean = capability in capabilities
}

interface RouterProviderAdapter {
    val providerId: String
    suspend fun fetchRouterInfo(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        adminUsername: String = "admin",
        adminPassword: String? = null,
        wifiNetwork: Network? = null,
    ): GenericRouterInfo?
}

@Singleton
class HuaweiHiLinkRouterAdapter @Inject constructor(
    private val hiLinkClient: HuaweiHiLinkClient,
) : RouterProviderAdapter {
    override val providerId: String = "huawei_hilink"

    override suspend fun fetchRouterInfo(
        gatewayIp: String,
        routerKey: String,
        adminUsername: String,
        adminPassword: String?,
        wifiNetwork: Network?,
    ): GenericRouterInfo? {
        val telemetry = hiLinkClient.fetchTelemetry(
            gatewayIp = gatewayIp,
            routerKey = routerKey,
            adminUsername = adminUsername,
            adminPassword = adminPassword,
            wifiNetwork = wifiNetwork,
        ) ?: return null

        val caps = buildSet {
            add(RouterCapability.SIGNAL_METRICS)
            add(RouterCapability.QUOTA_STATS)
            add(RouterCapability.DEVICE_LIST)
            add(RouterCapability.DEVICE_TRAFFIC)
            add(RouterCapability.DEVICE_BLOCK)
            add(RouterCapability.BAND_MODE)
            add(RouterCapability.DNS_FILTER)
            add(RouterCapability.DHCP_CONFIG)
            add(RouterCapability.SMS_INBOX)
            add(RouterCapability.REBOOT)
            add(RouterCapability.ANTENNA_MODE)
        }

        return GenericRouterInfo(
            gatewayIp = telemetry.gatewayIp,
            providerId = providerId,
            vendorName = "Huawei",
            modelName = telemetry.modelName,
            firmwareVersion = telemetry.softwareVersion ?: telemetry.hardwareVersion,
            connectionStatus = telemetry.connectionStatus,
            wanIp = telemetry.wanIp,
            connectedDeviceCount = telemetry.wifiClientCount.takeIf { it > 0 } ?: telemetry.devices.size,
            supportState = RouterSupportState.SUPPORTED_HILINK,
            capabilities = caps,
            rawTelemetry = telemetry,
            unavailableReason = null,
        )
    }
}

@Singleton
class GenericGatewayRouterAdapter @Inject constructor(
    private val httpFactory: DirectHttpClientFactory,
) : RouterProviderAdapter {
    override val providerId: String = "generic_gateway"
    private val testBaseUrls = ConcurrentHashMap<String, String>()
    private val titleRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun registerTestBaseUrl(gatewayIp: String, baseUrl: String) {
        testBaseUrls[gatewayIp] = baseUrl.trimEnd('/')
    }

    override suspend fun fetchRouterInfo(
        gatewayIp: String,
        routerKey: String,
        adminUsername: String,
        adminPassword: String?,
        wifiNetwork: Network?,
    ): GenericRouterInfo? = withContext(Dispatchers.IO) {
        val baseUrl = testBaseUrls[gatewayIp]
            ?: if (PrivateIpGuard.isPrivateLocalIPv4(gatewayIp)) "http://$gatewayIp" else return@withContext null

        val probe = runCatching {
            val client = httpFactory.buildLanRouterClient(wifiNetwork)
            val req = Request.Builder().url(baseUrl).get().build()
            client.newCall(req).execute().use { resp ->
                val server = resp.header("Server")?.trim()?.takeIf { it.isNotEmpty() }
                val body = resp.body?.string()?.take(16_384).orEmpty()
                val title = titleRegex.find(body)?.groupValues?.getOrNull(1)
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && !it.equals("Router", ignoreCase = true) }
                Triple(resp.code, server, title)
            }
        }.getOrNull()

        if (probe == null) {
            return@withContext GenericRouterInfo(
                gatewayIp = gatewayIp,
                providerId = providerId,
                vendorName = "Generic",
                modelName = "Gateway ($gatewayIp)",
                connectionStatus = "LAN Gateway",
                supportState = RouterSupportState.UNSUPPORTED_GATEWAY,
                capabilities = emptySet(),
                unavailableReason = "Router telemetry is unavailable for this gateway ($gatewayIp).",
            )
        }

        val (statusCode, serverHeader, pageTitle) = probe
        val vendor = inferVendor(pageTitle, serverHeader)
        GenericRouterInfo(
            gatewayIp = gatewayIp,
            providerId = providerId,
            vendorName = vendor,
            modelName = pageTitle ?: "$vendor Gateway",
            firmwareVersion = serverHeader,
            connectionStatus = "HTTP $statusCode Reachable",
            supportState = RouterSupportState.LIMITED_GENERIC_GATEWAY,
            capabilities = emptySet(),
            unavailableReason = "Connected gateway does not expose Huawei HiLink telemetry or remote device controls.",
        )
    }

    private fun inferVendor(title: String?, server: String?): String {
        val text = listOfNotNull(title, server).joinToString(" ").lowercase()
        return when {
            "tp-link" in text || "tplink" in text -> "TP-Link"
            "asus" in text -> "ASUS"
            "netgear" in text -> "NETGEAR"
            "mikrotik" in text -> "MikroTik"
            "zte" in text -> "ZTE"
            "nokia" in text -> "Nokia"
            "d-link" in text || "dlink" in text -> "D-Link"
            "tenda" in text -> "Tenda"
            "openwrt" in text || "luci" in text -> "OpenWrt"
            else -> "Generic"
        }
    }
}

@Singleton
class RouterProviderRegistry @Inject constructor(
    private val huaweiAdapter: HuaweiHiLinkRouterAdapter,
    private val genericAdapter: GenericGatewayRouterAdapter,
) {
    suspend fun fetchRouterInfo(
        gatewayIp: String?,
        routerKey: String? = gatewayIp,
        adminUsername: String = "admin",
        adminPassword: String? = null,
        wifiNetwork: Network? = null,
    ): GenericRouterInfo {
        val cleanIp = gatewayIp?.trim()?.takeIf { it.isNotEmpty() }
            ?: return GenericRouterInfo(
                supportState = RouterSupportState.DISCONNECTED,
                unavailableReason = "No active local router gateway.",
            )

        val key = routerKey ?: cleanIp
        val huaweiInfo = huaweiAdapter.fetchRouterInfo(
            gatewayIp = cleanIp,
            routerKey = key,
            adminUsername = adminUsername,
            adminPassword = adminPassword,
            wifiNetwork = wifiNetwork,
        )
        if (huaweiInfo != null) return huaweiInfo

        return genericAdapter.fetchRouterInfo(
            gatewayIp = cleanIp,
            routerKey = key,
            adminUsername = adminUsername,
            adminPassword = adminPassword,
            wifiNetwork = wifiNetwork,
        ) ?: GenericRouterInfo(
            gatewayIp = cleanIp,
            supportState = RouterSupportState.UNSUPPORTED_GATEWAY,
            unavailableReason = "Gateway $cleanIp is not a private LAN router address.",
        )
    }
}
