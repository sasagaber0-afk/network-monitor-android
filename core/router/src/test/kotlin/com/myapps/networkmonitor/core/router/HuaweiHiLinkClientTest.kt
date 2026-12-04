package com.myapps.networkmonitor.core.router

import com.myapps.networkmonitor.core.model.CleanBrowsingPreset
import com.myapps.networkmonitor.core.model.DOH_BYPASS_IPS
import com.myapps.networkmonitor.core.model.RouterHardwareTimeRule
import com.myapps.networkmonitor.core.model.RouterStaticDhcpLease
import com.myapps.networkmonitor.core.network.DirectHttpClientFactory
import com.myapps.networkmonitor.core.network.UdpDnsResolver
import com.myapps.networkmonitor.core.security.InMemorySecretVault
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher

class HuaweiHiLinkClientTest {
    @Test
    fun `HuaweiCrypto SCRAM proof, legacy hash, and RSA encryption match expected behavior`() {
        val salt = HuaweiCrypto.hexToBytes("00112233445566778899aabbccddeeff")
        val salted = HuaweiCrypto.pbkdf2HmacSha256("admin123", salt, 100)
        assertEquals(32, salted.size)

        val authMsg = "aaa,bbb,bbb"
        val proofHex = HuaweiCrypto.computeScramClientProofHex(salted, authMsg)
        assertEquals(64, proofHex.length)

        // Verify Huawei CryptoJS swapped-key math: proof XOR HMAC(SHA256(clientKey), authMsg) == clientKey
        val clientKey = HuaweiCrypto.hmacSha256("Client Key".toByteArray(), salted)
        val storedKey = HuaweiCrypto.sha256(clientKey)
        val sig = HuaweiCrypto.hmacSha256(storedKey, authMsg.toByteArray())
        val recoveredClientKey = ByteArray(32) { idx ->
            (HuaweiCrypto.hexToBytes(proofHex)[idx].toInt() xor sig[idx].toInt()).toByte()
        }
        assertEquals(HuaweiCrypto.bytesToHex(clientKey), HuaweiCrypto.bytesToHex(recoveredClientKey))

        val serverSig = HuaweiCrypto.computeScramServerSignatureHex(salted, authMsg)
        assertEquals(64, serverSig.length)

        val legacy = HuaweiCrypto.computeLegacyPasswordHash("admin", "secret", "tok123")
        assertTrue(legacy.isNotEmpty())

        // Real 2048-bit RSA round-trip
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        val hexCipher = HuaweiCrypto.encryptRsaHex(
            plaintext = "myRouterSecret!",
            modulusHex = pub.modulus.toString(16),
            exponentHex = pub.publicExponent.toString(16),
            useOaep = false,
        )
        assertNotNull(hexCipher)
        val dec = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, kp.private) }
        val decrypted = String(dec.doFinal(HuaweiCrypto.hexToBytes(hexCipher!!)))
        assertEquals("myRouterSecret!", decrypted)
    }

    @Test
    fun `HuaweiXmlCodec parses telemetry, detailed signal, JSON and XML hosts, and firewall builders`() {
        val signalXml = "<response><rsrp>-88dBm</rsrp><rsrq>&gt;=-7dB</rsrq><sinr>&gt;=18dB</sinr><band>3</band><cell_id>123456</cell_id><enodeb_id>482</enodeb_id></response>"
        val detailed = HuaweiXmlCodec.parseDetailedSignalXml(
            signalXml,
            "<response><antennasettype>1</antennasettype></response>",
            "<response><antenna1insertstatus>1</antenna1insertstatus><antenna2insertstatus>0</antenna2insertstatus></response>",
        )
        assertEquals(-88, detailed.rsrpDbm)
        assertEquals(-7.0, detailed.rsrqDb!!, 0.01)
        assertEquals(18, detailed.sinrDb)
        assertTrue(detailed.antenna1ExternalInserted)
        assertFalse(detailed.antenna2ExternalInserted)

        val jsonHosts = """{"Hosts":{"Host":[{"MACAddress":"AA:BB:CC:DD:EE:01","IPAddress":"192.168.8.101;fe80::1","ActualName":"Pixel-9","Active":"1","RxBytes":"50000","TxBytes":"12000"}]}}"""
        val lanHosts = HuaweiXmlCodec.parseLanHostInfo(jsonHosts)
        assertEquals(1, lanHosts.size)
        assertEquals("192.168.8.101", lanHosts.first().ipAddress)

        val wlanXml = "<response><Hosts><Host><MacAddress>aa:bb:cc:dd:ee:01</MacAddress><IpAddress>192.168.8.101</IpAddress><HostName>android</HostName></Host></Hosts></response>"
        val merged = HuaweiXmlCodec.mergeConnectedDevices(
            wlanHosts = HuaweiXmlCodec.parseHostListXml(wlanXml),
            lanHosts = lanHosts,
            blockedMacs = setOf("aa:bb:cc:dd:ee:01"),
            staticLeases = listOf(RouterStaticDhcpLease("1", "Pixel-9", "AA:BB:CC:DD:EE:01", "192.168.8.101")),
        )
        assertEquals(1, merged.size)
        assertTrue(merged.first().isBlocked)
        assertTrue(merged.first().isStaticIpPinned)
        assertEquals("Pixel-9", merged.first().hostName)

        val updatedWifiFilter = HuaweiXmlCodec.buildUpdatedMultiMacFilterXml(
            "<response><Ssids><Ssid><Index>0</Index><WifiMacFilterStatus>0</WifiMacFilterStatus><WifiMacFilterMac0></WifiMacFilterMac0></Ssid></Ssids></response>",
            "AA:BB:CC:DD:EE:01",
            "Pixel-9",
            blocked = true,
        )
        assertTrue(updatedWifiFilter.contains("<WifiMacFilterStatus>2</WifiMacFilterStatus>"))
        assertTrue(updatedWifiFilter.contains("AA:BB:CC:DD:EE:01"))

        val timeXml = HuaweiXmlCodec.buildHardwareTimeRuleActionXml(
            "1",
            RouterHardwareTimeRule("0", "Bedtime", "AA:BB:CC:DD:EE:01", true, "22:00", "06:00", "1111100"),
        )
        assertTrue(timeXml.contains("<TimeMode>1</TimeMode>"))
        assertTrue(timeXml.contains("22:00"))

        val sms = HuaweiXmlCodec.parseSmsListXml("<response><Messages><Message><Index>40001</Index><Phone>Vodafone</Phone><Content>كود التفعيل OTP هو 849201</Content><Smstat>0</Smstat></Message></Messages></response>")
        assertEquals(1, sms.size)
        assertEquals("849201", sms.first().extractedOtp)
        assertTrue(sms.first().isUnread)

        assertFalse(RouterSecurityGuard.isSafeToBlockIp("185.228.168.168", false))
        assertFalse(RouterSecurityGuard.isSafeToBlockIp("192.168.8.1", false))
        assertTrue(RouterSecurityGuard.isSafeToBlockIp("1.1.1.1", false))
    }

    @Test
    fun `HuaweiHiLinkClient handles telemetry, SCRAM login, 125002 retry, DoH block, and USSD 111019`() = runTest {
        val postedBodies = CopyOnWriteArrayList<Pair<String, String>>()
        var authenticated = false
        var tokenRefreshCount = 0
        var needTokenRefreshOnNextPost = true
        var ussdReleased = false

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val body = request.body.readUtf8()
                if (request.method == "POST") postedBodies += (path to body)

                return when {
                    path == "/api/webserver/SesTokInfo" -> {
                        tokenRefreshCount++
                        MockResponse().setBody("<response><SesInfo>SessionID=abc123</SesInfo><TokInfo>tok-$tokenRefreshCount</TokInfo></response>")
                    }
                    path == "/api/monitoring/month_statistics" ->
                        MockResponse().setBody("<response><CurrentMonthDownload>5000000</CurrentMonthDownload><CurrentMonthUpload>1000000</CurrentMonthUpload><CurrentDayUsed>250000</CurrentDayUsed></response>")
                    path == "/api/monitoring/traffic-statistics" ->
                        MockResponse().setBody("<response><CurrentConnectTime>3600</CurrentConnectTime><CurrentDownloadRate>102400</CurrentDownloadRate><CurrentUploadRate>20480</CurrentUploadRate><TotalDownload>5000000</TotalDownload><TotalUpload>1000000</TotalUpload></response>")
                    path == "/api/monitoring/status" ->
                        MockResponse().setBody("<response><ConnectionStatus>901</ConnectionStatus><SignalIcon>4</SignalIcon><maxsignal>5</maxsignal><CurrentNetworkTypeEx>1011</CurrentNetworkTypeEx><SimStatus>1</SimStatus><CurrentWifiUser>2</CurrentWifiUser></response>")
                    path == "/api/device/basic_information" ->
                        MockResponse().setBody("<response><devicename>B535-933</devicename><spreadname_en>HUAWEI 4G Router 3 Pro</spreadname_en></response>")
                    path == "/api/net/current-plmn" ->
                        MockResponse().setBody("<response><FullName>Vodafone EG</FullName><Rat>7</Rat></response>")
                    path == "/api/monitoring/start_date" ->
                        MockResponse().setBody("<response><StartDay>1</StartDay><DataLimit>100GB</DataLimit><MonthThreshold>90</MonthThreshold></response>")
                    path == "/api/monitoring/check-notifications" ->
                        MockResponse().setBody("<response><UnreadMessage>3</UnreadMessage></response>")
                    path == "/api/dialup/mobile-dataswitch" ->
                        MockResponse().setBody("<response><dataswitch>1</dataswitch></response>")
                    path == "/api/user/state-login" ->
                        MockResponse().setBody("<response><State>${if (authenticated) 0 else -1}</State><password_type>4</password_type><username>admin</username></response>")
                    path == "/api/user/challenge_login" ->
                        MockResponse().setBody("<response><salt>00112233445566778899aabbccddeeff</salt><servernonce>srvnonce99</servernonce><iterations>10</iterations><modeselected>1</modeselected></response>")
                    path == "/api/user/authentication_login" -> {
                        authenticated = true
                        MockResponse()
                            .addHeader("Set-Cookie", "SessionID=authSession")
                            .addHeader("__RequestVerificationTokenOne", "tok-auth")
                            .setBody("<response>OK</response>")
                    }
                    path == "/api/device/information" -> if (!authenticated) {
                        MockResponse().setBody("<error><code>100003</code></error>")
                    } else {
                        MockResponse().setBody("<response><DeviceName>B535-933</DeviceName><Imei>8612345</Imei><WanIPAddress>10.10.10.2</WanIPAddress></response>")
                    }
                    path == "/api/device/signal" -> if (!authenticated) {
                        MockResponse().setBody("<error><code>100003</code></error>")
                    } else {
                        MockResponse().setBody("<response><rsrp>-85dBm</rsrp><sinr>15dB</sinr><band>3</band></response>")
                    }
                    path == "/api/security/lan-ip-filter" && request.method == "GET" ->
                        MockResponse().setBody("<response><IPFilters></IPFilters></response>")
                    path == "/api/security/lan-ip-filter" && request.method == "POST" -> {
                        if (needTokenRefreshOnNextPost) {
                            needTokenRefreshOnNextPost = false
                            MockResponse().setBody("<error><code>125003</code></error>")
                        } else {
                            MockResponse().setBody("<response>OK</response>")
                        }
                    }
                    path == "/api/dhcp/settings" && request.method == "GET" ->
                        MockResponse().setBody("<response><DhcpIPAddress>192.168.8.1</DhcpIPAddress><DhcpStatus>1</DhcpStatus></response>")
                    path == "/api/dhcp/settings" && request.method == "POST" ->
                        MockResponse().setBody("<response>OK</response>")
                    path == "/api/dialup/profiles" && request.method == "GET" ->
                        MockResponse().setBody("<response><CurrentProfile>1</CurrentProfile><Profiles><Profile><Index>1</Index><Name>Vodafone</Name><ReadOnly>0</ReadOnly></Profile></Profiles></response>")
                    path == "/api/dialup/profiles" && request.method == "POST" ->
                        MockResponse().setBody("<response>OK</response>")
                    path == "/api/webserver/publickey" ->
                        MockResponse().setBody("<response><encpubkeyn></encpubkeyn><encpubkeye></encpubkeye></response>")
                    path == "/api/ussd/send" -> if (!ussdReleased) {
                        MockResponse().setBody("<error><code>111019</code></error>")
                    } else {
                        MockResponse().setBody("<response>OK</response>")
                    }
                    path == "/api/ussd/release" -> {
                        ussdReleased = true
                        MockResponse().setBody("<response>OK</response>")
                    }
                    path == "/api/ussd/get" ->
                        MockResponse().setBody("<response><content>Balance: 45.00 EGP</content></response>")
                    else -> MockResponse().setBody("<response></response>")
                }
            }
        }
        server.start()
        try {
            val client = HuaweiHiLinkClient(
                httpFactory = DirectHttpClientFactory(),
                udpDnsResolver = UdpDnsResolver(),
                secretVault = InMemorySecretVault(),
            )
            client.registerTestBaseUrl("192.168.8.1", server.url("/").toString())

            val snap = client.fetchTelemetry("192.168.8.1", adminPassword = "mypassword")
            assertNotNull(snap)
            assertTrue(snap!!.isAuthenticated)
            assertEquals("HUAWEI 4G Router 3 Pro", snap.modelName)
            assertEquals("Vodafone EG", snap.carrierName)
            assertEquals("4G+ (LTE-A)", snap.networkTypeLabel)
            assertEquals(-85, snap.rsrpDbm)
            assertEquals(3, snap.unreadSmsCount)

            val dohRes = client.setDoHBypassBlocking("192.168.8.1", enabled = true, adminPassword = "mypassword")
            assertTrue(dohRes.isSuccess)
            val ipPosts = postedBodies.filter { it.first == "/api/security/lan-ip-filter" }
            assertEquals(2, ipPosts.size) // 125003 trigger + clean retry
            DOH_BYPASS_IPS.forEach { ip -> assertTrue(ipPosts.last().second.contains(ip)) }

            val dnsRes = client.applyDnsPreset("192.168.8.1", CleanBrowsingPreset.CLEANBROWSING_FAMILY, adminPassword = "mypassword")
            assertTrue(dnsRes.isSuccess)
            assertTrue(postedBodies.any { it.first == "/api/dhcp/settings" && it.second.contains("185.228.168.168") })

            val ussdRes = client.sendUssdCode("192.168.8.1", "*868*1#", adminPassword = "mypassword")
            assertTrue(ussdRes.isSuccess)
            assertEquals("Balance: 45.00 EGP", ussdRes.getOrNull())
            assertTrue(postedBodies.any { it.first == "/api/ussd/release" })
        } finally {
            server.shutdown()
        }
    }
}
