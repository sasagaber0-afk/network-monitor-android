package com.myapps.networkmonitor.core.router

import android.net.Network
import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.DOH_BYPASS_IPS
import com.myapps.networkmonitor.core.model.MacAddressUtils
import com.myapps.networkmonitor.core.model.PrivateIpGuard
import com.myapps.networkmonitor.core.model.RouterAntennaMode
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterPerDeviceSiteBlock
import com.myapps.networkmonitor.core.model.RouterSMSMessage
import com.myapps.networkmonitor.core.model.RouterStaticDhcpLease
import com.myapps.networkmonitor.core.model.RouterTelemetrySnapshot
import com.myapps.networkmonitor.core.network.CleanBrowsingVerificationResult
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import com.myapps.networkmonitor.core.network.UdpDnsResolver
import com.myapps.networkmonitor.core.security.SecretVault
import com.myapps.networkmonitor.core.security.TinkSecretVault
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private data class GatewaySessionState(
    var sessionCookie: String? = null,
    var requestToken: String? = null,
    var authFailureCount: Int = 0,
    var circuitOpenUntilMs: Long = 0L,
)

private data class HttpXmlResponse(
    val xml: String?,
    val errorCode: String?,
    val headers: okhttp3.Headers? = null,
)

@Singleton
class HuaweiHiLinkClient @Inject constructor(
    private val httpFactory: DirectHttpClientFactory,
    private val udpDnsResolver: UdpDnsResolver,
    private val secretVault: SecretVault,
) {
    private val sessions = ConcurrentHashMap<String, GatewaySessionState>()
    private val sessionLocks = ConcurrentHashMap<String, Mutex>()
    private val clientCacheLock = Any()
    private var cachedNetworkKey: String? = null
    private var cachedClient: OkHttpClient? = null
    private val testBaseUrls = ConcurrentHashMap<String, String>()

    /** For unit tests using MockWebServer against an arbitrary local port without lowering production SSRF guards. */
    fun registerTestBaseUrl(gatewayIp: String, baseUrl: String) {
        testBaseUrls[gatewayIp] = baseUrl.trimEnd('/')
    }

    private fun resolveBaseUrl(gatewayIp: String): String? {
        testBaseUrls[gatewayIp]?.let { return it }
        return if (PrivateIpGuard.isPrivateLocalIPv4(gatewayIp)) "http://$gatewayIp" else null
    }

    private fun lockFor(key: String): Mutex = sessionLocks.getOrPut(key) { Mutex() }

    private fun clientFor(wifiNetwork: Network?): OkHttpClient {
        val key = wifiNetwork?.toString() ?: "default"
        synchronized(clientCacheLock) {
            val existing = cachedClient
            if (existing != null && cachedNetworkKey == key) return existing
            existing?.let { old ->
                runCatching { old.connectionPool.evictAll() }
                runCatching { old.dispatcher.executorService.shutdown() }
            }
            val created = httpFactory.buildLanRouterClient(wifiNetwork)
            cachedNetworkKey = key
            cachedClient = created
            return created
        }
    }

    suspend fun fetchTelemetry(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        adminUsername: String = "admin",
        adminPassword: String? = null,
        wifiNetwork: Network? = null,
    ): RouterTelemetrySnapshot? = withContext(Dispatchers.IO) {
        if (resolveBaseUrl(gatewayIp) == null) return@withContext null

        val password = adminPassword ?: secretVault.getSecret(TinkSecretVault.routerPasswordKey(routerKey))

        val baseSnap = coroutineScope {
            val m = async { fetchXml(gatewayIp, routerKey, "/api/monitoring/month_statistics", wifiNetwork) }
            val t = async { fetchXml(gatewayIp, routerKey, "/api/monitoring/traffic-statistics", wifiNetwork) }
            val s = async { fetchXml(gatewayIp, routerKey, "/api/monitoring/status", wifiNetwork) }
            val b = async { fetchXml(gatewayIp, routerKey, "/api/device/basic_information", wifiNetwork) }
            val p = async { fetchXml(gatewayIp, routerKey, "/api/net/current-plmn", wifiNetwork) }
            val sd = async { fetchXml(gatewayIp, routerKey, "/api/monitoring/start_date", wifiNetwork) }
            val n = async { fetchXml(gatewayIp, routerKey, "/api/monitoring/check-notifications", wifiNetwork) }
            val ds = async { fetchXml(gatewayIp, routerKey, "/api/dialup/mobile-dataswitch", wifiNetwork) }
            Octet(m.await(), t.await(), s.await(), b.await(), p.await(), sd.await(), n.await(), ds.await())
        }

        val month = baseSnap.a.xml?.let(HuaweiXmlCodec::parseMonthStatisticsXml)
        val traffic = baseSnap.b.xml?.let(HuaweiXmlCodec::parseTrafficStatisticsXml)
        val status = baseSnap.c.xml?.let(HuaweiXmlCodec::parseMonitoringStatusXml)
        val basic = baseSnap.d.xml?.let(HuaweiXmlCodec::parseBasicInformationXml)
        val plmn = baseSnap.e.xml?.let(HuaweiXmlCodec::parsePlmnXml)
        val startDate = baseSnap.f.xml?.let(HuaweiXmlCodec::parseStartDateXml)
        val unread = baseSnap.g.xml?.let(HuaweiXmlCodec::parseNotificationsUnread)
        val mobileDataOn = baseSnap.h.xml?.let { HuaweiXmlCodec.parseXmlTag(it, "dataswitch") != "0" } ?: true

        if (month == null && traffic == null && status == null && basic == null) {
            return@withContext null
        }

        var detail = fetchAuthenticatedDetails(gatewayIp, routerKey, wifiNetwork)
        val needsLogin = (detail.devInfoError == "100003" || detail.signalError == "100003") &&
            detail.devInfo == null && detail.signal == null
        if (needsLogin && !password.isNullOrEmpty()) {
            val auth = authenticateIfNeeded(gatewayIp, routerKey, adminUsername, password, wifiNetwork)
            if (auth.isSuccess) {
                detail = fetchAuthenticatedDetails(gatewayIp, routerKey, wifiNetwork)
            }
        }

        val model = basic?.marketingName ?: basic?.deviceName ?: detail.devInfo?.deviceName ?: "Huawei HiLink"
        val carrier = plmn?.fullName ?: plmn?.shortName
        val netLabel = HuaweiXmlCodec.networkTypeDescription(status?.networkTypeEx, status?.networkType, plmn?.rat)
        val connDesc = HuaweiXmlCodec.connectionStatusDescription(status?.connectionStatus)
        val antennaMode = detail.antennaSetXml?.let { HuaweiXmlCodec.parseXmlTag(it, "antennasettype") }
            ?.let { code -> RouterAntennaMode.entries.firstOrNull { it.wireCode == code } }
            ?: RouterAntennaMode.AUTO

        val primaryDns = detail.dhcp?.primaryDns?.ifEmpty { status?.primaryDns.orEmpty() }
            ?: status?.primaryDns.orEmpty()
        val secondaryDns = detail.dhcp?.secondaryDns?.ifEmpty { status?.secondaryDns.orEmpty() }
            ?: status?.secondaryDns.orEmpty()

        RouterTelemetrySnapshot(
            gatewayIp = gatewayIp,
            modelName = model,
            carrierName = carrier,
            connectionStatus = connDesc,
            networkTypeLabel = netLabel,
            signalBars = status?.signalIcon ?: 0,
            maxSignalBars = status?.maxSignal ?: 5,
            rsrpDbm = detail.signal?.rsrpDbm,
            rsrqDb = detail.signal?.rsrqDb,
            sinrDb = detail.signal?.sinrDb,
            rssiDbm = detail.signal?.rssiDbm,
            band = detail.signal?.band,
            dlBandwidth = detail.signal?.dlBandwidth,
            ulBandwidth = detail.signal?.ulBandwidth,
            cellId = detail.signal?.cellId,
            enodebId = detail.signal?.enodebId,
            pci = detail.signal?.pci,
            earfcn = detail.signal?.earfcn,
            txPower = detail.signal?.txPower,
            wanIp = detail.devInfo?.wanIpAddress,
            imei = detail.devInfo?.imei,
            hardwareVersion = detail.devInfo?.hardwareVersion,
            softwareVersion = detail.devInfo?.softwareVersion,
            todayUsedBytes = month?.currentDayUsed ?: 0L,
            monthDownloadBytes = month?.monthDownload ?: 0L,
            monthUploadBytes = month?.monthUpload ?: 0L,
            monthTotalBytes = (month?.monthDownload ?: 0L) + (month?.monthUpload ?: 0L),
            currentDownloadRateBps = traffic?.currentDownloadRate ?: 0L,
            currentUploadRateBps = traffic?.currentUploadRate ?: 0L,
            sessionDurationSec = traffic?.currentConnectTime ?: 0L,
            totalConnectTimeSec = traffic?.totalConnectTime ?: 0L,
            wifiClientCount = status?.currentWifiUser ?: detail.devices.count { it.isActive },
            unreadSmsCount = unread ?: 0,
            mobileDataEnabled = mobileDataOn,
            primaryDns = primaryDns,
            secondaryDns = secondaryDns,
            routerStartDay = startDate?.startDay,
            routerMonthLimitBytes = startDate?.dataLimitBytes,
            routerAlertThresholdPct = startDate?.monthThresholdPercent,
            routerAutoCutoffData = startDate?.autoTurnOffData ?: false,
            antennaMode = antennaMode,
            antenna1Inserted = detail.antennaTypeXml?.let { HuaweiXmlCodec.parseXmlTag(it, "antenna1insertstatus") == "1" } ?: false,
            antenna2Inserted = detail.antennaTypeXml?.let { HuaweiXmlCodec.parseXmlTag(it, "antenna2insertstatus") == "1" } ?: false,
            isAuthenticated = detail.devInfo != null || detail.signal != null,
            devices = detail.devices,
        )
    }

    private data class DetailSnapshot(
        val devInfo: DeviceInformationParsed?,
        val signal: DeviceSignalParsed?,
        val devInfoError: String?,
        val signalError: String?,
        val dhcp: RouterDHCPSettings?,
        val devices: List<com.myapps.networkmonitor.core.model.RouterConnectedDevice>,
        val antennaSetXml: String?,
        val antennaTypeXml: String?,
    )

    private suspend fun fetchAuthenticatedDetails(
        gatewayIp: String,
        routerKey: String,
        wifiNetwork: Network?,
    ): DetailSnapshot = coroutineScope {
        val devInfoT = async { fetchXml(gatewayIp, routerKey, "/api/device/information", wifiNetwork) }
        val signalT = async { fetchXml(gatewayIp, routerKey, "/api/device/signal", wifiNetwork) }
        val wlanT = async { fetchXml(gatewayIp, routerKey, "/api/wlan/host-list", wifiNetwork) }
        val sysHostT = async { fetchXml(gatewayIp, routerKey, "/api/system/HostInfo", wifiNetwork) }
        val macT = async { fetchXml(gatewayIp, routerKey, "/api/wlan/multi-macfilter-settings", wifiNetwork) }
        val secMacT = async { fetchXml(gatewayIp, routerKey, "/api/security/mac-filter", wifiNetwork) }
        val dhcpT = async { fetchXml(gatewayIp, routerKey, "/api/dhcp/settings", wifiNetwork) }
        val staticT = async { fetchXml(gatewayIp, routerKey, "/api/dhcp/static-addr-info", wifiNetwork) }
        val antSetT = async { fetchXml(gatewayIp, routerKey, "/api/device/antenna_set_type", wifiNetwork) }
        val antTypeT = async { fetchXml(gatewayIp, routerKey, "/api/device/antenna_type_status", wifiNetwork) }

        val devInfoRes = devInfoT.await()
        val signalRes = signalT.await()
        val wlanRes = wlanT.await()
        val sysHostRes = sysHostT.await()
        val macRes = macT.await()
        val secMacRes = secMacT.await()
        val dhcpRes = dhcpT.await()
        val staticRes = staticT.await()

        val wlanHosts = if (wlanRes.errorCode == null && wlanRes.xml != null) HuaweiXmlCodec.parseHostListXml(wlanRes.xml) else emptyList()
        var lanHosts = if (sysHostRes.errorCode == null && sysHostRes.xml != null) HuaweiXmlCodec.parseLanHostInfo(sysHostRes.xml) else emptyList()
        if (lanHosts.isEmpty() && devInfoRes.errorCode != "100003") {
            val legacy = fetchXml(gatewayIp, routerKey, "/api/lan/HostInfo", wifiNetwork)
            if (legacy.errorCode == null && legacy.xml != null) {
                lanHosts = HuaweiXmlCodec.parseLanHostInfo(legacy.xml)
            }
        }

        val blockedMacs = linkedSetOf<String>()
        if (macRes.errorCode == null && macRes.xml != null) blockedMacs += HuaweiXmlCodec.parseMacFilterBlacklistXml(macRes.xml)
        if (secMacRes.errorCode == null && secMacRes.xml != null) blockedMacs += HuaweiXmlCodec.parseMacFilterBlacklistXml(secMacRes.xml)
        val staticLeases = if (staticRes.errorCode == null && staticRes.xml != null) HuaweiXmlCodec.parseStaticDhcpLeasesXml(staticRes.xml) else emptyList()

        DetailSnapshot(
            devInfo = if (devInfoRes.errorCode == null) devInfoRes.xml?.let(HuaweiXmlCodec::parseDeviceInformationXml) else null,
            signal = if (signalRes.errorCode == null) signalRes.xml?.let(HuaweiXmlCodec::parseDeviceSignalXml) else null,
            devInfoError = devInfoRes.errorCode,
            signalError = signalRes.errorCode,
            dhcp = if (dhcpRes.errorCode == null) dhcpRes.xml?.let(HuaweiXmlCodec::parseDhcpSettingsXml) else null,
            devices = HuaweiXmlCodec.mergeConnectedDevices(wlanHosts, lanHosts, blockedMacs, staticLeases),
            antennaSetXml = if (antSetT.await().errorCode == null) antSetT.await().xml else null,
            antennaTypeXml = if (antTypeT.await().errorCode == null) antTypeT.await().xml else null,
        )
    }

    // MARK: - Authenticated Write Actions

    suspend fun setMobileDataEnabled(
        gatewayIp: String,
        enabled: Boolean,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><dataswitch>${if (enabled) 1 else 0}</dataswitch></request>"
        return postAuthenticatedXml(
            gatewayIp, routerKey, "/api/dialup/mobile-dataswitch", body,
            adminPassword, adminUsername, wifiNetwork,
            successMsg = if (enabled) "تم تشغيل بيانات الشريحة على الراوتر." else "تم إيقاف بيانات الشريحة على الراوتر.",
        )
    }

    suspend fun setDeviceBlocked(
        gatewayIp: String,
        targetMac: String,
        hostName: String,
        blocked: Boolean,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr

        // Layer 1: Wi-Fi Multi-MAC filter (or single-SSID fallback)
        var multiRes = fetchXml(gatewayIp, routerKey, "/api/wlan/multi-macfilter-settings", wifiNetwork)
        var targetEndpoint = "/api/wlan/multi-macfilter-settings"
        if (multiRes.errorCode == "100002" || multiRes.xml == null) {
            multiRes = fetchXml(gatewayIp, routerKey, "/api/wlan/mac-filter", wifiNetwork)
            targetEndpoint = "/api/wlan/mac-filter"
        }
        val wifiBody = HuaweiXmlCodec.buildUpdatedMultiMacFilterXml(multiRes.xml.orEmpty(), targetMac, hostName, blocked)
        val wifiPost = postAuthenticatedXml(
            gatewayIp, routerKey, targetEndpoint, wifiBody, adminPassword, adminUsername, wifiNetwork,
            successMsg = if (blocked) "تم حظر الجهاز ($targetMac)." else "تم رفع الحظر ($targetMac).",
        )

        // Layer 2: Security Firewall MAC Filter (also covers Ethernet devices)
        val secRes = fetchXml(gatewayIp, routerKey, "/api/security/mac-filter", wifiNetwork)
        if (secRes.errorCode != "100002" && secRes.xml != null) {
            val (policy, existing) = HuaweiXmlCodec.parseSecurityMacFilterXml(secRes.xml)
            val normTarget = targetMac.trim().uppercase()
            val updated = existing.toMutableList()
            if (blocked) {
                if (updated.none { it.mac.equals(normTarget, ignoreCase = true) }) {
                    updated += SecurityMacFilterEntry(normTarget, enabled = true)
                }
            } else {
                updated.removeAll { it.mac.equals(normTarget, ignoreCase = true) }
            }
            val secBody = HuaweiXmlCodec.buildSecurityMacFilterXml(updated, policy.ifEmpty { "2" })
            postAuthenticatedXml(
                gatewayIp, routerKey, "/api/security/mac-filter", secBody,
                adminPassword, adminUsername, wifiNetwork, successMsg = "OK",
            )
        }
        return wifiPost
    }

    suspend fun applyDnsPreset(
        gatewayIp: String,
        preset: CleanBrowsingPreset,
        customPrimaryV4: String = "",
        customSecondaryV4: String = "",
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr

        val dhcpXml = fetchXml(gatewayIp, routerKey, "/api/dhcp/settings", wifiNetwork).xml
        val current = dhcpXml?.let(HuaweiXmlCodec::parseDhcpSettingsXml) ?: RouterDHCPSettings(dhcpIpAddress = gatewayIp)
        val (pDns, sDns, status) = when (preset) {
            CleanBrowsingPreset.ISP_AUTOMATIC -> Triple("", "", 1)
            CleanBrowsingPreset.CUSTOM -> Triple(customPrimaryV4.trim(), customSecondaryV4.trim(), if (customPrimaryV4.isBlank()) 1 else 0)
            else -> Triple(preset.primaryV4, preset.secondaryV4, 0)
        }
        val updated = current.copy(dnsStatus = status, primaryDns = pDns, secondaryDns = sDns)
        val dhcpRes = postAuthenticatedXml(
            gatewayIp, routerKey, "/api/dhcp/settings", HuaweiXmlCodec.buildDhcpSettingsXml(updated),
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم تطبيق DNS (${preset.title}).",
        )
        if (!dhcpRes.isSuccess) return dhcpRes

        // Also update active dialup APN profile DNS if editable & supported
        val profXml = fetchXml(gatewayIp, routerKey, "/api/dialup/profiles", wifiNetwork).xml
        if (profXml != null) {
            val (curIdx, profiles) = HuaweiXmlCodec.parseDialupProfilesXml(profXml)
            val active = profiles.firstOrNull { it.index == curIdx } ?: profiles.firstOrNull()
            if (active != null && active.readOnly == 0) {
                val updatedProf = active.copy(
                    dnsIsStatic = status == 0,
                    primaryDns = pDns,
                    secondaryDns = sDns,
                )
                val pubKey = fetchXml(gatewayIp, routerKey, "/api/webserver/publickey", wifiNetwork).xml
                val encPass = if (pubKey != null) {
                    val n = HuaweiXmlCodec.parseXmlTag(pubKey, "encpubkeyn").orEmpty()
                    val e = HuaweiXmlCodec.parseXmlTag(pubKey, "encpubkeye").orEmpty()
                    if (n.isNotEmpty() && e.isNotEmpty()) HuaweiCrypto.encryptRsaHex("", n, e) ?: "" else ""
                } else ""
                val profBody = HuaweiXmlCodec.buildDialupProfileWriteXml(updatedProf, encryptedPassword = encPass)
                postAuthenticatedXml(
                    gatewayIp, routerKey, "/api/dialup/profiles", profBody,
                    adminPassword, adminUsername, wifiNetwork, successMsg = "APN Updated",
                )
            }
        }
        return dhcpRes
    }

    suspend fun verifyCleanBrowsing(
        gatewayIp: String,
        wifiNetwork: Network? = null,
    ): CleanBrowsingVerificationResult =
        udpDnsResolver.verifyCleanBrowsingOnRouter(gatewayIp, wifiNetwork)

    suspend fun setDoHBypassBlocking(
        gatewayIp: String,
        enabled: Boolean,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr

        val resp = fetchXml(gatewayIp, routerKey, "/api/security/lan-ip-filter", wifiNetwork)
        if (resp.errorCode == "100002") {
            return RouterControlActionResult.UnsupportedByFirmware("فلتر جدار الحماية غير متاح على هذا السوفتوير.")
        }
        val existing = resp.xml?.let(HuaweiXmlCodec::parseLanIpFilterXml) ?: emptyList()
        val dohSet = DOH_BYPASS_IPS.toSet()
        val nonDoh = existing.filterNot { it.wanStartAddress in dohSet }

        val finalRules = if (enabled) {
            val dohRules = DOH_BYPASS_IPS.map { ip ->
                RouterIPFilterRule(protocolCode = "0", status = true, lanStartAddress = "0.0.0.0", wanStartAddress = ip, policy = "1", isIPv6 = false)
            }
            dohRules + nonDoh.take((32 - dohRules.size).coerceAtLeast(0))
        } else {
            nonDoh.take(32)
        }
        return postAuthenticatedXml(
            gatewayIp, routerKey, "/api/security/lan-ip-filter", HuaweiXmlCodec.buildLanIpFilterXml(finalRules),
            adminPassword, adminUsername, wifiNetwork,
            successMsg = if (enabled) "تم تفعيل منع تجاوز CleanBrowsing DNS." else "تم إيقاف حظر 8.8.8.8 / 1.1.1.1.",
        )
    }

    suspend fun fetchBlockedWebsites(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): List<RouterURLFilterEntry> {
        val resp = fetchXml(gatewayIp, routerKey, "/api/security/url-filter", wifiNetwork)
        return resp.xml?.let(HuaweiXmlCodec::parseUrlFilterXml) ?: emptyList()
    }

    suspend fun saveBlockedWebsitesNetworkWide(
        gatewayIp: String,
        rules: List<RouterURLFilterEntry>,
        preserveDoHBlock: Boolean? = null,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr

        val cleanRules = rules.mapNotNull { r ->
            val dom = HuaweiXmlCodec.sanitizeUrlFilterDomain(r.domain)
            if (dom.isEmpty()) null else r.copy(domain = dom, isWhitelist = false)
        }.distinctBy { it.domain }

        val urlRes = postAuthenticatedXml(
            gatewayIp, routerKey, "/api/security/url-filter", HuaweiXmlCodec.buildUrlFilterXml(cleanRules),
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم تحديث قائمة URL Filter (${cleanRules.size}).",
        )
        if (!urlRes.isSuccess) return urlRes

        val ipResp = fetchXml(gatewayIp, routerKey, "/api/security/lan-ip-filter", wifiNetwork)
        if (ipResp.errorCode == "100002") return urlRes
        val existing = ipResp.xml?.let(HuaweiXmlCodec::parseLanIpFilterXml) ?: emptyList()
        val dohSet = DOH_BYPASS_IPS.toSet()
        val keepDoH = preserveDoHBlock ?: existing.any { it.wanStartAddress in dohSet }
        val perDevice = existing.filterNot { RouterSecurityGuard.isGlobalLanFilterAddress(it.lanStartAddress) }

        val dohRules = if (keepDoH) {
            DOH_BYPASS_IPS.map { RouterIPFilterRule("0", true, "0.0.0.0", it, "1", false) }
        } else {
            emptyList()
        }

        val enabledDomains = cleanRules.filter { it.enabled }.map { it.domain }
        val resolvedIps = if (enabledDomains.isEmpty()) {
            emptySet()
        } else {
            udpDnsResolver.resolveDomainIpsBounded(enabledDomains, bindNetwork = wifiNetwork)
        }
        val v4Rules = resolvedIps.filter { !it.contains(':') && RouterSecurityGuard.isSafeToBlockIp(it, false) }
            .filterNot { it in dohSet }
            .map { RouterIPFilterRule("0", true, "0.0.0.0", it, "1", false) }
        val v6Rules = resolvedIps.filter { it.contains(':') && RouterSecurityGuard.isSafeToBlockIp(it, true) }
            .map { RouterIPFilterRule("0", true, "::", it, "1", true) }

        val maxDomainSlots = (32 - dohRules.size - perDevice.size).coerceAtLeast(0)
        val combinedDomainRules = (v4Rules + v6Rules).take(maxDomainSlots)
        val finalRules = dohRules + combinedDomainRules + perDevice

        val ipRes = postAuthenticatedXml(
            gatewayIp, routerKey, "/api/security/lan-ip-filter", HuaweiXmlCodec.buildLanIpFilterXml(finalRules),
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم حجب المواقع (HTTP + HTTPS).",
        )
        if (!ipRes.isSuccess && v6Rules.isNotEmpty() && ipRes !is RouterControlActionResult.AuthRequired) {
            val v4Only = dohRules + v4Rules.take(maxDomainSlots) + perDevice
            return postAuthenticatedXml(
                gatewayIp, routerKey, "/api/security/lan-ip-filter", HuaweiXmlCodec.buildLanIpFilterXml(v4Only),
                adminPassword, adminUsername, wifiNetwork,
                successMsg = "تم حجب المواقع (IPv4 HTTPS Firewall).",
            )
        }
        return ipRes
    }

    suspend fun fetchPerDeviceSiteBlocks(
        gatewayIp: String,
        devices: List<com.myapps.networkmonitor.core.model.RouterConnectedDevice>,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): List<RouterPerDeviceSiteBlock> {
        val rules = fetchXml(gatewayIp, routerKey, "/api/security/lan-ip-filter", wifiNetwork)
            .xml?.let(HuaweiXmlCodec::parseLanIpFilterXml) ?: return emptyList()
        val devByIp = devices.associateBy { it.ipAddress }
        return rules.filterNot { RouterSecurityGuard.isGlobalLanFilterAddress(it.lanStartAddress) }
            .groupBy { it.lanStartAddress }
            .map { (lanIp, grouped) ->
                val dev = devByIp[lanIp]
                RouterPerDeviceSiteBlock(
                    id = lanIp,
                    deviceMac = dev?.macAddress.orEmpty(),
                    deviceName = dev?.hostName ?: lanIp,
                    deviceIp = lanIp,
                    domain = "${grouped.size} IPs blocked",
                    blockedIps = grouped.map { it.wanStartAddress },
                )
            }
    }

    suspend fun blockWebsiteForDevice(
        gatewayIp: String,
        deviceIp: String,
        domain: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr
        val cleanDom = HuaweiXmlCodec.sanitizeUrlFilterDomain(domain)
        if (cleanDom.isEmpty()) return RouterControlActionResult.Failed("عنوان الموقع غير صالح.")
        val ips = udpDnsResolver.resolveDomainIpsBounded(listOf(cleanDom), bindNetwork = wifiNetwork)
            .filter { RouterSecurityGuard.isSafeToBlockIp(it, it.contains(':')) }
        if (ips.isEmpty()) return RouterControlActionResult.Failed("تعذر العثور على عناوين IP صالحة لهذا الموقع.")
        val existing = fetchXml(gatewayIp, routerKey, "/api/security/lan-ip-filter", wifiNetwork)
            .xml?.let(HuaweiXmlCodec::parseLanIpFilterXml) ?: emptyList()
        val newRules = ips.map { ip ->
            RouterIPFilterRule("0", true, deviceIp, ip, "1", ip.contains(':'))
        }
        val merged = (existing + newRules).distinctBy { "${it.lanStartAddress}|${it.wanStartAddress}" }.take(32)
        return postAuthenticatedXml(
            gatewayIp, routerKey, "/api/security/lan-ip-filter", HuaweiXmlCodec.buildLanIpFilterXml(merged),
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم حظر $cleanDom للجهاز $deviceIp.",
        )
    }

    suspend fun fetchNetMode(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): RouterNetModeConfig? {
        val modeRes = fetchXml(gatewayIp, routerKey, "/api/net/net-mode", wifiNetwork)
        val listRes = fetchXml(gatewayIp, routerKey, "/api/net/net-mode-list", wifiNetwork)
        return modeRes.xml?.let { HuaweiXmlCodec.parseNetModeXml(it, listRes.xml) }
    }

    suspend fun setNetMode(
        gatewayIp: String,
        networkMode: String,
        networkBand: String,
        lteBandHex: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/net/net-mode",
        HuaweiXmlCodec.buildNetModeXml(networkMode, networkBand, lteBandHex),
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم تحديث ترددات 4G / الشبكة على الراوتر.",
    )

    suspend fun fetchDetailedSignal(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): RouterDetailedSignalSnapshot? {
        val sig = fetchXml(gatewayIp, routerKey, "/api/device/signal", wifiNetwork).xml ?: return null
        val antSet = fetchXml(gatewayIp, routerKey, "/api/device/antenna_set_type", wifiNetwork).xml
        val antType = fetchXml(gatewayIp, routerKey, "/api/device/antenna_type_status", wifiNetwork).xml
        return HuaweiXmlCodec.parseDetailedSignalXml(sig, antSet, antType)
    }

    suspend fun setAntennaMode(
        gatewayIp: String,
        mode: RouterAntennaMode,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/device/antenna_set_type",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><antennasettype>${mode.wireCode}</antennasettype></request>",
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم تغيير وضع الهوائي إلى ${mode.label}.",
    )

    suspend fun fetchHardwareTimeRules(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): Pair<List<RouterHardwareTimeRule>, Int> {
        val xml = fetchXml(gatewayIp, routerKey, "/api/timerule/timerule", wifiNetwork).xml ?: return emptyList<RouterHardwareTimeRule>() to 16
        return HuaweiXmlCodec.parseHardwareTimeRulesXml(xml)
    }

    suspend fun saveHardwareTimeRule(
        gatewayIp: String,
        rule: RouterHardwareTimeRule,
        isNew: Boolean,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/timerule/timerule",
        HuaweiXmlCodec.buildHardwareTimeRuleActionXml(if (isNew) "1" else "0", rule),
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم حفظ قاعدة الجدول الزمني على الراوتر.",
    )

    suspend fun deleteHardwareTimeRule(
        gatewayIp: String,
        rule: RouterHardwareTimeRule,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/timerule/timerule",
        HuaweiXmlCodec.buildHardwareTimeRuleActionXml("2", rule),
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم حذف الجدول الزمني من الراوتر.",
    )

    suspend fun fetchStaticDhcpLeases(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): List<RouterStaticDhcpLease> =
        fetchXml(gatewayIp, routerKey, "/api/dhcp/static-addr-info", wifiNetwork)
            .xml?.let(HuaweiXmlCodec::parseStaticDhcpLeasesXml) ?: emptyList()

    suspend fun saveStaticDhcpLeases(
        gatewayIp: String,
        leases: List<RouterStaticDhcpLease>,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/dhcp/static-addr-info",
        HuaweiXmlCodec.buildStaticDhcpLeasesXml(leases),
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم حفظ تثبيت عناوين Static DHCP (${leases.size}).",
    )

    suspend fun fetchSmsInbox(
        gatewayIp: String,
        boxType: Int = 1,
        readCount: Int = 20,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): List<RouterSMSMessage> {
        ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<PageIndex>1</PageIndex><ReadCount>$readCount</ReadCount>" +
            "<BoxType>$boxType</BoxType><SortType>0</SortType><Ascending>0</Ascending>" +
            "<UnreadPreferred>0</UnreadPreferred></request>"
        val baseUrl = resolveBaseUrl(gatewayIp) ?: return emptyList()
        val resp = postRawXml(baseUrl, routerKey, "/api/sms/sms-list", body, wifiNetwork)
        return resp.xml?.let(HuaweiXmlCodec::parseSmsListXml) ?: emptyList()
    }

    suspend fun sendSms(
        gatewayIp: String,
        phone: String,
        content: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val nowStr = java.time.ZonedDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<Index>-1</Index><Phones><Phone>${HuaweiXmlCodec.xmlEscaped(phone)}</Phone></Phones>" +
            "<Sca></Sca><Content>${HuaweiXmlCodec.xmlEscaped(content)}</Content>" +
            "<Length>${content.length}</Length><Reserved>1</Reserved><Date>$nowStr</Date></request>"
        return postAuthenticatedXml(
            gatewayIp, routerKey, "/api/sms/send-sms", body,
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم إرسال الرسالة إلى $phone.",
        )
    }

    suspend fun deleteSms(
        gatewayIp: String,
        smsIndex: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/sms/delete-sms",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><Index>${HuaweiXmlCodec.xmlEscaped(smsIndex)}</Index></request>",
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم حذف الرسالة.",
    )

    suspend fun sendUssdCode(
        gatewayIp: String,
        code: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): Result<String> {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return Result.failure(IllegalStateException(authErr.message))
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<content>${HuaweiXmlCodec.xmlEscaped(code.trim())}</content><codeType>CodeType</codeType><timeout></timeout></request>"
        val baseUrl = resolveBaseUrl(gatewayIp) ?: return Result.failure(IllegalStateException("Invalid gateway IP"))
        var res = postRawXml(baseUrl, routerKey, "/api/ussd/send", body, wifiNetwork)
        if (res.errorCode == "111019") {
            postRawXml(baseUrl, routerKey, "/api/ussd/release", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request></request>", wifiNetwork)
            res = postRawXml(baseUrl, routerKey, "/api/ussd/send", body, wifiNetwork)
        }
        if (res.errorCode != null) {
            return Result.failure(IllegalStateException("USSD error ${res.errorCode}"))
        }
        repeat(6) {
            kotlinx.coroutines.delay(500)
            val reply = fetchXml(gatewayIp, routerKey, "/api/ussd/get", wifiNetwork)
            val content = reply.xml?.let { HuaweiXmlCodec.parseXmlTag(it, "content") }
            if (!content.isNullOrBlank()) {
                return Result.success(HuaweiXmlCodec.htmlUnescaped(content))
            }
        }
        return Result.success("تم إرسال كود $code (لم يصل رد نصي فوري).")
    }

    suspend fun setMonthlyQuotaLimit(
        gatewayIp: String,
        startDay: Int,
        dataLimitGb: Int,
        thresholdPercent: Int,
        autoTurnOff: Boolean,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val bytes = dataLimitGb.toLong() * 1_000_000_000L
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<StartDay>${startDay.coerceIn(1, 31)}</StartDay>" +
            "<DataLimit>${dataLimitGb}GB</DataLimit>" +
            "<MonthThreshold>${thresholdPercent.coerceIn(1, 100)}</MonthThreshold>" +
            "<SetMonthData>1</SetMonthData>" +
            "<trafficmaxlimit>$bytes</trafficmaxlimit>" +
            "<turnoffdataenable>${if (autoTurnOff) 1 else 0}</turnoffdataenable>" +
            "</request>"
        return postAuthenticatedXml(
            gatewayIp, routerKey, "/api/monitoring/start_date", body,
            adminPassword, adminUsername, wifiNetwork,
            successMsg = "تم حفظ باقة الراوتر الشهرية (${dataLimitGb}GB).",
        )
    }

    suspend fun clearMonthlyTrafficStats(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/monitoring/clear-traffic",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><ClearTraffic>1</ClearTraffic></request>",
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "تم تصفير عداد الشهر على الراوتر.",
    )

    suspend fun rebootRouter(
        gatewayIp: String,
        routerKey: String = gatewayIp,
        adminPassword: String? = null,
        adminUsername: String = "admin",
        wifiNetwork: Network? = null,
    ): RouterControlActionResult = postAuthenticatedXml(
        gatewayIp, routerKey, "/api/device/control",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><Control>1</Control></request>",
        adminPassword, adminUsername, wifiNetwork,
        successMsg = "جاري إعادة تشغيل الراوتر...",
    )

    suspend fun testAndSaveCredentials(
        gatewayIp: String,
        username: String,
        password: String,
        routerKey: String = gatewayIp,
        wifiNetwork: Network? = null,
    ): RouterControlActionResult {
        val state = sessions.getOrPut(routerKey) { GatewaySessionState() }
        state.authFailureCount = 0
        state.circuitOpenUntilMs = 0L
        val authRes = authenticateIfNeeded(gatewayIp, routerKey, username, password, wifiNetwork)
        if (authRes.isSuccess) {
            secretVault.putSecret(TinkSecretVault.routerPasswordKey(routerKey), password)
        }
        return authRes
    }

    // MARK: - Core Session / CSRF / SCRAM-SHA256 Plumbing

    private suspend fun ensureWriteAuth(
        gatewayIp: String,
        routerKey: String,
        adminPassword: String?,
        adminUsername: String,
        wifiNetwork: Network?,
    ): RouterControlActionResult? {
        if (resolveBaseUrl(gatewayIp) == null) {
            return RouterControlActionResult.Failed("عنوان بوابة الراوتر غير صالح.")
        }
        val pw = adminPassword ?: secretVault.getSecret(TinkSecretVault.routerPasswordKey(routerKey))
        if (pw.isNullOrEmpty()) {
            val state = sessions[routerKey]
            if (state?.sessionCookie != null && state.requestToken != null) return null
            return RouterControlActionResult.AuthRequired("يرجى إدخال كلمة مرور الراوتر أولاً.")
        }
        val authRes = authenticateIfNeeded(gatewayIp, routerKey, adminUsername, pw, wifiNetwork)
        return if (authRes.isSuccess) null else authRes
    }

    private suspend fun postAuthenticatedXml(
        gatewayIp: String,
        routerKey: String,
        path: String,
        bodyXml: String,
        adminPassword: String?,
        adminUsername: String,
        wifiNetwork: Network?,
        successMsg: String,
    ): RouterControlActionResult {
        val authErr = ensureWriteAuth(gatewayIp, routerKey, adminPassword, adminUsername, wifiNetwork)
        if (authErr != null) return authErr
        val baseUrl = resolveBaseUrl(gatewayIp)
            ?: return RouterControlActionResult.Failed("عنوان بوابة الراوتر غير صالح.")

        var res = postRawXml(baseUrl, routerKey, path, bodyXml, wifiNetwork)
        if (res.errorCode in setOf("125002", "125003", "100003")) {
            refreshSessionAndToken(baseUrl, routerKey, wifiNetwork)
            val pw = adminPassword ?: secretVault.getSecret(TinkSecretVault.routerPasswordKey(routerKey))
            if (!pw.isNullOrEmpty()) {
                authenticateIfNeeded(gatewayIp, routerKey, adminUsername, pw, wifiNetwork)
            }
            res = postRawXml(baseUrl, routerKey, path, bodyXml, wifiNetwork)
        }
        return when {
            res.xml == null -> RouterControlActionResult.Failed("تعذر الاتصال بالراوتر.")
            res.errorCode == null || res.xml.contains("<response>OK</response>", ignoreCase = true) ->
                RouterControlActionResult.Success(successMsg)
            res.errorCode == "100002" ->
                RouterControlActionResult.UnsupportedByFirmware("غير مدعوم على هذا الإصدار (100002).")
            res.errorCode in setOf("100003", "125002", "125003") ->
                RouterControlActionResult.AuthRequired("تنتظر جلسة الراوتر تسجيل الدخول (${res.errorCode}).")
            else ->
                RouterControlActionResult.Failed("خطأ من الراوتر: ${res.errorCode}")
        }
    }

    private suspend fun authenticateIfNeeded(
        gatewayIp: String,
        routerKey: String,
        username: String,
        password: String,
        wifiNetwork: Network?,
    ): RouterControlActionResult = lockFor(routerKey).withLock {
        val baseUrl = resolveBaseUrl(gatewayIp)
            ?: return@withLock RouterControlActionResult.Failed("عنوان بوابة غير صالح.")
        val st = sessions.getOrPut(routerKey) { GatewaySessionState() }
        if (System.currentTimeMillis() < st.circuitOpenUntilMs) {
            return@withLock RouterControlActionResult.AuthRequired("تم إيقاف المحاولات التلقائية مؤقتاً لحماية الراوتر.")
        }

        val stateRes = fetchXml(gatewayIp, routerKey, "/api/user/state-login", wifiNetwork)
        val stateXml = stateRes.xml
            ?: return@withLock RouterControlActionResult.Failed("تعذر قراءة حالة الدخول من الراوتر.")
        if (HuaweiXmlCodec.parseXmlTag(stateXml, "State") == "0") {
            st.authFailureCount = 0
            return@withLock RouterControlActionResult.Success("متصل ومصرح.")
        }
        val waitSec = HuaweiXmlCodec.parseXmlTag(stateXml, "remainwaittime")?.toIntOrNull() ?: 0
        if (waitSec > 0) {
            st.circuitOpenUntilMs = System.currentTimeMillis() + (waitSec * 1000L)
            return@withLock RouterControlActionResult.AuthRequired("الراوتر مقفل مؤقتاً (${waitSec}ث).")
        }
        if (st.requestToken == null || st.sessionCookie == null) {
            refreshSessionAndToken(baseUrl, routerKey, wifiNetwork)
        }
        val pwdType = HuaweiXmlCodec.parseXmlTag(stateXml, "password_type") ?: "4"
        val effUser = HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(stateXml, "username")) ?: username
        return@withLock if (pwdType == "4") {
            authenticateScram(baseUrl, routerKey, effUser, password, wifiNetwork, allowRetry = true)
        } else {
            authenticateLegacy(baseUrl, routerKey, effUser, password, wifiNetwork, allowRetry = true)
        }
    }

    private suspend fun authenticateScram(
        baseUrl: String,
        routerKey: String,
        username: String,
        password: String,
        wifiNetwork: Network?,
        allowRetry: Boolean,
    ): RouterControlActionResult {
        val clientNonce = HuaweiCrypto.randomNonceHex(32)
        val challengeXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<username>${HuaweiXmlCodec.xmlEscaped(username)}</username>" +
            "<firstnonce>$clientNonce</firstnonce><mode>1</mode></request>"
        val chRes = postRawXml(baseUrl, routerKey, "/api/user/challenge_login", challengeXml, wifiNetwork)
        if (chRes.errorCode in setOf("125002", "125003") && allowRetry) {
            refreshSessionAndToken(baseUrl, routerKey, wifiNetwork)
            return authenticateScram(baseUrl, routerKey, username, password, wifiNetwork, allowRetry = false)
        }
        val xml = chRes.xml ?: return RouterControlActionResult.Failed("فشل challenge_login.")
        val saltHex = HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(xml, "salt"))
        val serverNonce = HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(xml, "servernonce"))
        val iter = HuaweiXmlCodec.parseXmlTag(xml, "iterations")?.toIntOrNull() ?: 100
        val mod = HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(xml, "modeselected")) ?: "1"
        if (saltHex == null || serverNonce == null) {
            return RouterControlActionResult.Failed(humanLoginError(chRes.errorCode ?: "challenge"))
        }

        val salted = HuaweiCrypto.pbkdf2HmacSha256(password, HuaweiCrypto.hexToBytes(saltHex), iter)
        val authMsg = "$clientNonce,$serverNonce,$serverNonce"
        val proofHex = HuaweiCrypto.computeScramClientProofHex(salted, authMsg)
        val finalXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<clientproof>$proofHex</clientproof><finalnonce>$serverNonce</finalnonce><mode>$mod</mode></request>"
        val authRes = postRawXml(baseUrl, routerKey, "/api/user/authentication_login", finalXml, wifiNetwork)
        if (authRes.errorCode == null && authRes.xml != null) {
            sessions[routerKey]?.authFailureCount = 0
            return RouterControlActionResult.Success("تم تسجيل الدخول (SCRAM).")
        }
        val code = authRes.errorCode ?: "auth"
        handleAuthFailure(routerKey, code)
        return RouterControlActionResult.AuthRequired(humanLoginError(code))
    }

    private suspend fun authenticateLegacy(
        baseUrl: String,
        routerKey: String,
        username: String,
        password: String,
        wifiNetwork: Network?,
        allowRetry: Boolean,
    ): RouterControlActionResult {
        val tok = sessions[routerKey]?.requestToken.orEmpty()
        val hashed = HuaweiCrypto.computeLegacyPasswordHash(username, password, tok)
        val body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<Username>${HuaweiXmlCodec.xmlEscaped(username)}</Username>" +
            "<Password>$hashed</Password><password_type>4</password_type></request>"
        val res = postRawXml(baseUrl, routerKey, "/api/user/login", body, wifiNetwork)
        if (res.errorCode in setOf("125002", "125003") && allowRetry) {
            refreshSessionAndToken(baseUrl, routerKey, wifiNetwork)
            return authenticateLegacy(baseUrl, routerKey, username, password, wifiNetwork, allowRetry = false)
        }
        return if (res.errorCode == null && res.xml != null) {
            sessions[routerKey]?.authFailureCount = 0
            RouterControlActionResult.Success("تم تسجيل الدخول.")
        } else {
            val code = res.errorCode ?: "login"
            handleAuthFailure(routerKey, code)
            RouterControlActionResult.AuthRequired(humanLoginError(code))
        }
    }

    private fun handleAuthFailure(routerKey: String, code: String) {
        if (code in setOf("108006", "108007", "108002")) {
            val st = sessions.getOrPut(routerKey) { GatewaySessionState() }
            st.authFailureCount += 1
            if (st.authFailureCount >= 2 || code == "108007") {
                st.circuitOpenUntilMs = System.currentTimeMillis() + 300_000L
            }
        }
    }

    private fun humanLoginError(code: String): String = when (code) {
        "108006" -> "كلمة مرور الراوتر غير صحيحة (108006)"
        "108007" -> "تم تجاوز المحاولات المسموحة — الراوتر مقفل مؤقتاً (108007)"
        "108003" -> "توجد جلسة مسؤول أخرى نشطة على الراوتر (108003)"
        else -> "خطأ تسجيل الدخول ($code)"
    }

    private suspend fun fetchXml(
        gatewayIp: String,
        routerKey: String,
        path: String,
        wifiNetwork: Network?,
        allowTokenRefresh: Boolean = true,
    ): HttpXmlResponse = withContext(Dispatchers.IO) {
        val baseUrl = resolveBaseUrl(gatewayIp) ?: return@withContext HttpXmlResponse(null, null)
        var res = getRawXml(baseUrl, routerKey, path, wifiNetwork)
        if (allowTokenRefresh && res.errorCode in setOf("125002", "125003")) {
            lockFor(routerKey).withLock {
                refreshSessionAndToken(baseUrl, routerKey, wifiNetwork)
            }
            res = getRawXml(baseUrl, routerKey, path, wifiNetwork)
        }
        res
    }

    private fun getRawXml(baseUrl: String, routerKey: String, path: String, wifiNetwork: Network?): HttpXmlResponse {
        val reqBuilder = Request.Builder().url("$baseUrl$path").get()
        sessions[routerKey]?.let { st ->
            st.sessionCookie?.let { reqBuilder.header("Cookie", it) }
            st.requestToken?.let { reqBuilder.header("__RequestVerificationToken", it) }
        }
        return runCatching {
            clientFor(wifiNetwork).newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use HttpXmlResponse(null, null)
                val xml = resp.body?.string() ?: return@use HttpXmlResponse(null, null)
                captureHeaders(routerKey, resp.headers)
                HttpXmlResponse(xml, HuaweiXmlCodec.parseErrorCode(xml), resp.headers)
            }
        }.getOrDefault(HttpXmlResponse(null, null))
    }

    private fun postRawXml(
        baseUrl: String,
        routerKey: String,
        path: String,
        bodyXml: String,
        wifiNetwork: Network?,
    ): HttpXmlResponse {
        val mediaType = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
        val reqBuilder = Request.Builder()
            .url("$baseUrl$path")
            .post(bodyXml.toRequestBody(mediaType))
            .header("X-Requested-With", "XMLHttpRequest")
        sessions[routerKey]?.let { st ->
            st.sessionCookie?.let { reqBuilder.header("Cookie", it) }
            st.requestToken?.let { reqBuilder.header("__RequestVerificationToken", it) }
        }
        return runCatching {
            clientFor(wifiNetwork).newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use HttpXmlResponse(null, null)
                val xml = resp.body?.string() ?: return@use HttpXmlResponse(null, null)
                captureHeaders(routerKey, resp.headers)
                HttpXmlResponse(xml, HuaweiXmlCodec.parseErrorCode(xml), resp.headers)
            }
        }.getOrDefault(HttpXmlResponse(null, null))
    }

    private fun refreshSessionAndToken(baseUrl: String, routerKey: String, wifiNetwork: Network?) {
        val sesTok = getRawXml(baseUrl, routerKey, "/api/webserver/SesTokInfo", wifiNetwork)
        val st = sessions.getOrPut(routerKey) { GatewaySessionState() }
        sesTok.xml?.let { xml ->
            HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(xml, "SesInfo"))?.let { st.sessionCookie = it }
            HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(xml, "TokInfo"))?.let { st.requestToken = it }
        }
        if (st.requestToken == null) {
            val tokXml = getRawXml(baseUrl, routerKey, "/api/webserver/token", wifiNetwork).xml
            val rawTok = tokXml?.let { HuaweiXmlCodec.nonEmpty(HuaweiXmlCodec.parseXmlTag(it, "token")) }
            if (rawTok != null) {
                st.requestToken = if (rawTok.length > 32) rawTok.substring(32) else rawTok
            }
        }
    }

    private fun captureHeaders(routerKey: String, headers: okhttp3.Headers) {
        val st = sessions.getOrPut(routerKey) { GatewaySessionState() }
        HuaweiXmlCodec.extractSessionCookie(headers)?.let { st.sessionCookie = it }
        HuaweiXmlCodec.selectVerificationToken(headers)?.let { st.requestToken = it }
    }
}

private data class Octet<A, B, C, D, E, F, G, H>(
    val a: A, val b: B, val c: C, val d: D, val e: E, val f: F, val g: G, val h: H,
)

@Module
@InstallIn(SingletonComponent::class)
object RouterModule {
    @Provides
    @Singleton
    fun provideHuaweiHiLinkClient(
        httpFactory: DirectHttpClientFactory,
        udpDnsResolver: UdpDnsResolver,
        secretVault: SecretVault,
    ): HuaweiHiLinkClient = HuaweiHiLinkClient(httpFactory, udpDnsResolver, secretVault)

    @Provides
    @Singleton
    fun provideHuaweiHiLinkRouterAdapter(
        hiLinkClient: HuaweiHiLinkClient,
    ): HuaweiHiLinkRouterAdapter = HuaweiHiLinkRouterAdapter(hiLinkClient)

    @Provides
    @Singleton
    fun provideGenericGatewayRouterAdapter(
        httpFactory: DirectHttpClientFactory,
    ): GenericGatewayRouterAdapter = GenericGatewayRouterAdapter(httpFactory)

    @Provides
    @Singleton
    fun provideRouterProviderRegistry(
        huaweiAdapter: HuaweiHiLinkRouterAdapter,
        genericAdapter: GenericGatewayRouterAdapter,
    ): RouterProviderRegistry = RouterProviderRegistry(huaweiAdapter, genericAdapter)
}
