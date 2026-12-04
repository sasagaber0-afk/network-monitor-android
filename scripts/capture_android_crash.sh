#!/usr/bin/env bash
set -euo pipefail

PKG="com.myapps.networkmonitor"
ACTIVITY="${PKG}/.MainActivity"
OUT_FILE="${1:-crash_capture_$(date +%Y%m%d_%H%M%S).log}"

if ! command -v adb >/dev/null 2>&1; then
  echo "ERROR: adb is not installed or not on PATH." >&2
  exit 1
fi

DEVICE_STATE=$(adb get-state 2>/dev/null || true)
if [ "$DEVICE_STATE" != "device" ]; then
  echo "ERROR: No authorized physical Android device connected via adb (state='$DEVICE_STATE')." >&2
  adb devices -l || true
  exit 1
fi

{
  echo "=== Device Info ==="
  adb shell getprop ro.product.manufacturer
  adb shell getprop ro.product.model
  adb shell getprop ro.build.version.release
  adb shell getprop ro.build.version.sdk
  echo "=== Installed Package ==="
  adb shell dumpsys package "$PKG" | grep -E "versionName|versionCode" | head -n 5 || true
} | tee "$OUT_FILE"

echo "Clearing logcat buffer..."
adb logcat -c

echo "Force-stopping and launching ${ACTIVITY}..."
adb shell am force-stop "$PKG" || true
adb shell am start -n "$ACTIVITY"

sleep 5

{
  echo ""
  echo "=== Filtered Startup & Crash Logs (AndroidRuntime / SQLite / NetworkMonitor) ==="
  adb logcat -d -v threadtime AndroidRuntime:E SQLiteDatabase:E SQLiteLog:W NetworkMonitorDB:V NetworkMonitorPrefs:V TinkSecretVault:V NetworkMonitorApp:V NetworkMonitorSvc:V MonitorRuntimeHub:V MainViewModel:V System.err:W "*:S"
  echo ""
  echo "=== Process Status ==="
  adb shell pidof "$PKG" || echo "PROCESS_EXITED (not running)"
} | tee -a "$OUT_FILE"

echo "Saved diagnostic capture to: $OUT_FILE"
