package com.myapps.networkmonitor.core.router

import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.PrivateIpGuard
import com.myapps.networkmonitor.core.model.RouterAntennaMode
import com.myapps.networkmonitor.core.model.RouterLTEBandInfo
import com.myapps.networkmonitor.core.model.SubnetCalculator
import java.util.Locale

data class RouterDHCPSettings(
    val dhcpIpAddress: String = "192.168.8.1",
    val dhcpLanNetmask: String = "255.255.255.0",
    val dhcpStatus: Boolean = true,
    val dhcpStartIpAddress: String = "192.168.8.100",
    val dhcpEndIpAddress: String = "192.168.8.200",
    val dhcpLeaseTime: Int = 86400,
    val dnsStatus: Int = 1,
    val primaryDns: String = "",
    val secondaryDns: String = "",
    val showDnsSetting: Boolean = true,
)

data class RouterAPNProfile(
    val index: String,
    val name: String,
    val apnIsStatic: Boolean = false,
    val apnName: String = "",
    val dialupNum: String = "*99#",
    val username: String = "",
    val authMode: String = "0",
    val dnsIsStatic: Boolean = false,
    val primaryDns: String = "",
    val secondaryDns: String = "",
    val readOnly: Int = 0,
    val ipType: String = "2",
)

data class RouterURLFilterEntry(
    val domain: String,
    val enabled: Boolean = true,
    val isWhitelist: Boolean = false,
)

data class RouterIPFilterRule(
    val protocolCode: String = "0",
    val status: Boolean = true,
    val lanStartAddress: String = "0.0.0.0",
    val wanStartAddress: String,
    val policy: String = "1",
    val isIPv6: Boolean = false,
)

data class RouterNetModeConfig(
    val networkMode: String = "00",
    val networkBand: String = "2000000400000",
    val lteBandHex: String = "1A008080085",
    val supportedLteBandMask: Long = RouterLTEBandInfo.ALL_SUPPORTED_MASK,
)

data class RouterDetailedSignalSnapshot(
    val rsrpDbm: Int? = null,
    val rsrqDb: Double? = null,
    val rssiDbm: Int? = null,
    val sinrDb: Int? = null,
    val band: String? = null,
    val cellId: String? = null,
    val enodebId: String? = null,
    val pci: String? = null,
    val tac: String? = null,
    val dlBandwidth: String? = null,
    val ulBandwidth: String? = null,
    val earfcn: String? = null,
    val dlFrequency: String? = null,
    val ulFrequency: String? = null,
    val txPower: String? = null,
    val antennaMode: RouterAntennaMode = RouterAntennaMode.AUTO,
    val antenna1ExternalInserted: Boolean = false,
    val antenna2ExternalInserted: Boolean = false,
)

sealed class RouterControlActionResult {
    abstract val message: String

    data class Success(override val message: String) : RouterControlActionResult()
    data class AuthRequired(override val message: String) : RouterControlActionResult()
    data class UnsupportedByFirmware(override val message: String) : RouterControlActionResult()
    data class Failed(override val message: String) : RouterControlActionResult()

    val isSuccess: Boolean get() = this is Success
}

object RouterSecurityGuard {
    fun isSafeToBlockIp(ip: String, isIPv6: Boolean = ip.contains(':')): Boolean {
        val low = ip.trim().lowercase(Locale.US)
        if (low.isEmpty()) return false
        if (!isIPv6) {
            if (PrivateIpGuard.isPrivateLocalIPv4(low) || PrivateIpGuard.isLoopbackAddress(low)) return false
            if (low == "0.0.0.0" || low.startsWith("169.254.")) return false
            if (low.startsWith("185.228.168.") || low.startsWith("185.228.169.")) return false
            if (low in CleanBrowsingPreset.protectedDnsIps) return false
            return SubnetCalculator.parseIPv4(low) != null
        } else {
            val blockedPrefixes = listOf("fe80:", "fc", "fd", "2a0d:2a00:")
            if (low == "::" || low == "::1" || blockedPrefixes.any { low.startsWith(it) }) return false
            if (low in CleanBrowsingPreset.protectedDnsIps) return false
            return low.contains(':') && runCatching {
                java.net.InetAddress.getByName(low) is java.net.Inet6Address
            }.getOrDefault(false)
        }
    }

    fun isGlobalLanFilterAddress(lanAddress: String): Boolean {
        val trimmed = lanAddress.trim()
        return trimmed.isEmpty() || trimmed == "0.0.0.0" || trimmed == "::"
    }
}
