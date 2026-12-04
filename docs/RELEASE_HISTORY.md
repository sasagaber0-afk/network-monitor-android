# Release History — `NetworkMonitor` Android

> **Public Release Key SHA-256 Certificate Fingerprint (PKCS#12 `networkmonitor`):**  
> `29dc0bee8201c37a21d14869964254c70d251d21de0b9364187136eb609fb688`

| Tag | `versionName` | `versionCode` | Date (UTC) | Distribution Assets | Status | Notes |
|---|---|---|---|---|---|---|
| [`v1.0.1`](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.1) | `1.0.1` | `1000100` | 2026-12-04 | `NetworkMonitor-v1.0.1-github-release.apk`, `NetworkMonitor-v1.0.1-play-release.aab`, `SHA256SUMS.txt`, `version.json` | Pending CI & Release | **P0 Post-Splash Crash Fix:** Replaces `execSQL("PRAGMA ...")` with `query()`, hardens `TinkSecretVault`/DataStore/FGS/SystemService/ProGuard cold-start paths, adds 10 startup regression test scenarios. Preserves `v1.0.0` release untouched. |
| [`v1.0.0`](https://github.com/sasagaber0-afk/network-monitor-android/releases/tag/v1.0.0) | `1.0.0` | `1000000` | 2026-12-04 | `NetworkMonitor-v1.0.0-github-release.apk`, `NetworkMonitor-v1.0.0-play-release.aab`, `SHA256SUMS.txt`, `version.json` | Published (`99609db`, superseded by `v1.0.1`) | Initial release; suffered P0 post-splash `SQLiteException` crash on physical devices due to `db.execSQL("PRAGMA wal_autocheckpoint=200;")` on Room open. |
