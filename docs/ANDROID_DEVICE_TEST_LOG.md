# Physical Android Device Acceptance & Test Log

**CRITICAL HONESTY RULE:** Never mark any item `[PASSED ON DEVICE]` based on compilation, Robolectric, or CI unit tests. Entries below are updated ONLY after real physical-phone test results from the user.

---

## Device Profile (To Be Recorded on First Install)
- **Phone Model / OEM:** _Pending user installation_
- **Android OS Version / API:** _Pending_
- **APK Version Installed:** _Pending (`v1.0.1-github-release.apk`; `v1.0.0` crashed immediately after splash screen on 2 physical devices)_

## Mandatory Physical Device Verification Checklist

### Track 1: Core Monitoring, Permissions & UI
- [ ] Fresh install of `NetworkMonitor-v1.0.1-github-release.apk` launches cleanly past splash screen to the Overview screen on physical devices.
- [ ] `POST_NOTIFICATIONS`, `ACCESS_FINE_LOCATION`/`NEARBY_WIFI_DEVICES`, and `PACKAGE_USAGE_STATS` (`Usage Access`) grants unlock SSID, BSSID fingerprint, and per-app history cleanly.
- [ ] Persistent Foreground Notification displays live `▼` / `▲` rates with zero visual jump and Quick Settings Tile toggles Guard state.
- [ ] 60s Live Sparkline, `SESSION` reset (`<1ms`), `TODAY` hero, `Networks` breakdown, `Analytics` 24h/7d/30d charts, CSV export (SAF), and `.sqlite` backup work accurately.
- [ ] Glance Home Screen Widget (`Small`/`Medium`/`Large`) renders Vodafone/Quota data cleanly.

### Track 2: Huawei B535-933 / Flybox HiLink Live Hardware Test
- [ ] Public unauthenticated dashboard detects LAN gateway IP (`192.168.8.1`/`192.168.1.1`) and loads signal/today/month counters even while cellular or VPN settings vary.
- [ ] SCRAM-SHA256 admin password unlock succeeds and stores password encrypted in Android Keystore.
- [ ] Connected Devices list merges Wi-Fi + LAN + blocked MACs; `Block`/`Unblock` & `Pin IP` take immediate effect on router.
- [ ] `Quota` writes (`/api/monitoring/start_date`), `4G+ & Signal` 2s meter + Band Lock + Antenna switch, `Parental` HTTP/HTTPS blocker + Hardware Time Rules + DoH Bypass Block (`F-097`), `SMS & USSD` (`#136#`, `Copy OTP` clipboard), and `Router DNS` (CleanBrowsing `;enc` APN + Live Verify `F-109`) execute cleanly on hardware.

### Track 3: Ana Vodafone Egypt, Local `VpnService` Guard, Companion & OTA Update
- [ ] Embedded `WebView` login captures `access_token`, `refresh_token`, cookies, and DXL APIs automatically (`F-050`/`F-051`) OR HAR/cURL paste imports cleanly (`F-053`/`F-056`).
- [ ] Vodafone KPIs, gifts, bundles, and BalanceDetails transactions match Ana Vodafone app values.
- [ ] Enabling Local `VpnService` firewall: (a) Hotspot Shield pauses background apps, (b) Per-app DL/UL speed cap throttles cleanly without UI freeze, (c) `Kill-Switch` drops third-party traffic immediately while keeping Vodafone/Telegram reachable, (d) `Monitor`/`DataSaver` + DNS Shield block `customBlockedDomains` across HTTP/DNS/TLS-SNI.
- [ ] Cloudflare Worker `/sync` + `/guard-policy` sync matches iOS widget / Safari PWA, and Telegram `/vf` alert pushes arrive cleanly.
- [ ] Arabic RTL (`ar`) and English LTR (`en`) switch cleanly without layout clipping or bidi unit inversion.
- [ ] **GitHub OTA Self-Update:** Installing `v1.0.0` then checking for `v1.0.1` verifies SHA-256 + signing cert pin, prompts `PackageInstaller`, and upgrades in place preserving SQLite history & Keystore credentials!

---

## Test Session Log
| Date | Release Tag | Device | Reviewer | Result Summary |
|---|---|---|---|---|
| 2026-12-04 | `v1.0.0` | 2 Physical Devices | User (Android Phones) | **FAILED (P0 Post-Splash Crash):** App crashed right after splash screen before main UI rendered on two phones. Root cause traced to `db.execSQL("PRAGMA wal_autocheckpoint=200;")` throwing `SQLiteException` inside unguarded `NetworkMonitorService` startup coroutine. |
| 2026-12-04 | `v1.0.1` | Pending | User (Android Phones) | P0 fix (`DatabaseOpenPragmas` cursor `query()` + cold-start hardening + 10 regression test scenarios) preparing for CI verification & signed `v1.0.1` release. |
