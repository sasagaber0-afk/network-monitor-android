# Physical Android Device Acceptance & Test Log

**CRITICAL HONESTY RULE:** Never mark any item `[PASSED ON DEVICE]` based on compilation, Robolectric, or CI unit tests. Entries below are updated ONLY after real physical-phone test results from the user.

---

## Device Profile (Verified via ADB)
- **Phone Model / OEM:** `Xiaomi Redmi Note 14 (24117RN76G)`
- **Android OS Version / API:** `Android 14 (SDK 34, HyperOS V816)`
- **APK Version Verified:** `v1.0.1` cold start & background services verified; upgrading to **`v1.0.2`** for WebView navigation fix & UI/ViewModel hardening

## Mandatory Physical Device Verification Checklist

### Track 1: Core Monitoring, Permissions & UI
- [x] **[PASSED ON DEVICE `v1.0.1`]** Cold-start upgrade over `v1.0.0` (`install -r`) succeeds cleanly (`versionCode=1000100`, matching signing certificate) and renders Overview screen (`TotalTime 701ms`), with WAL persistence verified across `am force-stop` relaunch.
- [x] **[PASSED ON DEVICE `v1.0.1`]** `POST_NOTIFICATIONS`, `ACCESS_FINE_LOCATION`, `NEARBY_WIFI_DEVICES`, and `GET_USAGE_STATS` (`allow`) granted cleanly on device.
- [x] **[PASSED ON DEVICE `v1.0.1`]** Persistent Foreground Notification (`nm_live_ticker` `id=1001`) displays live `↓ ... ↑ ...` speed and `wlan0 • Cycle ...` bytes.
- [ ] 60s Live Sparkline, `SESSION` reset (`<1ms`), `TODAY` hero, `Networks` breakdown, `Analytics` 24h/7d/30d charts, CSV export (SAF), and `.sqlite` backup verified interactively end-to-end.
- [ ] Glance Home Screen Widget (`Small`/`Medium`/`Large`) renders Vodafone/Quota data cleanly.

### Track 2: Huawei B535-933 / Flybox HiLink Live Hardware Test
- [ ] Public unauthenticated dashboard detects LAN gateway IP (`192.168.8.1`/`192.168.1.1`) and loads signal/today/month counters even while cellular or VPN settings vary.
- [ ] SCRAM-SHA256 admin password unlock succeeds and stores password encrypted in Android Keystore.
- [ ] Connected Devices list merges Wi-Fi + LAN + blocked MACs; `Block`/`Unblock` & `Pin IP` take immediate effect on router.
- [ ] `Quota` writes (`/api/monitoring/start_date`), `4G+ & Signal` 2s meter + Band Lock + Antenna switch, `Parental` HTTP/HTTPS blocker + Hardware Time Rules + DoH Bypass Block (`F-097`), `SMS & USSD` (`#136#`, `Copy OTP` clipboard), and `Router DNS` (CleanBrowsing `;enc` APN + Live Verify `F-109`) execute cleanly on hardware.

### Track 3: Ana Vodafone Egypt, Local `VpnService` Guard, Companion & OTA Update
- [ ] Embedded `WebView` login opens `isp_web_login` cleanly (fixed in `v1.0.2` after `17:06:09` `NavHost` crash on `v1.0.1`) and captures `access_token`, `refresh_token`, cookies, and DXL APIs automatically (`F-050`/`F-051`) OR HAR/cURL paste imports cleanly (`F-053`/`F-056`).
- [ ] Vodafone KPIs, gifts, bundles, and BalanceDetails transactions match Ana Vodafone app values.
- [x] **[PASSED ON DEVICE `v1.0.1` — Service Activation]** Local `VpnService` Guard (`NetworkMonitorVpnService`, `id=1002`) starts cleanly as foreground service with `Active Mode: مراقبة` notification. Full kill-switch / per-app throttling / domain-blocking verification pending interactive tap test on unlocked screen.
- [ ] Cloudflare Worker `/sync` + `/guard-policy` sync matches iOS widget / Safari PWA, and Telegram `/vf` alert pushes arrive cleanly.
- [ ] Arabic RTL (`ar`) and English LTR (`en`) switch cleanly without layout clipping or bidi unit inversion.
- [x] **[PASSED ON DEVICE `v1.0.1` over `v1.0.0`]** Signed APK in-place upgrade preserves SQLite WAL data (`networks=1`) with zero signature mismatch.

---

## Test Session Log
| Date | Release Tag | Device | Reviewer | Result Summary |
|---|---|---|---|---|
| 2026-12-04 | `v1.0.0` | Xiaomi 24117RN76G + 2nd Phone | User / ADB `logcat` | **FAILED (P0 Post-Splash Crash):** Confirmed `SQLiteException` (`Queries can be performed using SQLiteDatabase query or rawQuery methods only`) at `DatabaseEngine.kt:392`. |
| 2026-12-04 | `v1.0.1` | Xiaomi Redmi Note 14 (`24117RN76G`, API 34) | ADB Live Test + User | **PARTIAL PASS / P0 WEBVIEW BUG CAUGHT:** In-place upgrade, cold start (`701ms`), `force-stop` relaunch (`networks=1` WAL persisted), runtime permissions + `GET_USAGE_STATS`, `NetworkMonitorService` (`id=1001`), and `NetworkMonitorVpnService` (`id=1002`) all passed. Live tap on **WebView Portal Login** caught missing `NavHost` destination `isp_web_login` (`17:06:09`). Automated `adb input` blocked by MIUI (`INJECT_EVENTS` / lockscreen). |
| 2026-12-04 | `v1.0.2` | Xiaomi Redmi Note 14 (`24117RN76G`, API 34) | Pending CI & ADB Install | Fixing `isp_web_login` NavHost crash, `IspWebLoginScreen` JS guard, `MainViewModel` async/export/sync error guards, and Compose switch-row wrapping. |
