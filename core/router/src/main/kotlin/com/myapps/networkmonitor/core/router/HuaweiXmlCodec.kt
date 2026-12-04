package com.myapps.networkmonitor.core.router

import com.myapps.networkmonitor.core.model.MacAddressUtils
import com.myapps.networkmonitor.core.model.RouterAntennaMode
import com.myapps.networkmonitor.core.model.RouterConnectedDevice
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterLTEBandInfo
import com.myapps.networkmonitor.core.model.RouterSMSMessage
import com.myapps.networkmonitor.core.model.RouterStaticDhcpLease
import com.myapps.networkmonitor.core.model.SubnetCalculator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale
import kotlin.math.roundToLong

data class MonthStatsParsed(
    val monthDownload: Long,
    val monthUpload: Long,
    val currentDayUsed: Long?,
    val monthLastClearTime: String?,
)

data class TrafficStatsParsed(
    val currentConnectTime: Long?,
    val currentDownload: Long,
    val currentUpload: Long,
    val currentDownloadRate: Long,
    val currentUploadRate: Long,
    val totalDownload: Long,
    val totalUpload: Long,
    val totalConnectTime: Long?,
)

data class MonitoringStatusParsed(
    val connectionStatus: Int?,
    val signalIcon: Int?,
    val maxSignal: Int?,
    val networkType: String?,
    val networkTypeEx: String?,
    val roaming: Boolean,
    val simValid: Boolean,
    val wifiEnabled: Boolean?,
    val wifiFrequencyCode: String?,
    val currentWifiUser: Int?,
    val totalWifiUser: Int?,
    val primaryDns: String?,
    val secondaryDns: String?,
    val poorSignal: Boolean,
)

data class BasicInfoParsed(
    val deviceName: String?,
    val marketingName: String?,
    val productFamily: String?,
    val classify: String?,
)

data class PlmnInfoParsed(
    val fullName: String?,
    val shortName: String?,
    val numeric: String?,
    val rat: String?,
)

data class StartDateParsed(
    val startDay: Int?,
    val dataLimitBytes: Long?,
    val monthThresholdPercent: Int?,
    val autoTurnOffData: Boolean,
)

data class DeviceInformationParsed(
    val deviceName: String?,
    val serialNumber: String?,
    val imei: String?,
    val hardwareVersion: String?,
    val softwareVersion: String?,
    val webUiVersion: String?,
    val macAddress: String?,
    val wanIpAddress: String?,
    val classify: String?,
    val workMode: String?,
)

data class DeviceSignalParsed(
    val rsrpDbm: Int?,
    val rsrqDb: Int?,
    val rssiDbm: Int?,
    val sinrDb: Int?,
    val cellId: String?,
    val pci: String?,
    val band: String?,
    val ulBandwidth: String?,
    val dlBandwidth: String?,
    val enodebId: String?,
    val tac: String?,
    val earfcn: String?,
    val dlFrequency: String?,
    val ulFrequency: String?,
    val txPower: String?,
)

data class SecurityMacFilterEntry(val mac: String, val enabled: Boolean)

object HuaweiXmlCodec {
    fun parseXmlTag(xml: String, tag: String): String? {
        val esc = Regex.escape(tag)
        val re = Regex("<$esc\\b[^>]*>(.*?)</$esc>", setOf(RegexOption.DOT_MATCHES_ALL))
        return re.find(xml)?.groupValues?.get(1)?.trim()
    }

    fun nonEmpty(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }

    fun parseErrorCode(xml: String): String? {
        if (!xml.contains("<error>")) return null
        return nonEmpty(parseXmlTag(xml, "code"))
    }

    fun xmlEscaped(value: String): String =
        value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    fun htmlUnescaped(value: String): String =
        value
            .replace("&#x2F;", "/")
            .replace("&#x2f;", "/")
            .replace("&#47;", "/")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    fun parseMonthStatisticsXml(xml: String): MonthStatsParsed? {
        val dl = parseXmlTag(xml, "CurrentMonthDownload")?.toLongOrNull() ?: return null
        val ul = parseXmlTag(xml, "CurrentMonthUpload")?.toLongOrNull() ?: return null
        return MonthStatsParsed(
            monthDownload = dl,
            monthUpload = ul,
            currentDayUsed = parseXmlTag(xml, "CurrentDayUsed")?.toLongOrNull(),
            monthLastClearTime = nonEmpty(parseXmlTag(xml, "MonthLastClearTime")),
        )
    }

    fun parseTrafficStatisticsXml(xml: String): TrafficStatsParsed? {
        val dl = parseXmlTag(xml, "CurrentDownload")?.toLongOrNull()
        val ul = parseXmlTag(xml, "CurrentUpload")?.toLongOrNull()
        val totalDl = parseXmlTag(xml, "TotalDownload")?.toLongOrNull()
        val totalUl = parseXmlTag(xml, "TotalUpload")?.toLongOrNull()
        if (dl == null && totalDl == null) return null
        return TrafficStatsParsed(
            currentConnectTime = parseXmlTag(xml, "CurrentConnectTime")?.toLongOrNull(),
            currentDownload = dl ?: 0L,
            currentUpload = ul ?: 0L,
            currentDownloadRate = parseXmlTag(xml, "CurrentDownloadRate")?.toLongOrNull() ?: 0L,
            currentUploadRate = parseXmlTag(xml, "CurrentUploadRate")?.toLongOrNull() ?: 0L,
            totalDownload = totalDl ?: 0L,
            totalUpload = totalUl ?: 0L,
            totalConnectTime = parseXmlTag(xml, "TotalConnectTime")?.toLongOrNull(),
        )
    }

    fun parseMonitoringStatusXml(xml: String): MonitoringStatusParsed? {
        val conn = parseXmlTag(xml, "ConnectionStatus")?.toIntOrNull()
        val sig = parseXmlTag(xml, "SignalIcon")?.toIntOrNull()
        if (conn == null && sig == null && parseXmlTag(xml, "SimStatus") == null) return null
        return MonitoringStatusParsed(
            connectionStatus = conn,
            signalIcon = sig,
            maxSignal = parseXmlTag(xml, "maxsignal")?.toIntOrNull(),
            networkType = nonEmpty(parseXmlTag(xml, "CurrentNetworkType")),
            networkTypeEx = nonEmpty(parseXmlTag(xml, "CurrentNetworkTypeEx")),
            roaming = parseXmlTag(xml, "RoamingStatus") == "1",
            simValid = parseXmlTag(xml, "SimStatus") == "1",
            wifiEnabled = parseXmlTag(xml, "WifiStatus")?.let { it == "1" },
            wifiFrequencyCode = nonEmpty(parseXmlTag(xml, "wififrequence")),
            currentWifiUser = parseXmlTag(xml, "CurrentWifiUser")?.toIntOrNull(),
            totalWifiUser = parseXmlTag(xml, "TotalWifiUser")?.toIntOrNull(),
            primaryDns = nonEmpty(parseXmlTag(xml, "PrimaryDns")),
            secondaryDns = nonEmpty(parseXmlTag(xml, "SecondaryDns")),
            poorSignal = parseXmlTag(xml, "poorSignalStatus") == "1",
        )
    }

    fun parseBasicInformationXml(xml: String): BasicInfoParsed? {
        val dev = nonEmpty(parseXmlTag(xml, "devicename"))
        val mkt = nonEmpty(parseXmlTag(xml, "spreadname_en"))
        if (dev == null && mkt == null) return null
        return BasicInfoParsed(
            deviceName = dev,
            marketingName = mkt,
            productFamily = nonEmpty(parseXmlTag(xml, "productfamily")),
            classify = nonEmpty(parseXmlTag(xml, "classify")),
        )
    }

    fun parsePlmnXml(xml: String): PlmnInfoParsed? {
        val full = nonEmpty(parseXmlTag(xml, "FullName"))
        val shortName = nonEmpty(parseXmlTag(xml, "ShortName"))
        val num = nonEmpty(parseXmlTag(xml, "Numeric"))
        if (full == null && shortName == null && num == null) return null
        return PlmnInfoParsed(full, shortName, num, nonEmpty(parseXmlTag(xml, "Rat")))
    }

    fun parseDataLimitBytes(raw: String): Long? {
        val cleaned = raw.trim().uppercase(Locale.US)
        if (cleaned.isEmpty()) return null
        val numPart = cleaned.takeWhile { it.isDigit() || it == '.' }
        val value = numPart.toDoubleOrNull()?.takeIf { it > 0.0 } ?: return null
        val mult = when {
            cleaned.endsWith("TB") -> 1_000_000_000_000.0
            cleaned.endsWith("GB") -> 1_000_000_000.0
            cleaned.endsWith("MB") -> 1_000_000.0
            cleaned.endsWith("KB") -> 1_000.0
            else -> 1.0
        }
        return (value * mult).roundToLong()
    }

    fun parseStartDateXml(xml: String): StartDateParsed? {
        val day = parseXmlTag(xml, "StartDay")?.toIntOrNull()?.coerceIn(1, 31)
        val rawMax = parseXmlTag(xml, "trafficmaxlimit")?.toLongOrNull()
        val dataLimitStr = parseXmlTag(xml, "DataLimit")
        val setMonthData = parseXmlTag(xml, "SetMonthData") == "1"
        val resolvedLimit: Long? = when {
            rawMax != null && rawMax > 0L -> rawMax
            !dataLimitStr.isNullOrEmpty() && (setMonthData || dataLimitStr.isNotEmpty()) ->
                parseDataLimitBytes(dataLimitStr)?.takeIf { it > 0L }
            else -> null
        }
        val threshold = parseXmlTag(xml, "MonthThreshold")?.toIntOrNull()
        val turnOff = parseXmlTag(xml, "turnoffdataenable") == "1" || parseXmlTag(xml, "turnoffdataswitch") == "1"
        if (day == null && resolvedLimit == null && threshold == null) return null
        return StartDateParsed(day, resolvedLimit, threshold, turnOff)
    }

    fun parseDeviceInformationXml(xml: String): DeviceInformationParsed? {
        val dev = nonEmpty(parseXmlTag(xml, "DeviceName")) ?: nonEmpty(parseXmlTag(xml, "devicename"))
        val sn = nonEmpty(parseXmlTag(xml, "SerialNumber"))
        val imei = nonEmpty(parseXmlTag(xml, "Imei"))
        val sw = nonEmpty(parseXmlTag(xml, "SoftwareVersion"))
        val wan = nonEmpty(parseXmlTag(xml, "WanIPAddress"))
        if (dev == null && sn == null && imei == null && sw == null && wan == null) return null
        return DeviceInformationParsed(
            deviceName = dev,
            serialNumber = sn,
            imei = imei,
            hardwareVersion = nonEmpty(parseXmlTag(xml, "HardwareVersion")),
            softwareVersion = sw,
            webUiVersion = nonEmpty(parseXmlTag(xml, "WebUIVersion")),
            macAddress = nonEmpty(parseXmlTag(xml, "MacAddress1")) ?: nonEmpty(parseXmlTag(xml, "MacAddress")),
            wanIpAddress = wan,
            classify = nonEmpty(parseXmlTag(xml, "classify")),
            workMode = nonEmpty(parseXmlTag(xml, "workmode")),
        )
    }

    fun parseDeviceSignalXml(xml: String): DeviceSignalParsed? {
        val rsrp = parseSignedIntMetric(parseXmlTag(xml, "rsrp"))
        val rsrq = parseSignedIntMetric(parseXmlTag(xml, "rsrq"))
        val rssi = parseSignedIntMetric(parseXmlTag(xml, "rssi"))
        val sinr = parseSignedIntMetric(parseXmlTag(xml, "sinr"))
        val cell = nonEmpty(parseXmlTag(xml, "cell_id"))
        val band = nonEmpty(parseXmlTag(xml, "band"))
        if (listOf(rsrp, rsrq, rssi, sinr, cell, band).all { it == null }) return null
        return DeviceSignalParsed(
            rsrpDbm = rsrp,
            rsrqDb = rsrq,
            rssiDbm = rssi,
            sinrDb = sinr,
            cellId = cell,
            pci = nonEmpty(parseXmlTag(xml, "pci")),
            band = band,
            ulBandwidth = nonEmpty(parseXmlTag(xml, "ulbandwidth")),
            dlBandwidth = nonEmpty(parseXmlTag(xml, "dlbandwidth")),
            enodebId = nonEmpty(parseXmlTag(xml, "enodeb_id")),
            tac = nonEmpty(parseXmlTag(xml, "tac")),
            earfcn = nonEmpty(parseXmlTag(xml, "earfcn")),
            dlFrequency = nonEmpty(parseXmlTag(xml, "dlfrequency")),
            ulFrequency = nonEmpty(parseXmlTag(xml, "ulfrequency")),
            txPower = nonEmpty(parseXmlTag(xml, "txpower")),
        )
    }

    fun parseDetailedSignalXml(
        signalXml: String,
        antennaSetXml: String?,
        antennaTypeXml: String?,
    ): RouterDetailedSignalSnapshot {
        val base = parseDeviceSignalXml(signalXml)
        val rsrqDouble = nonEmpty(parseXmlTag(signalXml, "rsrq"))?.let { raw ->
            raw.replace("&gt;=", "")
                .replace("&lt;=", "")
                .replace(">=", "")
                .replace("<=", "")
                .replace("dB", "", ignoreCase = true)
                .trim()
                .toDoubleOrNull()
        }
        val rawAntMode = antennaSetXml?.let { nonEmpty(parseXmlTag(it, "antennasettype")) } ?: "0"
        val antMode = RouterAntennaMode.entries.firstOrNull { it.wireCode == rawAntMode } ?: RouterAntennaMode.AUTO
        val ant1 = antennaTypeXml?.let { nonEmpty(parseXmlTag(it, "antenna1insertstatus")) } == "1"
        val ant2 = antennaTypeXml?.let { nonEmpty(parseXmlTag(it, "antenna2insertstatus")) } == "1"
        return RouterDetailedSignalSnapshot(
            rsrpDbm = base?.rsrpDbm,
            rsrqDb = rsrqDouble,
            rssiDbm = base?.rssiDbm,
            sinrDb = base?.sinrDb,
            band = base?.band,
            cellId = base?.cellId,
            enodebId = base?.enodebId,
            pci = base?.pci,
            tac = base?.tac,
            dlBandwidth = base?.dlBandwidth,
            ulBandwidth = base?.ulBandwidth,
            earfcn = base?.earfcn,
            dlFrequency = base?.dlFrequency,
            ulFrequency = base?.ulFrequency,
            txPower = base?.txPower,
            antennaMode = antMode,
            antenna1ExternalInserted = ant1,
            antenna2ExternalInserted = ant2,
        )
    }

    fun parseNotificationsUnread(xml: String): Int? =
        parseXmlTag(xml, "UnreadMessage")?.toIntOrNull()

    fun sanitizeIpv4OrHostIp(raw: String?): String {
        raw ?: return "--"
        val parts = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        return parts.firstOrNull { SubnetCalculator.parseIPv4(it) != null } ?: parts.firstOrNull() ?: "--"
    }

    fun parseHostListXml(xml: String): List<RouterConnectedDevice> {
        val re = Regex("<Host\\b[^>]*>(.*?)</Host>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.findAll(xml).map { m ->
            val block = m.groupValues[1]
            val mac = nonEmpty(parseXmlTag(block, "MacAddress"))
                ?: nonEmpty(parseXmlTag(block, "MACAddress"))
                ?: ""
            val rawIp = nonEmpty(parseXmlTag(block, "IpAddress")) ?: nonEmpty(parseXmlTag(block, "IPAddress"))
            val ip = sanitizeIpv4OrHostIp(rawIp)
            val host = nonEmpty(parseXmlTag(block, "ActualName"))
                ?: nonEmpty(parseXmlTag(block, "HostName"))
                ?: "Device"
            val assoc = parseXmlTag(block, "AssociatedTime")?.toIntOrNull()
            val freq = nonEmpty(parseXmlTag(block, "Frequency"))
            val baseIface = nonEmpty(parseXmlTag(block, "InterfaceType"))
            val iface = formatInterface(baseIface, freq)
            val active = parseXmlTag(block, "Active")?.let { it == "1" || it.equals("true", true) } ?: true
            val rxBytes = parseXmlTag(block, "RxBytes")?.toLongOrNull()
                ?: parseXmlTag(block, "RxKBytes")?.toLongOrNull()?.times(1000L)
                ?: 0L
            val txBytes = parseXmlTag(block, "TxBytes")?.toLongOrNull()
                ?: parseXmlTag(block, "TxKBytes")?.toLongOrNull()?.times(1000L)
                ?: 0L
            RouterConnectedDevice(
                macAddress = mac,
                ipAddress = ip,
                hostName = host,
                interfaceType = iface ?: "Wi-Fi",
                isActive = active,
                rxBytes = rxBytes,
                txBytes = txBytes,
                connectedSeconds = assoc,
            )
        }.toList()
    }

    fun parseLanHostInfo(payload: String): List<RouterConnectedDevice> {
        val trimmed = payload.trim()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val parsedJson = parseJsonHostPayload(trimmed)
            if (parsedJson.isNotEmpty()) return parsedJson
        }
        return parseHostListXml(payload)
    }

    private fun parseJsonHostPayload(trimmed: String): List<RouterConnectedDevice> = runCatching {
        val elem = Json.parseToJsonElement(trimmed)
        val array: JsonArray? = when (elem) {
            is JsonArray -> elem
            is JsonObject -> when (val hostsAny = elem["Hosts"]) {
                is JsonArray -> hostsAny
                is JsonObject -> hostsAny["Host"] as? JsonArray
                else -> elem["Host"] as? JsonArray
            }
            else -> null
        }
        array?.mapNotNull { item -> (item as? JsonObject)?.let(::parseJsonHostObject) }.orEmpty()
    }.getOrDefault(emptyList())

    private fun parseJsonHostObject(obj: JsonObject): RouterConnectedDevice? {
        fun str(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
            (obj[k] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        }
        fun numLong(vararg keys: String): Long? = keys.firstNotNullOfOrNull { k ->
            val prim = obj[k] as? JsonPrimitive ?: return@firstNotNullOfOrNull null
            prim.contentOrNull?.trim()?.toDoubleOrNull()?.roundToLong()
        }
        fun numInt(vararg keys: String): Int? = numLong(*keys)?.toInt()

        val mac = str("MACAddress", "MacAddress", "mac") ?: ""
        val ip = sanitizeIpv4OrHostIp(str("IPAddress", "IpAddress", "ip"))
        if (mac.isEmpty() && ip == "--") return null
        val host = str("ActualName", "HostName", "DeviceName", "Name") ?: "Device"
        val rx = numLong("RxBytes") ?: numLong("RxKBytes")?.times(1000L) ?: 0L
        val tx = numLong("TxBytes") ?: numLong("TxKBytes")?.times(1000L) ?: 0L
        val activeRaw = str("Active", "IsActive")
        val isActive = when {
            activeRaw == null -> true
            activeRaw == "1" || activeRaw.equals("true", true) -> true
            else -> false
        }
        return RouterConnectedDevice(
            macAddress = mac,
            ipAddress = ip,
            hostName = host,
            interfaceType = formatInterface(str("InterfaceType", "AddressSource"), str("Frequency")) ?: "Wi-Fi",
            isActive = isActive,
            rssiDbm = numInt("rssi", "RSSI"),
            rateMbps = numInt("rate", "Rate"),
            rxBytes = rx,
            txBytes = tx,
            connectedSeconds = numInt("AssociatedTime", "OnlineTime"),
        )
    }

    fun mergeConnectedDevices(
        wlanHosts: List<RouterConnectedDevice>,
        lanHosts: List<RouterConnectedDevice>,
        blockedMacs: Set<String>,
        staticLeases: List<RouterStaticDhcpLease> = emptyList(),
    ): List<RouterConnectedDevice> {
        val byMac = LinkedHashMap<String, RouterConnectedDevice>()
        val normalizedBlocked = blockedMacs.map { MacAddressUtils.normalizeMac(it) ?: it.trim().lowercase(Locale.US) }.toSet()
        val staticMacs = staticLeases.map { MacAddressUtils.normalizeMac(it.macAddress) ?: it.macAddress.trim().lowercase(Locale.US) }.toSet()

        fun keyFor(dev: RouterConnectedDevice): String =
            if (dev.macAddress.isBlank()) dev.ipAddress else (MacAddressUtils.normalizeMac(dev.macAddress) ?: dev.macAddress.trim().lowercase(Locale.US))

        for (h in wlanHosts) {
            val k = keyFor(h)
            byMac[k] = h.copy(
                isBlocked = k in normalizedBlocked,
                isStaticIpPinned = k in staticMacs,
            )
        }
        for (l in lanHosts) {
            val k = keyFor(l)
            val existing = byMac[k]
            byMac[k] = if (existing != null) {
                existing.copy(
                    hostName = if (l.hostName != "Device" && l.hostName.isNotEmpty()) l.hostName else existing.hostName,
                    ipAddress = if (l.ipAddress != "--" && l.ipAddress.isNotEmpty()) l.ipAddress else existing.ipAddress,
                    macAddress = l.macAddress.ifEmpty { existing.macAddress },
                    connectedSeconds = l.connectedSeconds ?: existing.connectedSeconds,
                    interfaceType = l.interfaceType.ifEmpty { existing.interfaceType },
                    isActive = l.isActive,
                    isBlocked = k in normalizedBlocked,
                    rxBytes = maxOf(l.rxBytes, existing.rxBytes),
                    txBytes = maxOf(l.txBytes, existing.txBytes),
                    rssiDbm = l.rssiDbm ?: existing.rssiDbm,
                    rateMbps = l.rateMbps ?: existing.rateMbps,
                    isStaticIpPinned = k in staticMacs,
                )
            } else {
                l.copy(
                    isBlocked = k in normalizedBlocked,
                    isStaticIpPinned = k in staticMacs,
                )
            }
        }
        for (b in normalizedBlocked) {
            if (b !in byMac) {
                byMac[b] = RouterConnectedDevice(
                    macAddress = b.uppercase(Locale.US),
                    ipAddress = "--",
                    hostName = "Blocked Device",
                    interfaceType = "Wi-Fi",
                    isActive = false,
                    isBlocked = true,
                    isStaticIpPinned = b in staticMacs,
                )
            }
        }
        return byMac.values.toList()
    }

    fun parseDhcpSettingsXml(xml: String): RouterDHCPSettings? {
        val ip = nonEmpty(parseXmlTag(xml, "DhcpIPAddress"))
        val startIp = nonEmpty(parseXmlTag(xml, "DhcpStartIPAddress"))
        if (ip == null && startIp == null && parseXmlTag(xml, "PrimaryDns") == null) return null
        return RouterDHCPSettings(
            dhcpIpAddress = ip ?: "192.168.1.1",
            dhcpLanNetmask = nonEmpty(parseXmlTag(xml, "DhcpLanNetmask")) ?: "255.255.255.0",
            dhcpStatus = (parseXmlTag(xml, "DhcpStatus") ?: "1") == "1",
            dhcpStartIpAddress = startIp ?: "192.168.1.100",
            dhcpEndIpAddress = nonEmpty(parseXmlTag(xml, "DhcpEndIPAddress")) ?: "192.168.1.200",
            dhcpLeaseTime = parseXmlTag(xml, "DhcpLeaseTime")?.toIntOrNull() ?: 86400,
            dnsStatus = parseXmlTag(xml, "DnsStatus")?.toIntOrNull() ?: 1,
            primaryDns = nonEmpty(parseXmlTag(xml, "PrimaryDns")) ?: "",
            secondaryDns = nonEmpty(parseXmlTag(xml, "SecondaryDns")) ?: "",
            showDnsSetting = (parseXmlTag(xml, "ShowDnsSetting") ?: "1") == "1",
        )
    }

    fun buildDhcpSettingsXml(settings: RouterDHCPSettings): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<DhcpIPAddress>${xmlEscaped(settings.dhcpIpAddress)}</DhcpIPAddress>" +
            "<DhcpLanNetmask>${xmlEscaped(settings.dhcpLanNetmask)}</DhcpLanNetmask>" +
            "<DhcpStatus>${if (settings.dhcpStatus) 1 else 0}</DhcpStatus>" +
            "<DhcpStartIPAddress>${xmlEscaped(settings.dhcpStartIpAddress)}</DhcpStartIPAddress>" +
            "<DhcpEndIPAddress>${xmlEscaped(settings.dhcpEndIpAddress)}</DhcpEndIPAddress>" +
            "<DhcpLeaseTime>${settings.dhcpLeaseTime}</DhcpLeaseTime>" +
            "<DnsStatus>${settings.dnsStatus}</DnsStatus>" +
            "<PrimaryDns>${xmlEscaped(settings.primaryDns)}</PrimaryDns>" +
            "<SecondaryDns>${xmlEscaped(settings.secondaryDns)}</SecondaryDns>" +
            "</request>"

    fun parseMacFilterBlacklistXml(xml: String): Set<String> {
        val blocked = linkedSetOf<String>()
        if (xml.contains("<macfilters>") || xml.contains("<macfilter>") || xml.contains("<policy>")) {
            val (policy, entries) = parseSecurityMacFilterXml(xml)
            if (policy == "2") {
                entries.filter { it.enabled }
                    .mapNotNull { MacAddressUtils.normalizeMac(it.mac) }
                    .filter { it.contains(':') && it.length >= 11 }
                    .forEach { blocked += it }
            }
            if (!xml.contains("<Ssid") && !xml.contains("<ssid") && !xml.contains("WifiMacFilter")) {
                return blocked
            }
        }
        val ssidRe = Regex("<Ssid\\b[^>]*>(.*?)</Ssid>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val ssidMatches = ssidRe.findAll(xml).toList()
        if (ssidMatches.isNotEmpty()) {
            for (m in ssidMatches) {
                val block = m.groupValues[1]
                val status = nonEmpty(parseXmlTag(block, "WifiMacFilterStatus"))
                    ?: nonEmpty(parseXmlTag(block, "wifimacfilterstatus"))
                if (status == null || status == "2") {
                    extractBlockedMacsFromBlock(block, blocked)
                }
            }
            return blocked
        }
        val status = nonEmpty(parseXmlTag(xml, "WifiMacFilterStatus"))
            ?: nonEmpty(parseXmlTag(xml, "wifimacfilterstatus"))
        if (status == null || status == "2") {
            extractBlockedMacsFromBlock(xml, blocked)
        }
        return blocked
    }

    private fun extractBlockedMacsFromBlock(block: String, out: MutableSet<String>) {
        val re = Regex(
            "<(?:WifiMacFilterMac\\d+|MacAddress|mac)\\b[^>]*>(.*?)</(?:WifiMacFilterMac\\d+|MacAddress|mac)>",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        for (m in re.findAll(block)) {
            val mac = MacAddressUtils.normalizeMac(m.groupValues[1]) ?: continue
            if (mac.contains(':') && mac.length >= 11) out += mac
        }
    }

    fun parseSecurityMacFilterXml(xml: String): Pair<String, List<SecurityMacFilterEntry>> {
        val policy = nonEmpty(parseXmlTag(xml, "policy")) ?: "2"
        val re = Regex("<macfilter\\b[^>]*>(.*?)</macfilter>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val entries = re.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val mac = nonEmpty(parseXmlTag(block, "value")) ?: nonEmpty(parseXmlTag(block, "mac")) ?: return@mapNotNull null
            val enabled = (nonEmpty(parseXmlTag(block, "status")) ?: "1") != "0"
            SecurityMacFilterEntry(mac.uppercase(Locale.US), enabled)
        }.toList()
        return policy to entries
    }

    fun buildSecurityMacFilterXml(entries: List<SecurityMacFilterEntry>, policy: String = "2"): String {
        val items = entries.filter { it.mac.trim().isNotEmpty() }.joinToString("") { entry ->
            "<macfilter><value>${xmlEscaped(entry.mac.uppercase(Locale.US))}</value><status>${if (entry.enabled) 1 else 0}</status></macfilter>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><policy>${xmlEscaped(policy)}</policy><macfilters>$items</macfilters></request>"
    }

    fun buildUpdatedMultiMacFilterXml(
        existingXml: String,
        targetMac: String,
        hostName: String,
        blocked: Boolean,
    ): String {
        val normalizedTarget = targetMac.uppercase(Locale.US)
        fun updatedSlotBlock(ssidBlock: String): String {
            val pairs = mutableListOf<Pair<String, String>>()
            for (idx in 0 until 32) {
                val mac = nonEmpty(parseXmlTag(ssidBlock, "WifiMacFilterMac$idx"))?.uppercase(Locale.US) ?: ""
                val host = nonEmpty(parseXmlTag(ssidBlock, "wifihostname$idx")) ?: ""
                if (mac.isNotEmpty()) pairs += mac to host
            }
            if (blocked) {
                if (pairs.none { it.first == normalizedTarget }) {
                    pairs += normalizedTarget to hostName.ifEmpty { "Device" }
                }
            } else {
                pairs.removeAll { it.first == normalizedTarget }
            }
            var updated = ssidBlock
            if (parseXmlTag(updated, "Index") == null) updated = "<Index>0</Index>$updated"
            val filterStatus = if (pairs.isEmpty()) "0" else "2"
            updated = upsertXmlTag(updated, "WifiMacFilterStatus", filterStatus)
            for (idx in 0 until 10) {
                val valMac = pairs.getOrNull(idx)?.first ?: ""
                val valHost = pairs.getOrNull(idx)?.second?.let(::xmlEscaped) ?: ""
                updated = upsertXmlTag(updated, "WifiMacFilterMac$idx", valMac)
                updated = upsertXmlTag(updated, "wifihostname$idx", valHost)
            }
            return updated
        }

        val ssidRe = Regex("<Ssid\\b[^>]*>(.*?)</Ssid>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val matches = ssidRe.findAll(existingXml).toList()
        if (matches.isNotEmpty()) {
            val blocksXml = matches.joinToString("") { m ->
                val block = m.groupValues[1]
                val idxStr = nonEmpty(parseXmlTag(block, "Index"))
                val statusStr = nonEmpty(parseXmlTag(block, "WifiMacFilterStatus"))
                val shouldUpdate = matches.size == 1 || idxStr == "0" || idxStr == "5" || statusStr == "2"
                val finalBlock = if (shouldUpdate) updatedSlotBlock(block) else block
                "<Ssid>$finalBlock</Ssid>"
            }
            return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><Ssids>$blocksXml</Ssids></request>"
        }
        val stripped = updatedSlotBlock(existingXml)
            .replace(Regex("<\\?xml[^>]*\\?>"), "")
            .replace("<response>", "")
            .replace("</response>", "")
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><Ssids><Ssid>$stripped</Ssid></Ssids></request>"
    }

    private fun upsertXmlTag(xml: String, tag: String, newValue: String): String {
        val esc = Regex.escape(tag)
        val openClose = Regex("<$esc\\b[^>]*>.*?</$esc>", setOf(RegexOption.DOT_MATCHES_ALL))
        if (openClose.containsMatchIn(xml)) return openClose.replaceFirst(xml, "<$tag>$newValue</$tag>")
        val selfClose = Regex("<$esc\\s*/>")
        if (selfClose.containsMatchIn(xml)) return selfClose.replaceFirst(xml, "<$tag>$newValue</$tag>")
        return "$xml<$tag>$newValue</$tag>"
    }

    fun parseDialupProfilesXml(xml: String): Pair<String, List<RouterAPNProfile>> {
        val currentIdx = nonEmpty(parseXmlTag(xml, "CurrentProfile")) ?: "1"
        val re = Regex("<Profile\\b[^>]*>(.*?)</Profile>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val profiles = re.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val idx = nonEmpty(parseXmlTag(block, "Index")) ?: return@mapNotNull null
            RouterAPNProfile(
                index = idx,
                name = parseXmlTag(block, "Name") ?: "Profile $idx",
                apnIsStatic = (parseXmlTag(block, "ApnIsStatic") ?: "0") == "1",
                apnName = parseXmlTag(block, "ApnName") ?: "",
                dialupNum = nonEmpty(parseXmlTag(block, "DialupNum")) ?: "*99#",
                username = parseXmlTag(block, "Username") ?: "",
                authMode = nonEmpty(parseXmlTag(block, "AuthMode")) ?: "0",
                dnsIsStatic = (parseXmlTag(block, "DnsIsStatic") ?: "0") == "1",
                primaryDns = parseXmlTag(block, "PrimaryDns") ?: "",
                secondaryDns = parseXmlTag(block, "SecondaryDns") ?: "",
                readOnly = parseXmlTag(block, "ReadOnly")?.toIntOrNull() ?: 0,
                ipType = nonEmpty(parseXmlTag(block, "iptype")) ?: "2",
            )
        }.toList()
        return currentIdx to profiles
    }

    fun buildDialupProfileWriteXml(
        profile: RouterAPNProfile,
        deleteIndex: String? = null,
        setDefaultIndex: String? = null,
        modifyAction: Int = 1,
        encryptedPassword: String = "",
    ): String {
        val defIdx = setDefaultIndex ?: profile.index
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<Delete>${xmlEscaped(deleteIndex ?: "0")}</Delete>" +
            "<SetDefault>${xmlEscaped(defIdx)}</SetDefault>" +
            "<Modify>$modifyAction</Modify>" +
            "<Profile>" +
            "<Index>${xmlEscaped(profile.index)}</Index>" +
            "<IsValid>1</IsValid>" +
            "<Name>${xmlEscaped(profile.name)}</Name>" +
            "<ApnIsStatic>${if (profile.apnIsStatic) 1 else 0}</ApnIsStatic>" +
            "<ApnName>${xmlEscaped(profile.apnName)}</ApnName>" +
            "<DialupNum>${xmlEscaped(profile.dialupNum)}</DialupNum>" +
            "<Username>${xmlEscaped(profile.username)}</Username>" +
            "<Password>${xmlEscaped(encryptedPassword)}</Password>" +
            "<AuthMode>${xmlEscaped(profile.authMode)}</AuthMode>" +
            "<DnsIsStatic>${if (profile.dnsIsStatic) 1 else 0}</DnsIsStatic>" +
            "<PrimaryDns>${xmlEscaped(profile.primaryDns)}</PrimaryDns>" +
            "<SecondaryDns>${xmlEscaped(profile.secondaryDns)}</SecondaryDns>" +
            "<ReadOnly>${profile.readOnly}</ReadOnly>" +
            "<iptype>${xmlEscaped(profile.ipType)}</iptype>" +
            "</Profile></request>"
    }

    fun sanitizeUrlFilterDomain(raw: String): String {
        var cleaned = raw.trim().lowercase(Locale.US)
        cleaned = cleaned.removePrefix("https://").removePrefix("http://")
        cleaned = cleaned.substringBefore('/').substringBefore(':').trimEnd('.').trim()
        return cleaned
    }

    fun parseUrlFilterXml(xml: String): List<RouterURLFilterEntry> {
        val re = Regex("<urlfilter\\b[^>]*>(.*?)</urlfilter>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val dom = nonEmpty(parseXmlTag(block, "value")) ?: nonEmpty(parseXmlTag(block, "url")) ?: return@mapNotNull null
            val enabled = (parseXmlTag(block, "status") ?: "1") == "1"
            RouterURLFilterEntry(domain = dom, enabled = enabled, isWhitelist = false)
        }.toList()
    }

    fun buildUrlFilterXml(rules: List<RouterURLFilterEntry>): String {
        val items = rules.take(32).joinToString("") { r ->
            val dom = xmlEscaped(sanitizeUrlFilterDomain(r.domain))
            "<urlfilter><value>$dom</value><status>${if (r.enabled) 1 else 0}</status></urlfilter>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><urlfilters>$items</urlfilters></request>"
    }

    fun parseLanIpFilterXml(xml: String): List<RouterIPFilterRule> {
        val re = Regex("<IPFilter\\b[^>]*>(.*?)</IPFilter>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val wan = nonEmpty(parseXmlTag(block, "LanIPFilterWanStartAddress")) ?: return@mapNotNull null
            val proto = nonEmpty(parseXmlTag(block, "LanIPFilterProtocol")) ?: "0"
            val status = (nonEmpty(parseXmlTag(block, "LanIPFilterStatus")) ?: "1") != "0"
            val lan = nonEmpty(parseXmlTag(block, "LanIPFilterLanStartAddress"))
            val policy = nonEmpty(parseXmlTag(block, "LanIPFilterPolicy")) ?: "1"
            val flag = nonEmpty(parseXmlTag(block, "LanIPFilterFlag"))
            val isV6 = flag == "1" || wan.contains(':')
            RouterIPFilterRule(
                protocolCode = proto,
                status = status,
                lanStartAddress = lan ?: if (isV6) "::" else "0.0.0.0",
                wanStartAddress = wan,
                policy = policy,
                isIPv6 = isV6,
            )
        }.toList()
    }

    fun buildLanIpFilterXml(rules: List<RouterIPFilterRule>): String {
        val items = rules.take(32).joinToString("") { rule ->
            val lan = rule.lanStartAddress.trim().ifEmpty { if (rule.isIPv6) "::" else "0.0.0.0" }
            val mask = if (rule.isIPv6) "" else "0"
            val prefix = if (rule.isIPv6) "128" else "0"
            val flag = if (rule.isIPv6) "1" else "0"
            val hasPorts = rule.protocolCode in setOf("0", "6", "17")
            val startPort = if (hasPorts) "1" else ""
            val endPort = if (hasPorts) "65535" else ""
            "<IPFilter>" +
                "<LanIPFilterProtocol>${xmlEscaped(rule.protocolCode)}</LanIPFilterProtocol>" +
                "<LanIPFilterStatus>${if (rule.status) 1 else 0}</LanIPFilterStatus>" +
                "<LanIPFilterLanStartAddress>${xmlEscaped(lan)}</LanIPFilterLanStartAddress>" +
                "<LanIPFilterLanEndAddress></LanIPFilterLanEndAddress>" +
                "<LanIPFilterLanStartPort>$startPort</LanIPFilterLanStartPort>" +
                "<LanIPFilterLanEndPort>$endPort</LanIPFilterLanEndPort>" +
                "<LanIPFilterWanStartAddress>${xmlEscaped(rule.wanStartAddress)}</LanIPFilterWanStartAddress>" +
                "<LanIPFilterWanEndAddress></LanIPFilterWanEndAddress>" +
                "<LanIPFilterWanStartPort>$startPort</LanIPFilterWanStartPort>" +
                "<LanIPFilterWanEndPort>$endPort</LanIPFilterWanEndPort>" +
                "<LanIPFilterSrcStartIPMask>$mask</LanIPFilterSrcStartIPMask>" +
                "<LanIPFilterDestStartIPMask>$mask</LanIPFilterDestStartIPMask>" +
                "<LanIPFilterSrcPreFix>$prefix</LanIPFilterSrcPreFix>" +
                "<LanIPFilterDestPreFix>$prefix</LanIPFilterDestPreFix>" +
                "<LanIPFilterPolicy>${xmlEscaped(rule.policy)}</LanIPFilterPolicy>" +
                "<LanIPFilterFlag>$flag</LanIPFilterFlag>" +
                "</IPFilter>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><IPFilters>$items</IPFilters></request>"
    }

    fun parseNetModeXml(xml: String, listXml: String? = null): RouterNetModeConfig? {
        val mode = nonEmpty(parseXmlTag(xml, "NetworkMode")) ?: return null
        val netBand = nonEmpty(parseXmlTag(xml, "NetworkBand")) ?: "2000000400000"
        val lteBand = (nonEmpty(parseXmlTag(xml, "LTEBand")) ?: "1A008080085").uppercase(Locale.US)
        var supportedMask = RouterLTEBandInfo.ALL_SUPPORTED_MASK
        if (listXml != null) {
            val re = Regex("<LTEBand\\b[^>]*>.*?<Value>(.*?)</Value>.*?</LTEBand>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            var found = 0L
            for (m in re.findAll(listXml)) {
                val hex = m.groupValues[1].trim().lowercase(Locale.US)
                if (hex != "7fffffffffffffff") {
                    val parsed = hex.toLongOrNull(16)
                    if (parsed != null && parsed > 0L) found = found or parsed
                }
            }
            if (found > 0L) supportedMask = found
        }
        return RouterNetModeConfig(mode, netBand, lteBand, supportedMask)
    }

    fun buildNetModeXml(networkMode: String, networkBand: String, lteBandHex: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request>" +
            "<NetworkMode>${xmlEscaped(networkMode)}</NetworkMode>" +
            "<NetworkBand>${xmlEscaped(networkBand)}</NetworkBand>" +
            "<LTEBand>${xmlEscaped(lteBandHex.uppercase(Locale.US))}</LTEBand></request>"

    fun parseHardwareTimeRulesXml(xml: String): Pair<List<RouterHardwareTimeRule>, Int> {
        val maxNum = parseXmlTag(xml, "TimeRuleMaxNum")?.toIntOrNull() ?: 16
        val re = Regex("<TimeControlRule\\b[^>]*>(.*?)</TimeControlRule>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val rules = re.findAll(xml).mapIndexedNotNull { idx, m ->
            val block = m.groupValues[1]
            val mac = nonEmpty(parseXmlTag(block, "DevicesMAC")) ?: return@mapIndexedNotNull null
            val id = nonEmpty(parseXmlTag(block, "ID")) ?: idx.toString()
            val name = nonEmpty(parseXmlTag(block, "DevicesName"))?.let(::htmlUnescaped) ?: mac
            RouterHardwareTimeRule(
                index = id,
                ruleName = name,
                macAddress = mac,
                enabled = (nonEmpty(parseXmlTag(block, "Enable")) ?: "0") == "1",
                startTime = nonEmpty(parseXmlTag(block, "StartTime")) ?: "00:00",
                endTime = nonEmpty(parseXmlTag(block, "EndTime")) ?: "00:00",
                weekEnable = normalizeWeekEnable(nonEmpty(parseXmlTag(block, "WeekEnable")) ?: "1111111"),
            )
        }.toList()
        return rules to maxNum
    }

    fun normalizeWeekEnable(raw: String): String {
        val bits = raw.filter { it == '0' || it == '1' }
        return if (bits.length == 7) bits else bits.padEnd(7, '1').take(7)
    }

    fun buildHardwareTimeRuleActionXml(action: String, rule: RouterHardwareTimeRule): String {
        val week7 = normalizeWeekEnable(rule.weekEnable)
        val modeVal = if (week7 == "1111111") 0 else 1
        val macUpper = rule.macAddress.trim().uppercase(Locale.US)
        val safeName = rule.ruleName.trim().ifEmpty { macUpper }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><TimeControlRules><TimeControlRule>" +
            "<Action>${xmlEscaped(action)}</Action>" +
            "<Enable>${if (rule.enabled) 1 else 0}</Enable>" +
            "<TimeMode>$modeVal</TimeMode>" +
            "<ID>${xmlEscaped(rule.index)}</ID>" +
            "<DevicesMACs><DevicesMAC>${xmlEscaped(macUpper)}</DevicesMAC></DevicesMACs>" +
            "<DevicesNames><DevicesName>${xmlEscaped(safeName)}</DevicesName></DevicesNames>" +
            "<WeekEnable>$week7</WeekEnable>" +
            "<StartTime>${xmlEscaped(rule.startTime)}</StartTime>" +
            "<EndTime>${xmlEscaped(rule.endTime)}</EndTime>" +
            "</TimeControlRule></TimeControlRules></request>"
    }

    fun parseStaticDhcpLeasesXml(xml: String): List<RouterStaticDhcpLease> {
        val re = Regex("<Host\\b[^>]*>(.*?)</Host>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.findAll(xml).mapIndexedNotNull { idx, m ->
            val block = m.groupValues[1]
            val mac = nonEmpty(parseXmlTag(block, "HostHw")) ?: return@mapIndexedNotNull null
            val ip = nonEmpty(parseXmlTag(block, "HostIp")) ?: return@mapIndexedNotNull null
            val indexStr = parseXmlTag(block, "index")?.trim() ?: (idx + 1).toString()
            val name = nonEmpty(parseXmlTag(block, "hostname"))?.let(::htmlUnescaped) ?: mac.uppercase(Locale.US)
            RouterStaticDhcpLease(index = indexStr, hostname = name, macAddress = mac, ipAddress = ip)
        }.toList()
    }

    fun buildStaticDhcpLeasesXml(leases: List<RouterStaticDhcpLease>): String {
        val items = leases.mapIndexed { idx, lease ->
            val name = lease.hostname.ifEmpty { lease.macAddress.uppercase(Locale.US) }
            "<Host><index>${idx + 1}</index><hostname>${xmlEscaped(name)}</hostname>" +
                "<HostHw>${xmlEscaped(lease.macAddress.uppercase(Locale.US))}</HostHw>" +
                "<HostIp>${xmlEscaped(lease.ipAddress)}</HostIp></Host>"
        }.joinToString("")
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request><Hosts>$items</Hosts></request>"
    }

    fun parseSmsListXml(xml: String): List<RouterSMSMessage> {
        val re = Regex("<Message\\b[^>]*>(.*?)</Message>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return re.findAll(xml).mapNotNull { m ->
            val block = m.groupValues[1]
            val idx = nonEmpty(parseXmlTag(block, "Index")) ?: return@mapNotNull null
            val phone = nonEmpty(parseXmlTag(block, "Phone"))?.let(::htmlUnescaped) ?: "Unknown"
            val content = parseXmlTag(block, "Content")?.let(::htmlUnescaped) ?: ""
            val date = nonEmpty(parseXmlTag(block, "Date")) ?: ""
            val smstat = nonEmpty(parseXmlTag(block, "Smstat")) ?: "1"
            RouterSMSMessage(index = idx, phone = phone, content = content, date = date, isUnread = smstat == "0")
        }.toList()
    }

    fun selectVerificationToken(headers: okhttp3.Headers): String? {
        for (i in 0 until headers.size) {
            if (headers.name(i).equals("__RequestVerificationTokenOne", ignoreCase = true)) {
                nonEmpty(headers.value(i))?.let { return it }
            }
        }
        for (i in 0 until headers.size) {
            if (headers.name(i).equals("__RequestVerificationToken", ignoreCase = true)) {
                nonEmpty(headers.value(i))?.let { return it }
            }
        }
        return null
    }

    fun extractSessionCookie(headers: okhttp3.Headers): String? {
        val re = Regex("SessionID=[^;,\\s]+")
        for (i in 0 until headers.size) {
            if (headers.name(i).equals("Set-Cookie", ignoreCase = true)) {
                re.find(headers.value(i))?.value?.let { return it }
            }
        }
        return null
    }

    fun networkTypeDescription(typeEx: String?, type: String?, rat: String?): String =
        when (typeEx) {
            "111" -> "5G NR"
            "1011" -> "4G+ (LTE-A)"
            "101" -> "4G (LTE)"
            "64" -> "3G+ (DC-HSPA+)"
            "41", "42", "43", "44", "45" -> "3G (HSPA+)"
            else -> when (type) {
                "19" -> "4G (LTE)"
                "9", "7", "6", "5", "4" -> "3G"
                "3", "2", "1" -> "2G"
                else -> when (rat) {
                    "7" -> "4G (LTE)"
                    "2" -> "3G"
                    "0" -> "2G"
                    else -> "Cellular"
                }
            }
        }

    fun connectionStatusDescription(code: Int?): String = when (code) {
        901 -> "Connected"
        900 -> "Connecting"
        902 -> "Disconnected"
        903 -> "Disconnecting"
        else -> "Unknown"
    }

    private fun parseSignedIntMetric(raw: String?): Int? {
        val trimmed = nonEmpty(raw) ?: return null
        val cleaned = trimmed
            .replace("&gt;=", "")
            .replace("&lt;=", "")
            .replace(">=", "")
            .replace("<=", "")
            .replace(">", "")
            .replace("<", "")
            .replace("dBm", "", ignoreCase = true)
            .replace("dB", "", ignoreCase = true)
            .trim()
        cleaned.toIntOrNull()?.let { return it }
        val numPrefix = cleaned.takeWhile { it.isDigit() || it == '-' || it == '+' || it == '.' }
        return numPrefix.toDoubleOrNull()?.takeIf { it.isFinite() }?.roundToLong()?.toInt()
    }

    private fun formatInterface(baseIface: String?, freq: String?): String? {
        if (freq == null) return baseIface
        return if (!baseIface.isNullOrEmpty() && !baseIface.equals("wireless", ignoreCase = true)) {
            "$baseIface ($freq)"
        } else {
            "Wi-Fi $freq"
        }
    }
}
