# Project State Ledger

**Last Updated:** 2026-12-05  
**Repository:** `https://github.com/sasagaber0-afk/network-monitor-android`  
**Current Execution Wave:** **Release `v1.1.0` — Network Intelligence, Accounting Deduplication, Room v3 & Multi-Range Analytics**  
**Current Release Version:** `v1.1.0` (`versionCode = 1010000`; `v1.0.0`–`v1.0.5` remain preserved)

---

## Milestone Status
- [x] **Phase 0 (Upstream Discovery):** 13 specs + `120`-feature matrix generated under `../docs/android-parity-phase0/` (original macOS workspace completely untouched).
- [x] **Custom Skill Update:** `/Users/tst/.gemini/config/skills/autonomous-build-loop/SKILL.md` updated and verified.
- [x] **GitHub & Keystore Bootstrap:** Created public repo `sasagaber0-afk/network-monitor-android`; generated 4096-bit RSA PKCS#12 release keystore outside repo (`~/.config/network-monitor-android-signing/release.p12`) with SHA-256 cert fingerprint `29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688`; configured `ANDROID_KEYSTORE_*` GitHub Actions secrets.
- [x] **Phase 0.5 Feasibility Audit & Continuity Setup:** Audited all 120 features & Android platform constraints (`docs/PHASE0_5_FEASIBILITY_AUDIT.md`).
- [x] **Wave A (Phase 1):** 12-module Kotlin DSL Gradle project, `:core:model`, `:core:security` (Tink `AES256_GCM` + Keystore), `:core:database` (Room WAL + 8 tables w/ FK cascades + `UsageAccumulator` + CSV/Backup), CI/CD workflows.
- [x] **Wave B (Phases 2–4):** `:core:network`, `:core:monitoring`, `:core:router` (Huawei B535 / HiLink SCRAM-SHA256 + RSA `;enc`), `:core:vodafone` (Keycloak OAuth2, HAR, 6 DXL decoders, cURL/Arabic DOM, WebView bridge) + unit & `MockWebServer` suites.
- [x] **Wave C (Phases 5–7 Core):** `:core:vpn` (DNS-intercept TUN + fail-closed Kill-Switch + `:18890` local proxy), `:core:companion` (Telegram Bot + Cloudflare Worker), `:core:analytics` (daily rollups, burn forecast, `DatabasePruneWorker`), `:core:updater` (`github` cert-pinned OTA + `play` NoOp).
- [x] **Wave D (App UI & Surfaces):** Material 3 Compose app (5 bottom tabs + Analytics, Settings, ISP WebView Login + 6 Huawei Router sub-tabs including `F-097` & `F-109`), non-blocking `NetworkMonitorService`, Jetpack Glance Home Widget, Quick Settings Tile, EN/AR RTL layout & resources.
- [x] **Wave E (Adversarial Audit & `v1.0.0` Release):** Published signed `v1.0.0` on GitHub Releases (`99609db`).
- [x] **`v1.0.1` Cold-Start P0 Fix & Physical-Device Confirmation (Redmi Note 14):** Confirmed `v1.0.0` crash stack trace via `adb logcat`; verified `v1.0.1` clean cold start, SQLite WAL persistence across `force-stop` relaunch, permission grants, live ticker notification (`nm_live_ticker`), and local VPN service (`nm_vpn_guard`) on `Xiaomi 24117RN76G` (Android 14).
- [x] **`v1.0.2` Live QA Defect Remediation:** Fixed P0 `Routes.ISP_WEB_LOGIN` missing `NavHost` destination crash captured in live phone logcat (`17:06:09`), hardened `IspWebLoginScreen` JS bridge & `MainViewModel` async/export/sync error handling, and fixed switch-row wrapping across Compose screens.
- [x] **Signed Release `v1.0.2` & Full Interactive E2E Sweep:** Published `v1.0.2` (`2363946`), verified in-place `install -r` (`1043ms` launch) and full multi-tab E2E sweep across `Overview`, `Apps & VPN`, `Router`, `Vodafone` + `WebView Portal Login`, `Quality`, `Analytics`, and `Settings` (`PID 30110`, zero crashes).
- [x] **Release `v1.0.3`:** Propagated `setHotspotOverride` into active UI state across `NetworkMonitorService` ticks and sanitized custom blocked-domain whitespace; published signed release (`9ad3b25`) and installed on Redmi Note 14 (`PID 22016`).
- [x] **Phase 1.5 & 1.6 (`v1.0.4`):** Single centralized `NetworkIdentity` SSID resolver (API 31+ `FLAG_INCLUDE_LOCATION_INFO` callback) eliminating `wlan0` fallback across Overview, Analytics, Notifications, CSV & Widget + integrated `DataGuard` user-space IPv4/UDP relay & token-bucket shaper, Drain Mode, Daily/Monthly `AppQuotaEvaluator` (`Room MIGRATION_1_2`), Vodafone Arabic SMS parser, 7 Material 3 themes + AMOLED, `DigitsFormatter` + API 33+ `LocaleManager`, `SetupPermissionsScreen`, and `VpnConsentActivity` Quick Settings Tile trampoline (`docs/LEGACY_INTEGRATION_REPORT.md`). Published signed **`v1.0.4`** (`7a5c2e2`) and verified end-to-end on physical **Samsung `SM-T505N`** (Android 12, API 31, serial `R52N10159YF`, upgrade `v1.0.2 -> v1.0.4`, `PID 2846`).
- [x] **Release `v1.0.5`:** Interactive searchable bilingual Arabic/English `UserGuideScreen` (`Routes.USER_GUIDE`), published signed APK (`f45d6e17...`).
- [x] **Release `v1.1.0` (Network Intelligence & Usage Accounting Phase):** Layered persistent network identity (`WIFI_BSSID_SUBNET`, `WIFI_SSID_GATEWAY`, `CELLULAR_CARRIER`, etc., excluding redacted `02:00:00:00:00:00` MACs and volatile IPs), full 10-state `ConnectionType` + `HotspotHostState` + explicit VPN overlay separation (`VPN_ONLY`, `MeasurementSource`/`MeasurementQuality`), VPN/physical TUN anti-double-count accounting (`TrafficRateCalculator` overlap subtraction + `AccountingCheckpointEntity` same-boot gap recovery + baseline resets), non-destructive Room v2->v3 schema & `MIGRATION_2_3`/`MIGRATION_1_3` with `network_usage_daily` backfill, 8-range DST-aware analytics (`TODAY`, `YESTERDAY`, `CURRENT_WEEK`, `PREVIOUS_WEEK`, `CURRENT_MONTH`, `PREVIOUS_MONTH`, `CUSTOM`, `ALL_TIME` + `All Networks` + `ConnectionType` filter + prev-period delta), separate Daily/Monthly network quotas (`NetworkQuotaConfig`/`NetworkQuotaStatus`, DB-persisted threshold dedup), `RouterProviderRegistry` generic gateway fallback (`GenericGatewayRouterAdapter` + `RouterScreen` capability gating), `BootRecoveryWorker` + `VpnGuardController` rule/mode hydration across `START_STICKY` restarts, and independent cold-start adversarial audit PASS (`0a84a1cf`).

---

## Environment Reality Check
- **Local macOS:** Zero JDK, Android SDK, Gradle, or AVD emulators installed locally (`11 GiB` free). **All compilation, Detekt static analysis, 14 unit/Robolectric test suites, and APK/AAB release signing execute exclusively on GitHub Actions `ubuntu-latest`.**
- **Physical Device Acceptance:** Pending user installation and field testing on a real Android phone once `v1.0.0` publishes cleanly.
