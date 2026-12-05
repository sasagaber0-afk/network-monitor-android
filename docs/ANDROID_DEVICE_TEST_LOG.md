# Physical Android Device Acceptance & Test Log

**CRITICAL HONESTY RULE:** Never mark any item `[PASSED ON DEVICE]` based on compilation, Robolectric, or CI unit tests. Entries below are updated ONLY after real physical-phone test results from the user.

---

## Device Profile (Verified via ADB)
- **Phone Model / OEM:** `Xiaomi Redmi Note 14 (24117RN76G)`
- **Android OS Version / API:** `Android 14 (SDK 34, HyperOS V816)`
- **APK Version Verified:** `v1.0.2` & `v1.0.3` verified on Redmi Note 14 (Android 14, API 34); **`v1.0.4`** (`versionCode=1000400`) verified in-place (`v1.0.2 -> v1.0.4`) on **Samsung Galaxy Tab A7 `SM-T505N`** (Android 12, API 31, `R52N10159YF`).

## Mandatory Physical Device Verification Checklist

### Track 1: Core Monitoring, Permissions & UI
- [x] **[PASSED ON DEVICE `v1.0.1`]** Cold-start upgrade over `v1.0.0` (`install -r`) succeeds cleanly (`versionCode=1000100`, matching signing certificate) and renders Overview screen (`TotalTime 701ms`), with WAL persistence verified across `am force-stop` relaunch.
- [x] **[PASSED ON DEVICE `v1.0.1`]** `POST_NOTIFICATIONS`, `ACCESS_FINE_LOCATION`, `NEARBY_WIFI_DEVICES`, and `GET_USAGE_STATS` (`allow`) granted cleanly on device.
- [x] **[PASSED ON DEVICE `v1.0.1`]** Persistent Foreground Notification (`nm_live_ticker` `id=1001`) displays live `↓ ... ↑ ...` speed and `wlan0 • Cycle ...` bytes.
- [x] **[PASSED ON DEVICE `v1.0.2`]** 60s Live Sparkline, `TODAY` counter, `Analytics` 24h/7d/30d charts, `100 GB` `Cycle Burn Forecast`, and `Backup SQLite` share chooser verified interactively end-to-end.
- [ ] Glance Home Screen Widget (`Small`/`Medium`/`Large`) launcher pin inspection.
- [x] **[CAUGHT & FIXED IN `v1.0.3`]** `Overview` manual Hotspot override chip updated SQLite without refreshing active UI state across service ticks (`MainViewModel.setHotspotOverride` + `NetworkMonitorService.performSingleSampleTick`).

### Track 2: Huawei B535-933 / Flybox HiLink Live Hardware Test
- [x] **[PASSED ON DEVICE `v1.0.2`]** Router UI tabs (`Status`, `Devices`, `Web & DNS`, `4G Bands`, `SMS/USSD`, `Schedules & Admin`), `Refresh Router Telemetry`, `Verify Live DNS` (`adultexample blocked`, `Google SafeSearch: 142.251.151.119`), and `Reboot Router Hardware` confirmation dialog (`Cancel`) verified read-only without mutating live router config.
- [ ] Connected Devices list `Block`/`Unblock` & `Pin IP`, SCRAM-SHA256 admin unlock, `4G Bands` write, and SMS/USSD send (deferred — requires user's live router admin password / hardware mutation).

### Track 3: Ana Vodafone Egypt, Local `VpnService` Guard, Companion & OTA Update
- [x] **[PASSED ON DEVICE `v1.0.2` — Navigation & Page Load]** Embedded `WebView Portal Login` (`isp_web_login`) opens cleanly with zero crash (`Scan Page` + Back arrow verified); live `Quality` probe (`Public IP: 41.69.129.223`, `Vodafone Data`, `Alexandria, Egypt`) and Cloudflare Speed Test (`1.3 MB/s ↓`, `382.8 KB/s ↑`, `49.3 ms`) passed. Account login capture (`F-050`/`F-051`) & DXL balance sync require user's live Ana Vodafone login.
- [ ] Vodafone KPIs, gifts, bundles, and BalanceDetails transactions match Ana Vodafone app values (requires signed-in session).
- [x] **[PASSED ON DEVICE `v1.0.2`]** Local HTTP Proxy (`:18890`) ON/OFF, Guard Mode chips (`مراقبة`/`توفير`), Custom Blocked Domain add/remove, and per-app throttle (`1 MB/s`/`Unlimited`) verified interactively on `Apps & VPN`. Full Kill-Switch packet-drop & live TUN interception require enabling VPN consent dialog interactively.
- [ ] Cloudflare Worker `/sync` + `/guard-policy` sync and Telegram `/vf` alert pushes (verified no-crash error path without user secrets; full delivery requires user's live Bot Token & Worker URL).
- [x] **[PASSED ON DEVICE `v1.0.2`]** Arabic RTL (`العربية`) and `System` switch verified visually without switch clipping or layout overlap.
- [x] **[PASSED ON DEVICE `v1.0.2`]** GitHub Releases update check returned `"Up to date (1.0.2)."` cleanly.

---

## Test Session Log
| Date | Release Tag | Device | Reviewer | Result Summary |
|---|---|---|---|---|
| 2026-12-04 | `v1.0.0` | Xiaomi 24117RN76G + 2nd Phone | User / ADB `logcat` | **FAILED (P0 Post-Splash Crash):** Confirmed `SQLiteException` (`Queries can be performed using SQLiteDatabase query or rawQuery methods only`) at `DatabaseEngine.kt:392`. |
| 2026-12-04 | `v1.0.1` | Xiaomi Redmi Note 14 (`24117RN76G`, API 34) | ADB Live Test + User | **PARTIAL PASS / P0 WEBVIEW BUG CAUGHT:** In-place upgrade, cold start (`701ms`), `force-stop` relaunch (`networks=1` WAL persisted), runtime permissions + `GET_USAGE_STATS`, `NetworkMonitorService` (`id=1001`), and `NetworkMonitorVpnService` (`id=1002`) all passed. Live tap on **WebView Portal Login** caught missing `NavHost` destination `isp_web_login` (`17:06:09`). Automated `adb input` blocked by MIUI (`INJECT_EVENTS` / lockscreen). |
| 2026-12-04 | `v1.0.2` | Xiaomi Redmi Note 14 (`24117RN76G`, API 34) | ADB Interactive E2E | **PASS WITH 2 MINOR BUGS:** Cold launch (`1043ms`), `WebView Portal Login` (`isp_web_login` fixed!), `Apps & VPN` (`72` apps, proxy, Guard Mode, per-app throttle, domain chip), `Router` all 6 tabs + `Verify Live DNS` + Reboot `Cancel`, `Quality` Public IP (`41.69.129.223`) + SpeedTest (`1.3 MB/s ↓ / 382.8 KB/s ↑`), `Analytics` chart/`100 GB` forecast/`Backup SQLite`, and `Settings` RTL + OTA check all passed (`PID 30110`, 0 FATALs). Caught `setHotspotOverride` live UI staleness and domain whitespace auto-space from Gboard. |
| 2026-12-04 | `v1.0.3` | Xiaomi Redmi Note 14 (`24117RN76G`, API 34) | ADB Install Check | **INSTALLED & RUNNING (`PID 22016`):** Signed `v1.0.3` APK verified (`75e13613...`), installed cleanly over `v1.0.2` (`versionCode=1000300`, 0 fatal errors). Also surfaced Android 12+ synchronous `transportInfo` SSID redaction (`wlan0` shown instead of `Sasa gaber`), driving Phase 1.5. |
| 2026-12-04 | `v1.0.4` | Samsung Galaxy Tab A7 (`SM-T505N`, Android 12 API 31, `R52N10159YF`) | ADB Live E2E + UIAutomator | **PASSED (`PID 2846`, 0 Fatal Errors):** Signed APK (`5928ad20...`) upgraded cleanly over `v1.0.2` (`Room MIGRATION_1_2` kept `networks=1`), cold launch (`2491ms`). Verified Location OFF -> `Wi-Fi — Name unavailable` + `Enable Location Services` hint on Overview & `nm_live_ticker` notification (no `wlan0`); Location ON -> live update to **`Sasa gaber`** on Overview, Analytics, and persistent ticker. Verified Global Speed Limiter, Per-App `Set Quota` (`Daily`/`Monthly`), Blocked domain add/remove (`qa-test.example`), Router tabs, Vodafone WebView (`isp_web_login`), Quality, Settings (`Emerald` palette, AMOLED toggle, `Permissions & Setup` `4 of 6 ready`, Arabic RTL flip — noting Settings titles still English literals), and GitHub OTA check (`1.0.4`). Restored `location_mode = 0`. |
| 2026-12-05 | `v1.1.0` | None attached (`adb devices -l` empty) | Automated ADB check | **NOT RUN (No ADB Device Attached):** Local `/Users/tst/Library/Android/sdk/platform-tools/adb devices -l` returned `List of devices attached` (empty) after `v1.1.0` (`c399e20`) published (`03e2c59d53fd65be08022c487602fa146fa549323ee5e019514d6d162f2ee9e8`). On-device upgrade (`v1.0.4/v1.0.5 -> v1.1.0` Room v2->v3), cellular/hotspot/USB/Bluetooth switching, multi-AP BSSID separation, live generic router gateway, and boot-completed receiver await user device installation. |
