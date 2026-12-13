#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"
ADB_BIN="${ADB_BIN:-/usr/local/lib/android-platform-tools/adb}"

SERIAL="${ANDROID_SERIAL:-}"
CONNECT_TARGET=""
APK_PATH="$REPO_ROOT/app/build/outputs/apk/debug/app-debug.apk"
NO_LAUNCH=false
DRY_RUN=false

usage() {
    cat <<'EOF'
Usage: scripts/deploy.sh [options]
  --serial, -s <serial>      Target device serial (or ANDROID_SERIAL env var)
  --connect <host:port>      Connect over ADB WiFi before deploying
  --apk <path>               Path to APK (default: app/build/outputs/apk/debug/app-debug.apk)
  --no-launch                Install APK without launching MainActivity
  --dry-run                  Validate arguments/inputs and print planned commands
  --help, -h                 Show this help message
EOF
}

require_option_value() {
    local flag="$1"
    if [[ $# -lt 2 || -z "$2" || "$2" == -* ]]; then
        echo "[FAIL] Option $flag requires a non-flag value" >&2
        exit 2
    fi
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --serial|-s)
            require_option_value "$1" "${2:-}"
            SERIAL="$2"
            shift 2
            ;;
        --connect)
            require_option_value "$1" "${2:-}"
            CONNECT_TARGET="$2"
            shift 2
            ;;
        --apk)
            require_option_value "$1" "${2:-}"
            APK_PATH="$2"
            shift 2
            ;;
        --no-launch)
            NO_LAUNCH=true
            shift
            ;;
        --dry-run)
            DRY_RUN=true
            shift
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            echo "[FAIL] Unknown option or argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ -n "$CONNECT_TARGET" ]]; then
    if [[ ! "$CONNECT_TARGET" =~ ^([A-Za-z0-9._-]+|\[[0-9a-fA-F:]+\]):([0-9]{1,5})$ ]]; then
        echo "[FAIL] Invalid --connect address (expected host:port): $CONNECT_TARGET" >&2
        exit 2
    fi
    PORT_STR="${BASH_REMATCH[2]}"
    PORT_NUM=$((10#$PORT_STR))
    if (( PORT_NUM < 1 || PORT_NUM > 65535 )); then
        echo "[FAIL] Port out of range (1..65535): $CONNECT_TARGET" >&2
        exit 2
    fi
fi

if [[ ! -f "$ADB_BIN" || ! -x "$ADB_BIN" ]]; then
    echo "[FAIL] adb binary missing or not executable: $ADB_BIN" >&2
    exit 1
fi

if [[ ! -f "$APK_PATH" || ! -s "$APK_PATH" ]]; then
    echo "[FAIL] APK missing or empty: $APK_PATH" >&2
    exit 1
fi

SERIAL_ARGS=()
if [[ -n "$SERIAL" ]]; then
    SERIAL_ARGS=(-s "$SERIAL")
elif [[ -n "$CONNECT_TARGET" ]]; then
    SERIAL_ARGS=(-s "$CONNECT_TARGET")
fi

if [[ "$DRY_RUN" == "true" ]]; then
    echo "[DRY-RUN] ADB_BIN=$ADB_BIN"
    echo "[DRY-RUN] APK_PATH=$APK_PATH"
    if [[ -n "$CONNECT_TARGET" ]]; then
        echo "[DRY-RUN] $ADB_BIN connect $CONNECT_TARGET"
    fi
    echo "[DRY-RUN] $ADB_BIN ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} get-state"
    echo "[DRY-RUN] $ADB_BIN ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} install -r $APK_PATH"
    if [[ "$NO_LAUNCH" == "false" ]]; then
        echo "[DRY-RUN] $ADB_BIN ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} shell am start -n com.switchr.app/.ui.MainActivity"
    fi
    exit 0
fi

if [[ -n "$CONNECT_TARGET" ]]; then
    CONNECT_OUT="$("$ADB_BIN" connect "$CONNECT_TARGET" 2>&1)" || {
        echo "[FAIL] adb connect failed: $CONNECT_OUT" >&2
        exit 1
    }
    if ! grep -qi "connected to" <<<"$CONNECT_OUT" || grep -qiE "failed|cannot|unable" <<<"$CONNECT_OUT"; then
        echo "[FAIL] adb connect rejected: $CONNECT_OUT" >&2
        exit 1
    fi
fi

STATE_OUT="$("$ADB_BIN" ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} get-state 2>&1)" || {
    echo "[FAIL] adb get-state failed: $STATE_OUT" >&2
    exit 1
}
STATE_TRIMMED="$(printf '%s' "$STATE_OUT" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
if [[ "$STATE_TRIMMED" != "device" ]]; then
    echo "[FAIL] Target device not ready (get-state='$STATE_TRIMMED')" >&2
    exit 1
fi

INSTALL_OUT="$("$ADB_BIN" ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} install -r "$APK_PATH" 2>&1)" || {
    echo "[FAIL] adb install failed: $INSTALL_OUT" >&2
    exit 1
}
if ! grep -Fq "Success" <<<"$INSTALL_OUT"; then
    echo "[FAIL] adb install did not report Success: $INSTALL_OUT" >&2
    exit 1
fi

if [[ "$NO_LAUNCH" == "false" ]]; then
    START_OUT="$("$ADB_BIN" ${SERIAL_ARGS[@]+"${SERIAL_ARGS[@]}"} shell am start -n com.switchr.app/.ui.MainActivity 2>&1)" || {
        echo "[FAIL] adb shell am start failed: $START_OUT" >&2
        exit 1
    }
    if grep -Eq "(Error:|Exception)" <<<"$START_OUT"; then
        echo "[FAIL] Activity launch reported an error: $START_OUT" >&2
        exit 1
    fi
fi

echo "[PASS] Deployment succeeded: $APK_PATH"
