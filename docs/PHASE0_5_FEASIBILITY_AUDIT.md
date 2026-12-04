# Phase 0.5 — Independent Technical Feasibility & Gap Audit (`NetworkMonitor` Android)

**Audit Date:** 2026-12-04  
**Scope:** Independent verification of all 120 macOS features (`F-001`–`F-120`) against actual Android 8.0–15 (`minSdk = 26`, `targetSdk = 35`) OS APIs, kernel/network boundaries, distribution rules, and security guarantees prior to writing Kotlin application code.

---

## 1. Android Networking & VPN Boundaries (Honest Assessment)

### 1.1 Local `VpnService` Is Not Magic — Verified Capabilities & Hard Limits
Unlike macOS (`VodafoneLocalGateway` proxy + `networksetup` Auto-PAC + `SIGSTOP` + `dnctl`/`pfctl`), Android gives non-root apps `android.net.VpnService`:
1. **Single-VPN Slot Conflict:** Android permits **only one active `VpnService`** across the whole OS. Activating another VPN app (ProtonVPN, WARP, etc.) invokes `VpnService.onRevoke()`.
   - **Mitigation:** Decouple `:core:vpn` cleanly! Passive bandwidth/network telemetry, quota alarms, Huawei B535-933 Router Control Center, Ana Vodafone DXL sync, and Cloudflare/Telegram sync **must run 100% without starting `VpnService`**.
2. **Per-App UID Attribution in VPN Loop (`TrafficStats` vs `NetworkStatsManager` vs `getConnectionOwnerUid`):**
   - `ConnectivityManager.getConnectionOwnerUid(protocol, local, remote)` is **API 29+ (Android 10+)** only! On API 26–28, untrusted apps could read `/proc/net/tcp`/`udp` directly; starting API 29, `/proc/net/*` is SELinux-blocked and replaced by `getConnectionOwnerUid()`.
   - **Outside VPN:** `TrafficStats.getUidRxBytes(uid)` returns valid cross-app data only on some Android builds/kernels (restricted on many API 28+ vendor ROMs to the caller's UID), whereas **`NetworkStatsManager.querySummary` (gated on special permission `PACKAGE_USAGE_STATS`) works consistently across API 26–35**, though kernel stats buckets aggregate over ~seconds/minutes rather than microsecond instantaneous ticks.
   - **Combined Architecture:** Combine (a) `NetworkStatsManager` (`PACKAGE_USAGE_STATS`) for authoritative historical & baseline per-app attribution on **all** networks (VPN off or on), and (b) live socket/packet UID lookup inside our local `VpnService` (via `getConnectionOwnerUid` on API 29+ and `/proc/net/*` parser fallback on API 26–28) for live 1s VPN rates, firewall enforcement, and token-bucket rate limiting.
3. **DNS Filtering, DoT (`:853`) & DoH (`:443`) Bypass Risks:**
   - Capturing port 53 UDP/TCP inside `VpnService` extracts QNAME cleanly and allows synthetic `NXDOMAIN` replies or forwarding via `VpnService.protect()` to `CleanBrowsing` / `Cloudflare Family` / Router DNS.
   - **Bypass Hazard 1 — Android Private DNS (`DoT` TCP `:853`):** Android 9+ encrypts DNS over TLS (`:853`) when Private DNS is Auto/Strict, completely bypassing UDP `:53` inspection! **Control:** When `Monitor` / `DataSaver` / `KillSwitch` Guard is active, **drop outbound TCP `:853` packets** in `VpnService` so Android transparently falls back to DNS over `:53` (routing safely through our tunnel filter) — or alert the user if Strict Private DNS rejects fallback.
   - **Bypass Hazard 2 — Browser DoH (`1.1.1.1`, `8.8.8.8`, `dns.google`, `mozilla.cloudflare-dns.com`):** Drop known public DoH resolver IPs on `:443` when Guard/Kill-Switch is active unless whitelisted (`cloudflare-dns.com` stays allowed **only** for Worker/app connectivity if needed, or blocked on non-app UIDs!).
4. **TLS SNI Visibility vs. HTTP/3 QUIC vs. ECH (Encrypted Client Hello):**
   - **TLS 1.2 / 1.3 Classic `ClientHello`:** Unencrypted SNI extension (`0x0000`) sits in the first TCP payload packet on `:443`, readable without MITM certificates!
   - **QUIC (`UDP :443`):** Encrypts `ClientHello` inside QUIC Initial packets (complex crypto keys derived per DCID). **Pragmatic Mitigation:** In `DataSaver`/`KillSwitch` Guard mode (or for domains on custom blocklists), either drop `UDP :443` QUIC selectively so Chromium/apps gracefully fall back to `TCP :443` TLS (preserving SNI inspection and smooth token-bucket TCP congestion control!) or filter destination IP from DNS response cache!
   - **ECH (Encrypted Client Hello):** Encrypts the outer SNI to Cloudflare/CDN fronts (`cloudflare-ech.com`). Because DNS filtering occurs **before** connection establishment (`NXDOMAIN` on the inner target QNAME), **DNS QNAME filtering stops ECH connections even when SNI is hidden**! Clearly document that SNI fallback cannot inspect inner ECH hostnames if DNS was cached externally.
5. **Dual-Stack IPv4 + IPv6 Leak Prevention:**
   - Cellular carriers (including Vodafone Egypt 4G) allocate IPv6 addresses. An IPv4-only VPN leaks IPv6 packets natively around the tunnel!
   - **Requirement:** Configure both `addAddress("10.88.0.1", 32)` + `addRoute("0.0.0.0", 0)` AND `addAddress("fd00:88::1", 128)` + `addRoute("::", 0)` (excluding LAN RFC 1918 & IPv6 ULA/link-local prefixes cleanly on API 33+ or via socket routing bypass), while implementing strict IPv6/IPv4 forwarding/dropping in `VpnService`.
6. **LAN Exemption Inside `VpnService` (Anti-Loop):**
   - `addDisallowedApplication(packageName)` ensures `NetworkMonitor`'s own sockets (`HuaweiHiLinkClient`, `ISPQuotaSyncEngine`, `VodafoneCompanionSyncClient`, `GitHubReleaseUpdater`) bypass `tun0` cleanly and cannot deadlock even in `KILL_SWITCH` mode!
   - On API 33+, `excludeRoute(IpPrefix(...))` excludes `192.168.0.0/16`, `10.0.0.0/8`, `172.16.0.0/12`, `169.254.0.0/16`, and `239.255.255.250/32` so local router HTTP UI & LAN traffic never hit the VPN. On API 26–32 (`excludeRoute` unavailable), include explicit split IPv4/IPv6 non-RFC1918 public routes OR forward RFC 1918 / link-local directly via `protect()`ed sockets in the VPN router loop.
7. **Kill-Switch Fail-Closed Reality:**
   - **Active Kill-Switch:** Inside our running `VpnService`, drops non-whitelisted packets within milliseconds (matches macOS `VodafoneLocalGateway` Kill-Switch).
   - **Process Death Edge Case:** Unlike OS-level `"Block connections without VPN"` setting (which applies globally in Android Settings > VPN), if our app process itself crashes/is force-stopped by an aggressive OEM killer, Android tears down `tun0` and traffic could resume unless user enables Android's system `"Always-on VPN"` + `"Block connections without VPN"` toggle! Document a 1-tap Settings shortcut to Android VPN Settings for ultra-strict Kill-Switch users.

---

## 2. Background Execution, Android 14/15 Foreground Services & OEM Restrictions

- **Android 14/15 `foregroundServiceType` Requirements (`targetSdk = 35`):**
  - `NetworkMonitorService`: Declare `android:foregroundServiceType="specialUse"` with mandatory `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="Real-time bandwidth telemetry, quota overrun surge protection, and router connectivity monitoring" />`. Also note Boot-started FGS restrictions on Android 15 (certain FGS types cannot launch directly from `BOOT_COMPLETED` on API 35 — specifically `dataSync` and `mediaPlayback`; `specialUse` / `connectedDevice` or scheduling a `WorkManager` expedited start + user notification prompt cleanly handles Android 15 boot rules! Verify exact Android 15 boot rule and handle gracefully with `ForegroundServiceStartNotAllowedException` fallback notification!).
  - `NetworkMonitorVpnService`: System-bound `VpnService` runs outside normal `FGS` type restrictions, posting its own persistent ongoing VPN notification channel.
- **Screen-Off Adaptive Cadence (Battery + Quota Protection):**
  - When `PowerManager.isInteractive == false`, throttle 1Hz ticker polling to 5s (except 1s only if Vodafone Guard is within `cutoff + 2 MB`), suspend 3s RTT ping & 2s router signal alignment polls cleanly, and delegate 15m+ ISP/Cloudflare checks to `WorkManager`.
- **Aggressive OEM Task Killers (Xiaomi MIUI/HyperOS, Huawei EMUI, Samsung OneUI, Oppo/Realme ColorOS):**
  - Guide users through `Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (in-app onboarding card) + remind them that **Cloudflare Worker 24/7 cron + Telegram Bot** covers quota emergencies even if their phone is killed or powered off.

---

## 3. External Integrations, Storage Security & Distribution Audit

1. **Huawei B535-933 LAN HTTP (`http://192.168.8.1`):**
   - Android 9+ blocks cleartext HTTP globally unless configured. Solution: `res/xml/network_security_config.xml` (`cleartextTrafficPermitted="true"` for base config or scoped local patterns + runtime `PrivateIpGuard.isPrivateLocalIPv4(host)` assertion in `HuaweiHiLinkClient` AND bind router OkHttp `socketFactory` directly to the active `NetworkCapabilities.TRANSPORT_WIFI` `Network` so mobile data never swallows `192.168.8.1`!).
   - Replace macOS `/usr/bin/dig` with pure Kotlin RFC 1035 UDP DNS query client (`UdpDnsResolver`, `<3.5s` coroutine timeout) bound directly to Wi-Fi network.
2. **Ana Vodafone Authentication (`Keycloak OAuth2`, `DXL`, `WebView`, `HAR`, `cURL`):**
   - Full parity achievable via OkHttp (`NO_PROXY`, desktop `User-Agent`, `Accept-Language: AR`, `clientId: WebsiteConsumer`) + Android `WebView` + `WebViewCompat.addDocumentStartJavaScript` (`androidx.webkit`) + `@JavascriptInterface("ispCapture")` + shared `CookieManager`.
3. **Storage & Credential Security (Fixing macOS Debt):**
   - Encrypt OAuth `access_token` / `refresh_token`, cookies, `isp_curl_request` auth headers, `telegramBotToken`, `cloudflareAPISecret`, and Huawei router admin passwords using **Google Tink AEAD (`AES256_GCM`) backed by Android Keystore** (`EncryptedFile` / key-value store), **never** storing secrets in plain SQLite columns!
   - Enforce `FOREIGN KEY(network_id) REFERENCES networks(id) ON DELETE CASCADE` on **all** child Room tables (`usage_hourly`, `app_usage_hourly`, `network_quota_profiles`, `router_device_policies`, `router_per_device_site_blocks`).
4. **Distribution & Auto-Update Reality (`github` vs `play` Flavors):**
   - GitHub Releases does **not** auto-install APKs silently on consumer Android. `github` flavor implements an authentic verifier: HTTPS ETag `version.json` fetch -> `remoteVersionCode > currentVersionCode` -> download to app-private `0600` cache -> SHA-256 verification -> APK `signingInfo` cert fingerprint pinning (`29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688`) -> `REQUEST_INSTALL_PACKAGES` runtime flow -> Android `PackageInstaller` Session (`USER_ACTION_REQUIRED`).
   - `play` flavor strictly omits `REQUEST_INSTALL_PACKAGES` and compiles clean `.aab` packages.

---

## 4. Phase 0.5 Parity Classification Summary (120 Features)

| Parity Outcome | Feature Count | Verification Approach |
|---|---:|---|
| **Exact / Native Functional Parity (`DIRECT`)** | **45** | Pure JVM unit tests + Room instrumentation tests + Compose verification |
| **Idiomatically Adapted Full Parity (`ADAPTABLE`)** | **35** | Non-root `VpnService`, Notification/Tile/Glance, BottomNav/Sheets, `WifiInfo.bssid`, UDP DNS |
| **OS-Restricted Fallback (`RESTRICTED`)** | **5** | `F-013` BSSID replaces ARP; `F-015` Location perm; `F-039` `PACKAGE_USAGE_STATS` + VPN UID; `F-044` `.quit` -> VPN net block + notification; `F-066` `CWInterface.disassociate()` -> VPN Kill-Switch |
| **External Protocol Parity (`EXTERNAL`)** | **35** | OkHttp `MockWebServer` tests covering all 43 HiLink endpoints, UPnP SOAP, 6 DXL parsers, Cloudflare Worker, Telegram |
| **Total Tracked** | **120** | Detailed live state maintained in `docs/FEATURE_PARITY_MASTER_REGISTER.md` |
