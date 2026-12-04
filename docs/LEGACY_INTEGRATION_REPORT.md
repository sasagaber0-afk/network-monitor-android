# Phase 1.6 — Legacy Android Source Code Integration Report (`DataGuard`)

**Date:** 2026-12-04  
**Legacy Archive Inspected:** `بلا_عنوان.zip` (`com.ahmed.dataguard`, `versionName = "0.8.14"`)  
**Target Unified Application:** `NetworkMonitor` Android (`com.myapps.networkmonitor`, `v1.0.4`, `versionCode = 1000400`)

---

## 1. Unified Single-Application Confirmation
`NetworkMonitor` remains **ONE** Android application:
- **1 Application ID:** `com.myapps.networkmonitor` (`com.myapps.networkmonitor.play` for Play flavor)
- **1 VPN Service:** `NetworkMonitorVpnService` (`nm_vpn_guard`)
- **1 Monitoring Foreground Service:** `NetworkMonitorService` (`nm_live_ticker`)
- **1 Room SQLite Database:** `UsageStoreDatabase` (`UsageStore.sqlite`, migrated non-destructively `1 -> 2`)
- **1 Compose Navigation Graph:** `NetworkMonitorApp` (`overview`, `apps`, `router`, `vodafone`, `quality`, `analytics`, `settings`, `isp_web_login`, `setup`)

---

## 2. Legacy Application Architecture & Stack Summary
- **Package / Identity:** `com.ahmed.dataguard` (`v0.8.14`)
- **SDK Targets:** `minSdk = 34`, `compileSdk = 35` (narrower than `NetworkMonitor` which supports `minSdk = 26` / `compileSdk = 35`)
- **UI & DI:** Kotlin + Jetpack Compose + Material 3 without Hilt/Room/OkHttp/Retrofit (`SharedPreferences` + raw `android.net.VpnService` + `HttpURLConnection`)
- **Core Capabilities Identified:**
  1. Pure-Kotlin user-space IPv4 TCP/UDP TUN relay with token-bucket global & per-app shaping, QUIC (`:443` UDP) drop under active limit, DNS payload truncation guard (`>1472B` TC bit), empty AAAA DNS synthesis for throttled apps, and Android `ConnectivityManager.getConnectionOwnerUid` lookup (`Limiter.kt`).
  2. Per-app Daily & Monthly quota evaluator with 80% / 100% notification thresholds and background process killing (`AppQuota.kt`).
  3. Arabic Vodafone `*365*0#` SMS message & locale numeral parser (`VodafoneArabicMessageParser`, `parseNum`, trusted sender check, equal-date gift normalization).
  4. Seven Material 3 preset palettes (`ocean`, `emerald`, `sunset`, `violet`, `rose`, `gold`, `graphite`) + Dynamic Color + AMOLED true-black dark theme.
  5. Strict Arabic-Indic digit localization helper protecting technical strings (USSD, IPs, ports, MACs, versions) with Unicode LRI/PDI BiDi isolation, plus API 33+ per-app `LocaleManager` sync and `locales_config.xml`.
  6. Unified interactive Permissions & HyperOS/OEM Battery Optimization checklist screen including Android 13+ Sideloaded Restricted Settings rescue instructions.
  7. Quick Settings Tile with transparent `VpnConsentActivity` trampoline (`FLAG_ACTIVITY_NEW_TASK`) and API 34+ `PendingIntent` `startActivityAndCollapse`.
  8. Non-disruptive VPN Drain Mode monitoring live relay throughput and shutting down when traffic drops `< 16 KB/s`.

---

## 3. Integration Validation Matrix

| Legacy Subsystem | Disposition | Rationale & Architecture Mapping | Compatibility & Safety Adjustments | Verification Coverage |
|---|---|---|---|---|
| **User-space IPv4 TCP/UDP Relay & Token Bucket (`Limiter.kt`)** | **Adapted & Unified** | Integrated into `:core:vpn` as `UserSpaceTunnelRelay` alongside `PacketInspector` inside `NetworkMonitorVpnService`. | Replaced legacy raw `allowApp` assumption with mutually exclusive `addAllowedApplication`/`addDisallowedApplication(packageName)` loop-prevention; guarded `getConnectionOwnerUid` behind `Build.VERSION.SDK_INT >= 29` (since `NetworkMonitor` supports `minSdk = 26`). Replaced non-thread-safe `ConcurrentHashMap` edge cases with explicit synchronization and fixed 256 TCP / 128 UDP socket caps. | `UserSpaceTunnelRelayTests` (9 JVM/Robolectric tests: RFC 1071 IP/TCP/UDP checksums, empty AAAA reply, dual-bucket shaping, DNS domain policy). |
| **Graceful VPN Drain Mode (`ACTION_DRAIN_OR_STOP`)** | **Adopted** | Integrated directly into `NetworkMonitorVpnService` + `AndroidVpnController`. | Monitors relay B/s at 1Hz and stops TUN once traffic `< 16 KB/s` for 2 consecutive samples (10s max safety timeout) so active downloads are not abruptly torn down. | Verified via `NetworkMonitorVpnService` action handling & live UI stop controls. |
| **Per-App Daily/Monthly Quotas (`AppQuota.kt`)** | **Adapted & Unified** | Implemented `AppQuotaEvaluator` inside `:core:monitoring`, wired into `NetworkMonitorService`, backed by `UsageStoreDatabase` `app_rules`. | Added non-destructive Room migration `MIGRATION_1_2` (`quota_period TEXT NOT NULL DEFAULT 'daily'`) instead of legacy `SharedPreferences`; gated `ActivityManager.killBackgroundProcesses` safely. | `DatabaseMigration1To2Tests` (v1 -> v2 schema & data retention), `StartupResilienceTests.Scenario 13` (`monthly`/`daily` quota save/clear). |
| **Vodafone Arabic SMS Parser & Locale Number Parser** | **Adapted** | Integrated into `:core:vodafone` (`VodafoneLegacyParsers.kt`) and `MainViewModel.importVodafoneCurls` SMS fallback. | Reused existing `VodafoneAccountState` / `VodafoneMetadata` fields without adding redundant `rawSummaryText` schema bloat; accepts Arabic/Latin Vodafone SMS reports & `*365*0#` replies. | `VodafoneLegacyParsersTests` (11 unit tests: Arabic numerals, `*365*0#` MB/units/minutes, trusted sender, equal-date gift collapse). |
| **Theme Palettes, AMOLED & Status Bar Contrast** | **Adapted** | Upgraded `Theme.kt`, `PreferencesStore`, `SettingsScreen`, and `MainActivity`. | Preserved Jetpack Glance widget & Hilt preferences DataStore; added 7 preset palettes + API 31+ Dynamic + AMOLED + animated color scheme transitions. | `StartupResilienceTests.Scenario 13` + live Samsung `SM-T505N` (Android 12) `Settings` palette/AMOLED sweep. |
| **DigitsFormatter + API 33+ `LocaleManager` & `locales_config.xml`** | **Adopted** | Created `DigitsFormatter.kt`, `res/xml/locales_config.xml`, and wired `LocaleManager` in `MainViewModel.setLanguage`. | Added explicit USSD/IPv4/CIDR/MAC/semver regex exclusions + `\u2066...\u2069` BiDi isolation so Arabic RTL UI never corrupts technical strings. | `DigitsFormatterTests` (5 tests) + live Arabic RTL toggle on Samsung `SM-T505N` (note: Settings card headers still use English literals while Navigation/RTL mirrors cleanly). |
| **Setup & OEM Battery Checklist (`SetupPermissionsScreen`)** | **Adopted** | Added `Routes.SETUP` inside existing `NetworkMonitorApp` `NavHost`. | Live-polls `UsageStats`, `POST_NOTIFICATIONS`, Location Permission, Location Services GPS toggle, `NEARBY_WIFI_DEVICES`, and `IgnoreBatteryOptimizations`, plus Android 13+ Sideloaded Restricted Settings hint. | `StartupResilienceTests.Scenario 13` (`"setup" in ALL_APP_ROUTES`) + live Samsung `SM-T505N` verification (`4 of 6 permissions ready`). |
| **QS Tile + `VpnConsentActivity` Trampoline** | **Adopted** | Added `VpnConsentActivity` (`Theme.NetworkMonitor.Transparent`) and updated `GuardQuickSettingsTileService`. | Uses API 34+ `PendingIntent` overload for `startActivityAndCollapse` and falls back to `Intent` on API 26–33. | Manifest declaration + CI release/debug builds. |
| **Legacy `Store.kt` (`SharedPreferences`) & Raw Telemetry Engine** | **Rejected** | `NetworkMonitor` already uses encrypted Tink `AES256_GCM`, Room WAL (`UsageStore.sqlite`), and Huawei/Vodafone multi-engine architecture. | Retaining Room + Tink prevents losing historical hourly rollups, FK cascades, encrypted credentials, and CSV/SQLite export parity. | Existing `DatabaseAndAccumulatorTests` & `DatabaseStartupResilienceTests`. |
| **Legacy `app/build.gradle.kts` Hardcoded Signing Config** | **Rejected (Security)** | Contained committed keystore path/credentials in source archive. | Excluded completely; `NetworkMonitor` uses isolated external PKCS#12 keystore and GitHub Actions Secrets (`ANDROID_KEYSTORE_*`). | Verified zero secrets in git repository. |

---

## 4. License & Provenance Audit
- Inspected the full extracted archive (`بلا_عنوان.zip`): **no `LICENSE` file or third-party copyright header** was present anywhere in the legacy tree, and it uses only standard Android SDK / Jetpack Compose APIs (user-supplied private reference code).
- All integrated components were re-written and adapted into `NetworkMonitor`'s idiomatic module boundaries (`:core:model`, `:core:database`, `:core:monitoring`, `:core:vodafone`, `:core:vpn`, `:app`) with full Detekt compliance and unit/Robolectric test coverage.
