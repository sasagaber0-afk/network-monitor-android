# Release History — `NetworkMonitor` Android

> **Public Release Key SHA-256 Certificate Fingerprint (PKCS#12 `networkmonitor`):**  
> `29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688`

| Tag | `versionName` | `versionCode` | Date (UTC) | Distribution Assets | Status | Notes |
|---|---|---|---|---|---|---|
| [`v1.0.2`](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.2) | `1.0.2` | `1000200` | 2026-12-04 | `NetworkMonitor-v1.0.2-github-release.apk`, `NetworkMonitor-v1.0.2-play-release.aab`, `SHA256SUMS.txt`, `version.json` | Pending CI & Release | **WebView Route Crash Fix & UI/ViewModel Hardening:** Fixes `isp_web_login` missing `NavHost` destination caught on live Redmi Note 14 (`17:06:09`), hardens `IspWebLoginScreen` JS bridge & `MainViewModel` async/export/sync guards, and fixes switch-row wrapping across Compose screens. |
| [`v1.0.1`](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.1) | `1.0.1` | `1000100` | 2026-12-04 | `NetworkMonitor-v1.0.1-github-release.apk`, `NetworkMonitor-v1.0.1-play-release.aab`, `SHA256SUMS.txt`, `version.json` | Published (`d0f0ddd`, superseded by `v1.0.2`) | **P0 Post-Splash Crash Fix:** Verified cold start, SQLite WAL persistence, notifications & VPN service on Redmi Note 14 (`24117RN76G`). Live test uncovered `isp_web_login` NavHost crash fixed in `v1.0.2`. |
| [`v1.0.0`](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.0) | `1.0.0` | `1000000` | 2026-12-04 | `NetworkMonitor-v1.0.0-github-release.apk`, `NetworkMonitor-v1.0.0-play-release.aab`, `SHA256SUMS.txt`, `version.json` | Published (`99609db`, superseded by `v1.0.1`) | Initial release; suffered P0 post-splash `SQLiteException` crash on physical devices due to `db.execSQL("PRAGMA wal_autocheckpoint=200;")` on Room open. |
