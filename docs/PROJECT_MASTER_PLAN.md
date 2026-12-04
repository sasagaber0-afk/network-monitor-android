# Project Master Plan — `NetworkMonitor` Android (`sasagaber0-afk/network-monitor-android`)

- **Product Target:** Native Kotlin Android port of macOS `NetworkMonitor` (`com.myapps.NetworkMonitor`) targeting `com.myapps.networkmonitor` (`minSdk = 26`, `targetSdk = 35`).
- **Source Baseline:** 30 macOS Swift 6 files (`33,075 LOC`), 147 Swift XCTests, Cloudflare Worker, iOS Scriptable Companion, and **120 verified features (`F-001`–`F-120`)**.
- **Permanent Constraints:** Physical Android phone ONLY (zero emulators/AVDs, zero macOS runtime execution); cached GitHub Actions CI/CD builds to conserve local disk (`11 GiB` free) and internet bandwidth; strict 4-state feature parity honesty.

## Execution Waves & Completion Summary
1. **Wave A (Complete):** Dedicated GitHub repo, PKCS#12 release signing keystore & GitHub secrets, Phase 0.5 Audit, 12-module Gradle skeleton, `:core:model`, `:core:security`, `:core:database`, CI/Release workflows.
2. **Wave B (Complete):** `:core:network`, `:core:monitoring`, `:core:router` (Huawei B535/HiLink), `:core:vodafone` (Keycloak OAuth2, HAR, DXL, cURL, WebView bridge) + unit/`MockWebServer` suites.
3. **Wave C (Complete):** `:core:vpn` (DNS-intercept TUN + Fail-Closed Kill-Switch + `:18890` local proxy), `:core:companion` (Telegram + Cloudflare Worker), `:core:analytics` (rollups/forecast/prune), `:core:updater` (Play vs GitHub SHA-256 + cert-pinned OTA).
4. **Wave D (Complete):** Full Material 3 Compose app (5 bottom tabs + Analytics, Settings, ISP WebView Login + 6 Huawei Router tabs including `F-097`/`F-109`), non-blocking Foreground Service, Quick Settings Tile, Jetpack Glance Home Widget, EN/AR RTL layout & resources.
5. **Wave E (Complete — Releasing `v1.0.0`):** Independent adversarial audit -> all CRITICAL/HIGH & key MEDIUM security/lifecycle/test findings remediated -> CI 100% GREEN -> continuity docs & `README.md` updated -> signed `v1.0.0` GitHub Release (APK + AAB + `SHA256SUMS.txt` + `version.json`) -> ready for physical Android phone testing (`ANDROID_DEVICE_TEST_LOG.md`).
