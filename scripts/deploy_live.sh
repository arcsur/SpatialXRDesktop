#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SERIAL=""
SKIP_BUILD=0

while [[ $# -gt 0 ]]; do
    case "$1" in
        --serial|-s)
            SERIAL="${2:?Missing serial value}"
            shift 2
            ;;
        --skip-build)
            SKIP_BUILD=1
            shift
            ;;
        *)
            echo "Usage: $0 [--serial <adb-serial>] [--skip-build]" >&2
            exit 1
            ;;
    esac
done

if [[ "$SKIP_BUILD" -eq 0 ]]; then
    ./scripts/verify.sh
fi

if [[ -z "$SERIAL" ]]; then
    # Prefer wireless ADB mDNS transport (single USB-C port occupied by VITURE glasses)
    SERIAL="$(adb devices | awk 'NR>1 && $2=="device" && $1 ~ /_adb-tls-connect/ {print $1; exit}')"
    if [[ -z "$SERIAL" ]]; then
        SERIAL="$(adb devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
    fi
fi

if [[ -z "$SERIAL" ]]; then
    echo "ERROR: No connected ADB device found. Enable wireless debugging and connect first." >&2
    adb devices -l
    exit 1
fi

APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK_PATH" ]]; then
    echo "ERROR: APK not found at $APK_PATH (run without --skip-build)" >&2
    exit 1
fi

echo "=== Deploying to device: $SERIAL ==="
DEX_SETTING="$(adb -s "$SERIAL" shell settings get global dex_auto_start_with_hdmi 2>/dev/null | tr -d '\r' || true)"
echo "Samsung DeX HDMI auto-start setting: ${DEX_SETTING:-unknown} (0 recommended)"

if ! adb -s "$SERIAL" install -r -t --deprecated-fastdeploy "$APK_PATH"; then
    echo "Fastdeploy unavailable, falling back to full install..."
    adb -s "$SERIAL" install -r -t "$APK_PATH"
fi
adb -s "$SERIAL" logcat -c
adb -s "$SERIAL" shell am start -n com.spatial.xr/.MainActivity

sleep 2
adb -s "$SERIAL" shell am broadcast -a com.spatial.xr.DEBUG_CMD --es cmd dump_state >/dev/null || true
sleep 1

echo ""
echo "=== Startup Telemetry & Health Check ==="
adb -s "$SERIAL" logcat -d -s SpatialTelemetry SpatialXR_JNI VitureCameraStreamer MediaPipeHandTracker | tail -n 30
