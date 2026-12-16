#!/usr/bin/env bash
set -euo pipefail
set +x

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd -P)"

usage() {
    cat <<'EOF'
Usage: scripts/release.sh [options]
  --env-file <path>      Optional env file defining SWITCHR_KEYSTORE_* and/or SWITCHR_VERSION_*
  --out-dir <dir>        Output directory for signed release APK (default: <repo>/dist)
  --version-name <ver>   Override versionName (precedence: CLI > --env-file > env > 1.0.0)
  --version-code <int>   Override versionCode (precedence: CLI > --env-file > env > 1)
  --help, -h             Show this help message
EOF
}

require_option_value() {
    local flag="$1"
    if [[ $# -lt 2 || -z "$2" || "$2" == -* ]]; then
        echo "[FAIL] Option $flag requires a non-flag value" >&2
        exit 2
    fi
}

trim_outer_whitespace() {
    local s="$1"
    s="${s#"${s%%[![:space:]]*}"}"
    s="${s%"${s##*[![:space:]]}"}"
    printf '%s' "$s"
}

TEMP_BUILD_CTX=""
TMP_APK=""
TMP_SHA256=""
PUBLISHED_APK_PENDING_SIDECAR=""
cleanup() {
    if [[ -n "${TEMP_BUILD_CTX:-}" && -d "$TEMP_BUILD_CTX" ]]; then
        rm -rf "$TEMP_BUILD_CTX"
    fi
    if [[ -n "${TMP_APK:-}" && -f "$TMP_APK" ]]; then
        rm -f "$TMP_APK"
    fi
    if [[ -n "${TMP_SHA256:-}" && -f "$TMP_SHA256" ]]; then
        rm -f "$TMP_SHA256"
    fi
    if [[ -n "${PUBLISHED_APK_PENDING_SIDECAR:-}" ]]; then
        rm -f "$PUBLISHED_APK_PENDING_SIDECAR" "${PUBLISHED_APK_PENDING_SIDECAR}.sha256"
    fi
}
trap cleanup EXIT INT TERM

# Step A: Snapshot incoming host environment and clear secrets from parent shell immediately
HOST_ENV_KEYSTORE_PATH="${SWITCHR_KEYSTORE_PATH:-}"
HOST_ENV_KEYSTORE_PASSWORD="${SWITCHR_KEYSTORE_PASSWORD:-}"
HOST_ENV_KEY_ALIAS="${SWITCHR_KEY_ALIAS:-}"
HOST_ENV_KEY_PASSWORD="${SWITCHR_KEY_PASSWORD:-}"

HOST_ENV_VERSION_NAME_SET=false
HOST_ENV_VERSION_NAME=""
if [[ -n "${SWITCHR_VERSION_NAME+x}" ]]; then
    HOST_ENV_VERSION_NAME_SET=true
    HOST_ENV_VERSION_NAME="$SWITCHR_VERSION_NAME"
fi

HOST_ENV_VERSION_CODE_SET=false
HOST_ENV_VERSION_CODE=""
if [[ -n "${SWITCHR_VERSION_CODE+x}" ]]; then
    HOST_ENV_VERSION_CODE_SET=true
    HOST_ENV_VERSION_CODE="$SWITCHR_VERSION_CODE"
fi

unset SWITCHR_KEYSTORE_PATH SWITCHR_KEYSTORE_PASSWORD SWITCHR_KEY_ALIAS SWITCHR_KEY_PASSWORD

# Step B: Parse all CLI flags before loading --env-file so argument order never alters precedence
ENV_FILE=""
OUT_DIR="$REPO_ROOT/dist"
CLI_VERSION_NAME_SET=false
CLI_VERSION_NAME=""
CLI_VERSION_CODE_SET=false
CLI_VERSION_CODE=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        --env-file)
            require_option_value "$1" "${2:-}"
            ENV_FILE="$2"
            shift 2
            ;;
        --out-dir)
            require_option_value "$1" "${2:-}"
            OUT_DIR="$2"
            shift 2
            ;;
        --version-name)
            require_option_value "$1" "${2:-}"
            CLI_VERSION_NAME_SET=true
            CLI_VERSION_NAME="$2"
            shift 2
            ;;
        --version-code)
            require_option_value "$1" "${2:-}"
            CLI_VERSION_CODE_SET=true
            CLI_VERSION_CODE="$2"
            shift 2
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

# Step C: Load --env-file safely line-by-line (no eval, no source, strict allowlist)
ENV_FILE_KEYSTORE_PATH_SET=false
ENV_FILE_KEYSTORE_PATH=""
ENV_FILE_KEYSTORE_PASSWORD_SET=false
ENV_FILE_KEYSTORE_PASSWORD=""
ENV_FILE_KEY_ALIAS_SET=false
ENV_FILE_KEY_ALIAS=""
ENV_FILE_KEY_PASSWORD_SET=false
ENV_FILE_KEY_PASSWORD=""
ENV_FILE_VERSION_NAME_SET=false
ENV_FILE_VERSION_NAME=""
ENV_FILE_VERSION_CODE_SET=false
ENV_FILE_VERSION_CODE=""

printf -v SQ '\047'
printf -v BT '\140'

parse_env_file() {
    local env_file="$1"
    if [[ ! -f "$env_file" || ! -r "$env_file" ]]; then
        echo "[FAIL] Env file missing or not readable: $env_file" >&2
        exit 1
    fi

    if [[ "$(LC_ALL=C tr -cd '\000' < "$env_file" | wc -c)" -ne 0 ]]; then
        echo "[FAIL] Invalid entry in env-file (binary NUL byte detected)" >&2
        exit 1
    fi

    local line_num=0
    local raw_line=""
    while IFS= read -r raw_line || [[ -n "$raw_line" ]]; do
        line_num=$((line_num + 1))
        local line="${raw_line%$'\r'}"
        local trimmed_leading="${line#"${line%%[![:space:]]*}"}"

        if [[ -z "$trimmed_leading" || "${trimmed_leading:0:1}" == "#" ]]; then
            continue
        fi

        local assignment="$trimmed_leading"
        if [[ "$trimmed_leading" =~ ^export[[:space:]]+(.*)$ ]]; then
            assignment="${BASH_REMATCH[1]}"
        fi

        if [[ ! "$assignment" =~ ^([A-Za-z_][A-Za-z0-9_]*)=(.*)$ ]]; then
            echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
            exit 1
        fi

        local key="${BASH_REMATCH[1]}"
        local val="${BASH_REMATCH[2]}"

        case "$key" in
            SWITCHR_KEYSTORE_PATH|SWITCHR_KEYSTORE_PASSWORD|SWITCHR_KEY_ALIAS|SWITCHR_KEY_PASSWORD|SWITCHR_VERSION_NAME|SWITCHR_VERSION_CODE)
                ;;
            *)
                echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
                exit 1
                ;;
        esac

        if [[ -n "$val" ]]; then
            local first_char="${val:0:1}"
            local last_char="${val: -1}"
            if [[ "$first_char" == "\"" ]]; then
                if [[ ${#val} -lt 2 || "$last_char" != "\"" ]]; then
                    echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
                    exit 1
                fi
                val="${val:1:${#val}-2}"
            elif [[ "$first_char" == "$SQ" ]]; then
                if [[ ${#val} -lt 2 || "$last_char" != "$SQ" ]]; then
                    echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
                    exit 1
                fi
                val="${val:1:${#val}-2}"
            elif [[ "$last_char" == "\"" || "$last_char" == "$SQ" ]]; then
                echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
                exit 1
            fi
        fi

        if printf '%s' "$val" | LC_ALL=C grep -q '[[:cntrl:]]'; then
            echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
            exit 1
        fi

        case "$key" in
            SWITCHR_KEYSTORE_PATH|SWITCHR_KEY_ALIAS|SWITCHR_VERSION_NAME|SWITCHR_VERSION_CODE)
                if [[ "$val" == *'$'* || "$val" == *"$BT"* ]]; then
                    echo "[FAIL] Invalid entry in env-file at line $line_num" >&2
                    exit 1
                fi
                ;;
        esac

        case "$key" in
            SWITCHR_KEYSTORE_PATH)
                ENV_FILE_KEYSTORE_PATH_SET=true
                ENV_FILE_KEYSTORE_PATH="$val"
                ;;
            SWITCHR_KEYSTORE_PASSWORD)
                ENV_FILE_KEYSTORE_PASSWORD_SET=true
                ENV_FILE_KEYSTORE_PASSWORD="$val"
                ;;
            SWITCHR_KEY_ALIAS)
                ENV_FILE_KEY_ALIAS_SET=true
                ENV_FILE_KEY_ALIAS="$val"
                ;;
            SWITCHR_KEY_PASSWORD)
                ENV_FILE_KEY_PASSWORD_SET=true
                ENV_FILE_KEY_PASSWORD="$val"
                ;;
            SWITCHR_VERSION_NAME)
                ENV_FILE_VERSION_NAME_SET=true
                ENV_FILE_VERSION_NAME="$val"
                ;;
            SWITCHR_VERSION_CODE)
                ENV_FILE_VERSION_CODE_SET=true
                ENV_FILE_VERSION_CODE="$val"
                ;;
        esac
    done < "$env_file"
}

if [[ -n "$ENV_FILE" ]]; then
    parse_env_file "$ENV_FILE"
fi

# Step D: Resolve effective credentials and version precedence (CLI > --env-file > env > default)
if [[ "$ENV_FILE_KEYSTORE_PATH_SET" == "true" ]]; then
    EFFECTIVE_KEYSTORE_PATH="$ENV_FILE_KEYSTORE_PATH"
else
    EFFECTIVE_KEYSTORE_PATH="$HOST_ENV_KEYSTORE_PATH"
fi
EFFECTIVE_KEYSTORE_PATH="$(trim_outer_whitespace "$EFFECTIVE_KEYSTORE_PATH")"

if [[ "$ENV_FILE_KEYSTORE_PASSWORD_SET" == "true" ]]; then
    EFFECTIVE_KEYSTORE_PASSWORD="$ENV_FILE_KEYSTORE_PASSWORD"
else
    EFFECTIVE_KEYSTORE_PASSWORD="$HOST_ENV_KEYSTORE_PASSWORD"
fi

if [[ "$ENV_FILE_KEY_ALIAS_SET" == "true" ]]; then
    EFFECTIVE_KEY_ALIAS="$ENV_FILE_KEY_ALIAS"
else
    EFFECTIVE_KEY_ALIAS="$HOST_ENV_KEY_ALIAS"
fi
EFFECTIVE_KEY_ALIAS="$(trim_outer_whitespace "$EFFECTIVE_KEY_ALIAS")"

if [[ "$ENV_FILE_KEY_PASSWORD_SET" == "true" ]]; then
    EFFECTIVE_KEY_PASSWORD="$ENV_FILE_KEY_PASSWORD"
else
    EFFECTIVE_KEY_PASSWORD="$HOST_ENV_KEY_PASSWORD"
fi

if [[ "$CLI_VERSION_NAME_SET" == "true" ]]; then
    EXPECTED_VERSION_NAME="$CLI_VERSION_NAME"
elif [[ "$ENV_FILE_VERSION_NAME_SET" == "true" ]]; then
    EXPECTED_VERSION_NAME="$ENV_FILE_VERSION_NAME"
elif [[ "$HOST_ENV_VERSION_NAME_SET" == "true" && -n "$HOST_ENV_VERSION_NAME" ]]; then
    EXPECTED_VERSION_NAME="$HOST_ENV_VERSION_NAME"
else
    EXPECTED_VERSION_NAME="1.0.0"
fi
EXPECTED_VERSION_NAME="$(trim_outer_whitespace "$EXPECTED_VERSION_NAME")"

if [[ "$CLI_VERSION_CODE_SET" == "true" ]]; then
    EXPECTED_VERSION_CODE="$CLI_VERSION_CODE"
elif [[ "$ENV_FILE_VERSION_CODE_SET" == "true" ]]; then
    EXPECTED_VERSION_CODE="$ENV_FILE_VERSION_CODE"
elif [[ "$HOST_ENV_VERSION_CODE_SET" == "true" && -n "$HOST_ENV_VERSION_CODE" ]]; then
    EXPECTED_VERSION_CODE="$HOST_ENV_VERSION_CODE"
else
    EXPECTED_VERSION_CODE="1"
fi
EXPECTED_VERSION_CODE="$(trim_outer_whitespace "$EXPECTED_VERSION_CODE")"

if [[ ! "$EXPECTED_VERSION_NAME" =~ ^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$ ]]; then
    echo "[FAIL] Invalid versionName: must match ^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$" >&2
    exit 2
fi
if [[ ! "$EXPECTED_VERSION_CODE" =~ ^[1-9][0-9]*$ ]]; then
    echo "[FAIL] Invalid versionCode: must be an integer >= 1" >&2
    exit 2
fi

# Step E: Fail-closed pre-Docker credential, path, and Linux DAC readability checks
missing_vars=()
[[ -z "$EFFECTIVE_KEYSTORE_PATH" ]] && missing_vars+=("SWITCHR_KEYSTORE_PATH")
[[ -z "$EFFECTIVE_KEYSTORE_PASSWORD" ]] && missing_vars+=("SWITCHR_KEYSTORE_PASSWORD")
[[ -z "$EFFECTIVE_KEY_ALIAS" ]] && missing_vars+=("SWITCHR_KEY_ALIAS")
[[ -z "$EFFECTIVE_KEY_PASSWORD" ]] && missing_vars+=("SWITCHR_KEY_PASSWORD")
if [[ ${#missing_vars[@]} -gt 0 ]]; then
    echo "[FAIL] Missing required release signing variables: ${missing_vars[*]}" >&2
    exit 1
fi

if [[ "$EFFECTIVE_KEYSTORE_PATH" == *'$'* || "$EFFECTIVE_KEYSTORE_PATH" == *"$BT"* ]]; then
    echo "[FAIL] Invalid shell expansion characters in SWITCHR_KEYSTORE_PATH" >&2
    exit 1
fi
if [[ "$EFFECTIVE_KEY_ALIAS" == *'$'* || "$EFFECTIVE_KEY_ALIAS" == *"$BT"* ]]; then
    echo "[FAIL] Invalid shell expansion characters in SWITCHR_KEY_ALIAS" >&2
    exit 1
fi

if ! KEYSTORE_REALPATH="$(realpath -e -- "$EFFECTIVE_KEYSTORE_PATH" 2>/dev/null)"; then
    echo "[FAIL] Release keystore file does not exist (SWITCHR_KEYSTORE_PATH)" >&2
    exit 1
fi
if [[ ! -f "$KEYSTORE_REALPATH" || ! -r "$KEYSTORE_REALPATH" || ! -s "$KEYSTORE_REALPATH" ]]; then
    echo "[FAIL] Release keystore file is missing, empty, or unreadable (SWITCHR_KEYSTORE_PATH)" >&2
    exit 1
fi

host_uid="$(id -u)"
host_gid="$(id -g)"
read -r ks_uid ks_gid ks_mode <<<"$(stat -c "%u %g %a" "$KEYSTORE_REALPATH")"
ks_readable_in_container=false
if [[ "$ks_uid" -eq "$host_uid" ]]; then
    if (( (8#$ks_mode & 8#400) != 0 )); then ks_readable_in_container=true; fi
elif [[ "$ks_gid" -eq "$host_gid" ]]; then
    if (( (8#$ks_mode & 8#040) != 0 )); then ks_readable_in_container=true; fi
else
    if (( (8#$ks_mode & 8#004) != 0 )); then ks_readable_in_container=true; fi
fi
if [[ "$ks_readable_in_container" != "true" ]]; then
    echo "[FAIL] Keystore file is not readable by container UID:GID ($host_uid:$host_gid)" >&2
    exit 1
fi

# Step F: Deterministic Docker build with shared flock cache and strict env -u secret isolation
bash -n "$REPO_ROOT/scripts/verify.sh" "$REPO_ROOT/scripts/deploy.sh" "$REPO_ROOT/scripts/release.sh"

DOCKERFILE_SHA="$(sha256sum "$REPO_ROOT/Dockerfile.build" | awk '{print $1}')"
IMAGE_TAG="switchr-android-builder:${DOCKERFILE_SHA:0:12}"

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

lock_file="${XDG_RUNTIME_DIR:-/tmp}/switchr-gradle-cache-$(id -u).lock"
exec 9>"$lock_file"
flock -w 240 9 || {
    echo "[FAIL] Timed out waiting for Gradle cache lock: $lock_file" >&2
    exit 1
}

docker volume inspect switchr-gradle-cache >/dev/null 2>&1 || docker volume create switchr-gradle-cache >/dev/null
docker run --rm -u 0:0 -v "switchr-gradle-cache:/gradle-cache" "$IMAGE_TAG" \
    sh -c "mkdir -p /gradle-cache/home /gradle-cache/android-user-home && chown $host_uid:$host_gid /gradle-cache /gradle-cache/home /gradle-cache/android-user-home && chmod 0755 /gradle-cache /gradle-cache/home /gradle-cache/android-user-home"

gradle_version_args=("-PswitchrVersionName=${EXPECTED_VERSION_NAME}" "-PswitchrVersionCode=${EXPECTED_VERSION_CODE}")

(
    export SWITCHR_KEY_ALIAS="$EFFECTIVE_KEY_ALIAS" \
           SWITCHR_KEYSTORE_PASSWORD="$EFFECTIVE_KEYSTORE_PASSWORD" \
           SWITCHR_KEY_PASSWORD="$EFFECTIVE_KEY_PASSWORD"
    exec docker run --rm \
        -u "$host_uid:$host_gid" \
        -e HOME=/gradle-cache/home \
        -e GRADLE_USER_HOME=/gradle-cache \
        -e ANDROID_USER_HOME=/gradle-cache/android-user-home \
        -e SWITCHR_KEYSTORE_PATH=/run/secrets/release.jks \
        -e SWITCHR_KEY_ALIAS \
        -e SWITCHR_KEYSTORE_PASSWORD \
        -e SWITCHR_KEY_PASSWORD \
        -v "$REPO_ROOT:/workspace" \
        -v "switchr-gradle-cache:/gradle-cache" \
        -v "$KEYSTORE_REALPATH:/run/secrets/release.jks:ro" \
        -w /workspace \
        "$IMAGE_TAG" \
        bash -c '
            set -euo pipefail
            env -u SWITCHR_KEYSTORE_PATH -u SWITCHR_KEYSTORE_PASSWORD -u SWITCHR_KEY_ALIAS -u SWITCHR_KEY_PASSWORD \
                ./gradlew --no-daemon --build-cache testDebugUnitTest lintDebug &&
            ./gradlew --no-daemon --build-cache assembleRelease "$@" &&
            env -u SWITCHR_KEYSTORE_PATH -u SWITCHR_KEYSTORE_PASSWORD -u SWITCHR_KEY_ALIAS -u SWITCHR_KEY_PASSWORD \
                bash scripts/verify.sh --check-release-apk /workspace/app/build/outputs/apk/release/app-release.apk
        ' _ "${gradle_version_args[@]}"
)

# Step G: Cross-check output-metadata.json versionName and publish atomically via mktemp + mv
METADATA_JSON="$REPO_ROOT/app/build/outputs/apk/release/output-metadata.json"
RELEASE_APK_SRC="$REPO_ROOT/app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "$METADATA_JSON" || ! -s "$METADATA_JSON" ]]; then
    echo "[FAIL] Missing or empty release output-metadata.json: $METADATA_JSON" >&2
    exit 1
fi
if [[ ! -f "$RELEASE_APK_SRC" || ! -s "$RELEASE_APK_SRC" ]]; then
    echo "[FAIL] Missing or empty built release APK: $RELEASE_APK_SRC" >&2
    exit 1
fi

BUILT_VERSION_NAME="$(grep -oE '"versionName"[[:space:]]*:[[:space:]]*"[^"]+"' "$METADATA_JSON" | head -n 1 | sed -E 's/.*"([^"]+)"$/\1/')"
if [[ -z "$BUILT_VERSION_NAME" || "$BUILT_VERSION_NAME" != "$EXPECTED_VERSION_NAME" ]]; then
    echo "[FAIL] Built APK versionName mismatch (expected=$EXPECTED_VERSION_NAME, actual=${BUILT_VERSION_NAME:-<missing>})" >&2
    exit 1
fi

mkdir -p "$OUT_DIR"
FINAL_APK="$OUT_DIR/Switchr-v${EXPECTED_VERSION_NAME}-release.apk"
FINAL_SHA256="${FINAL_APK}.sha256"
APK_BASENAME="$(basename -- "$FINAL_APK")"

TMP_APK="$(mktemp "$OUT_DIR/.Switchr-v${EXPECTED_VERSION_NAME}-release.apk.tmp.XXXXXX")"
cp -f "$RELEASE_APK_SRC" "$TMP_APK"
chmod 0644 "$TMP_APK"
PUBLISHED_APK_PENDING_SIDECAR="$FINAL_APK"
mv -f "$TMP_APK" "$FINAL_APK"
TMP_APK=""

APK_BYTES="$(stat -c "%s" "$FINAL_APK")"
APK_HUMAN="$(ls -lh "$FINAL_APK" | awk '{print $5}')"
APK_SHA256="$(sha256sum "$FINAL_APK" | awk '{print $1}')"
if [[ ! "$APK_SHA256" =~ ^[0-9a-f]{64}$ ]]; then
    echo "[FAIL] Invalid SHA-256 digest computed for release APK" >&2
    exit 1
fi

TMP_SHA256="$(mktemp "$OUT_DIR/.${APK_BASENAME}.sha256.tmp.XXXXXX")"
printf '%s  %s\n' "$APK_SHA256" "$APK_BASENAME" > "$TMP_SHA256"
chmod 0644 "$TMP_SHA256"
mv -f "$TMP_SHA256" "$FINAL_SHA256"
TMP_SHA256=""
PUBLISHED_APK_PENDING_SIDECAR=""

echo "[PASS] Signed release APK published: $FINAL_APK"
echo "[PASS] Release SHA-256 sidecar published: $FINAL_SHA256"
echo "[INFO] Version: ${EXPECTED_VERSION_NAME} (versionCode=${EXPECTED_VERSION_CODE})"
echo "[INFO] Size: ${APK_BYTES} bytes (${APK_HUMAN})"
echo "[INFO] SHA-256: ${APK_SHA256}"
