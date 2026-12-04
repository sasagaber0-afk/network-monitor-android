# NetworkMonitor Android

Native Kotlin + Jetpack Compose Android port of **NetworkMonitor** (`com.myapps.networkmonitor`, `minSdk = 26`, `targetSdk = 35`) — delivering live network speed & quota monitoring, Huawei B535 / HiLink 4G router control, Ana Vodafone Egypt DXL telemetry & guard alerts, non-root Local DNS/Kill-Switch VPN Guard, Cloudflare Worker + Telegram Bot companion sync, and verified GitHub Releases self-updates.

---

## Download & Install on Your Physical Android Phone

> **Android Phone Only Policy:** This app is built, statically analyzed, unit-tested, and signed exclusively on GitHub Actions `ubuntu-latest` — zero emulators, zero macOS runtime testing. Real-world acceptance testing runs directly on your Android phone.

1. Open **[GitHub Releases (`v1.0.0`)](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.0)**.
2. Download **`NetworkMonitor-v1.0.0-github-release.apk`** and **`SHA256SUMS.txt`**.
3. On your Android phone, tap the downloaded APK (allow **Install unknown apps** for your browser / Files app when prompted).
4. Verify the pinned release signing certificate SHA-256 fingerprint:
   ```
   29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688
   ```
5. On first launch, grant:
   - **Notifications** (`POST_NOTIFICATIONS` on Android 13+) for live speed ticker & quota/Vodafone alerts.
   - **Location / Nearby Wi-Fi Devices** (`ACCESS_FINE_LOCATION` / `NEARBY_WIFI_DEVICES`) for Wi-Fi SSID & BSSID network fingerprinting.
   - **Usage Access** (`PACKAGE_USAGE_STATS`) in Android Settings for per-app traffic attribution.
   - **VPN Consent** (optional, when enabling Local VPN Guard in the **Apps** tab).

Future updates in the **`github`** flavor check `releases/latest/download/version.json` with conditional `ETag`/`If-None-Match`, verify SHA-256 checksum AND the pinned signing certificate before launching Android's `PackageInstaller`. The **`play`** flavor omits `REQUEST_INSTALL_PACKAGES` and compiles with `NoOpPlayUpdater`.

---

## Architecture (12 Gradle Modules)

| Module | Responsibility |
|---|---|
| `:core:model` | Pure JVM domain models, `TrafficRateCalculator`, `HotspotClassifier`, `BillingCycleCalculator`, `EffectiveQuotaCalculator`, `BurnForecastCalculator`, `QuotaAlertEvaluator`, `VodafoneGuardEvaluator`, `OtpExtractor`, `CleanBrowsingPreset`, `RouterLTEBandInfo`. |
| `:core:security` | Hardware-backed Google Tink `AES256_GCM` + Android Keystore `SecretVault` (zero plaintext credentials in SQLite). |
| `:core:database` | Room SQLite (WAL mode + `ON DELETE CASCADE` FKs + corruption quarantine), DataStore `PreferencesStore`, `UsageAccumulator` (15s / 10 MiB / handover / sleep / termination flush w/ `flushMutex`), RFC 4180 CSV exporter w/ formula neutralization, WAL-checkpointed `.db` backup. |
| `:core:network` | `NO_PROXY` `DirectHttpClientFactory` (w/ Wi-Fi `Network.socketFactory` binding), pure-Kotlin RFC 1035 `UdpDnsResolver` + CleanBrowsing SafeSearch verifier, `NetworkDiagnosticsEngine` (TCP RTT/jitter/loss, `ipwho.is`, Cloudflare 10MB/2MB SpeedTest). |
| `:core:monitoring` | `AndroidTrafficMonitor` (`TrafficStats`), `AndroidRouteResolver` (`ConnectivityManager`), `AndroidNetworkIdentifier`, `AndroidPerAppTrafficMonitor` (`NetworkStatsManager` + VPN fusion), `UPnPRouterTrafficProbe` (SSDP + SOAP + HiLink). |
| `:core:router` | Full Huawei B535 / HiLink client: SCRAM-SHA256 + RSA-OAEP `;enc` APN/DNS encryption, public/authenticated telemetry, device block/unblock, static DHCP leases, hardware time rules, URL/IP website blocker + DoH bypass blocking (`F-097`), LTE band locking, antenna switch, SMS inbox + OTP extraction, USSD runner, reboot & monthly quota config. |
| `:core:vodafone` | Ana Vodafone Egypt engine: Keycloak OAuth2 refresh rotation + 401 retry (strict HTTPS `*.vodafone.com.eg` host guard), HAR importer, 6 DXL decoders, Chrome Copy-as-cURL parser, Arabic numeral & DOM fallback scraper, hardened WebView JS bridge. |
| `:core:vpn` | Safe non-root `NetworkMonitorVpnService` (DNS-intercept TUN `10.88.0.1/32` w/ `protect(DatagramSocket)` upstream forwarding + RFC 1035 NXDOMAIN replies in `MONITOR`/`DATA_SAVER`; fail-closed `0.0.0.0/0` + `::/0` blackhole in `KILL_SWITCH` excluding self & Telegram) + optional `LocalHttpProxyServer` (`:18890`). |
| `:core:companion` | Telegram Bot push (HTML-escaped) + `/vf`/`/status` command polling + Cloudflare Worker `/sync`, `/status`, `/refresh`, `/guard-policy` sync. |
| `:core:analytics` | Daily usage rollup, quota burn forecasting, CSV/SQLite export helpers, WorkManager `DatabasePruneWorker`. |
| `:core:updater` | Flavor-split `GitHubReleaseUpdater` (HTTPS-only, path-traversal safe, ETag 304, SHA-256 + single-signer cert pin, `InstallStatusReceiver`) vs `NoOpPlayUpdater`. |
| `:app` | Material 3 Jetpack Compose UI (5 bottom tabs + Analytics, Settings, ISP WebView Login), `NetworkMonitorService` (adaptive 1s/3s/10s Foreground Service), Jetpack Glance Home Widget, Quick Settings Tile, EN/AR RTL support. |

---

## Honest 4-State Verification Policy

We strictly track 4 separate statuses for all 120 macOS baseline features (`F-001`–`F-120`) in [`docs/FEATURE_PARITY_MASTER_REGISTER.md`](docs/FEATURE_PARITY_MASTER_REGISTER.md):
- **Implemented / Adapted:** Core + UI code built in Kotlin across all 12 modules (with Android OS adaptations and remaining v1.1 UI polish gaps documented explicitly).
- **CI Built:** Verified on GitHub Actions `ubuntu-latest` (`detekt`, `assembleGithubDebug`, `assemblePlayDebug`, and signed `assembleGithubRelease` + `bundlePlayRelease`).
- **Automated Tests:** Verified across all 14 unit/Robolectric/MockWebServer test suites (including both `github` and `play` flavors).
- **Physical Device:** **`Pending Phone`** — awaiting real-device field testing on your Android phone using [`docs/ANDROID_DEVICE_TEST_LOG.md`](docs/ANDROID_DEVICE_TEST_LOG.md).

---

## Documentation Index

- [`docs/PROJECT_STATE.md`](docs/PROJECT_STATE.md) — Current project ledger and completed execution waves.
- [`docs/FEATURE_PARITY_MASTER_REGISTER.md`](docs/FEATURE_PARITY_MASTER_REGISTER.md) — Complete 120-feature (`F-001`–`F-120`) 4-state parity matrix.
- [`docs/ARCHITECTURE_DECISIONS.md`](docs/ARCHITECTURE_DECISIONS.md) — Architecture Decision Records (`ADR-001`–`ADR-009`).
- [`docs/KNOWN_BLOCKERS.md`](docs/KNOWN_BLOCKERS.md) — Android OS platform boundaries and non-root design trade-offs.
- [`docs/ANDROID_DEVICE_TEST_LOG.md`](docs/ANDROID_DEVICE_TEST_LOG.md) — Step-by-step physical phone acceptance test checklist.
- [`docs/RELEASE_HISTORY.md`](docs/RELEASE_HISTORY.md) — Signed releases, version codes, and SHA-256 fingerprints.
