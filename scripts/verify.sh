#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"

usage() {
    cat <<'EOF'
Usage:
  scripts/verify.sh
  scripts/verify.sh --prewarm
  scripts/verify.sh --check-apk <apk_path>
  scripts/verify.sh --help
EOF
}

check_apk() {
    local apk_path="$1"
    if [[ -z "$apk_path" || "$apk_path" == -* ]]; then
        echo "[FAIL] --check-apk requires a valid APK file path" >&2
        exit 2
    fi
    if [[ ! -f "$apk_path" || ! -s "$apk_path" ]]; then
        echo "[FAIL] APK missing or empty: $apk_path" >&2
        exit 1
    fi

    local aapt2_bin="${AAPT2_BIN:-/opt/android-sdk/build-tools/36.0.0/aapt2}"
    if [[ ! -f "$aapt2_bin" || ! -x "$aapt2_bin" ]]; then
        echo "[FAIL] aapt2 binary missing or not executable: $aapt2_bin" >&2
        exit 1
    fi

    local perms_output
    perms_output="$("$aapt2_bin" dump permissions "$apk_path")"

    if ! grep -Fq "package:" <<<"$perms_output"; then
        echo "[FAIL] Unexpected aapt2 dump permissions output (missing package:)" >&2
        echo "$perms_output" >&2
        exit 1
    fi
    if grep -Eq "(^|['\"[:space:]])android\.permission\.INTERNET(['\"[:space:]]|$)" <<<"$perms_output"; then
        echo "[FAIL] Forbidden permission detected in APK: android.permission.INTERNET" >&2
        exit 1
    fi
    if grep -Eq "(^|['\"[:space:]])android\.permission\.ACCESS_NETWORK_STATE(['\"[:space:]]|$)" <<<"$perms_output"; then
        echo "[FAIL] Forbidden permission detected in APK: android.permission.ACCESS_NETWORK_STATE" >&2
        exit 1
    fi

    echo "[PASS] APK permission audit passed: $apk_path"
}

TEMP_BUILD_CTX=""
cleanup_build_ctx() {
    if [[ -n "${TEMP_BUILD_CTX:-}" && -d "$TEMP_BUILD_CTX" ]]; then
        rm -rf "$TEMP_BUILD_CTX"
    fi
}
trap cleanup_build_ctx EXIT

run_in_docker() {
    local mode="$1"

    bash -n "$REPO_ROOT/scripts/verify.sh" "$REPO_ROOT/scripts/deploy.sh"

    local DOCKERFILE_SHA
    DOCKERFILE_SHA="$(sha256sum "$REPO_ROOT/Dockerfile.build" | awk '{print $1}')"
    local IMAGE_TAG="switchr-android-builder:${DOCKERFILE_SHA:0:12}"

    if ! docker image inspect "$IMAGE_TAG" >/dev/null 2>&1; then
        TEMP_BUILD_CTX="$(mktemp -d)"
        docker build \
            -f "$REPO_ROOT/Dockerfile.build" \
            -t "$IMAGE_TAG" \
            -t "switchr-android-builder:latest" \
            "$TEMP_BUILD_CTX"
        rm -rf "$TEMP_BUILD_CTX"
        TEMP_BUILD_CTX=""
    fi

    local lock_file="${XDG_RUNTIME_DIR:-/tmp}/switchr-gradle-cache-$(id -u).lock"
    exec 9>"$lock_file"
    flock -w 240 9 || {
        echo "[FAIL] Timed out waiting for Gradle cache lock: $lock_file" >&2
        exit 1
    }

    local host_uid
    local host_gid
    host_uid="$(id -u)"
    host_gid="$(id -g)"

    docker volume inspect switchr-gradle-cache >/dev/null 2>&1 || docker volume create switchr-gradle-cache >/dev/null
    docker run --rm -u 0:0 -v "switchr-gradle-cache:/gradle-cache" "$IMAGE_TAG" \
        sh -c "mkdir -p /gradle-cache/home /gradle-cache/android-user-home && chown $host_uid:$host_gid /gradle-cache /gradle-cache/home /gradle-cache/android-user-home && chmod 0755 /gradle-cache /gradle-cache/home /gradle-cache/android-user-home"

    local container_cmd
    if [[ "$mode" == "prewarm" ]]; then
        container_cmd='./gradlew --no-daemon --build-cache compileDebugUnitTestKotlin lintDebug assembleDebug'
    else
        container_cmd='./gradlew --no-daemon --build-cache testDebugUnitTest lintDebug assembleDebug && bash scripts/verify.sh --check-apk /workspace/app/build/outputs/apk/debug/app-debug.apk'
    fi

    docker run --rm \
        -u "$host_uid:$host_gid" \
        -e HOME=/gradle-cache/home \
        -e GRADLE_USER_HOME=/gradle-cache \
        -e ANDROID_USER_HOME=/gradle-cache/android-user-home \
        -v "switchr-gradle-cache:/gradle-cache" \
        -v "$REPO_ROOT:/workspace" \
        -w /workspace \
        "$IMAGE_TAG" \
        bash -c "$container_cmd"
}

main() {
    if [[ $# -eq 0 ]]; then
        run_in_docker "verify"
        exit 0
    fi

    case "$1" in
        --help|-h)
            if [[ $# -ne 1 ]]; then
                echo "[FAIL] Unexpected arguments after $1" >&2
                exit 2
            fi
            usage
            exit 0
            ;;
        --prewarm)
            if [[ $# -ne 1 ]]; then
                echo "[FAIL] Unexpected arguments after --prewarm" >&2
                exit 2
            fi
            run_in_docker "prewarm"
            exit 0
            ;;
        --check-apk)
            if [[ $# -ne 2 ]]; then
                echo "[FAIL] --check-apk requires exactly one <apk_path> argument" >&2
                exit 2
            fi
            check_apk "$2"
            exit 0
            ;;
        *)
            echo "[FAIL] Unknown option or argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
}

main "$@"
