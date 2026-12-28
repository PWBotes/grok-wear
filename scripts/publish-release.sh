#!/usr/bin/env bash
set -euo pipefail

# Publishes a signed Grok Wear APK to https://grokwear.dev-env.online/releases/
# Modeled after Folio's scripts/publish-release.sh:
# - Verifies APK signature (apksigner --min-sdk-version 30) and package id (si.zya.grokwear)
# - Extracts versionCode & versionName via aapt2
# - Atomically writes GrokWear-v<versionName>-b<versionCode>.apk and latest.json with SHA-256
# - Verifies the live HTTPS endpoints return HTTP 200 without redirect

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
RELEASE_DIR="${GROKWEAR_RELEASE_DIR:-/home/grokwear/public_html/releases}"
BASE_URL="${GROKWEAR_BASE_URL:-https://grokwear.dev-env.online}"
EXPECTED_PKG="si.zya.grokwear"

if [[ $# -lt 1 ]]; then
    echo "Usage: $0 <path-to-signed.apk> [changelog line 1] [changelog line 2 ...]" >&2
    exit 1
fi

APK_SRC="$1"
shift
CHANGELOG=("$@")

if [[ ! -f "$APK_SRC" ]]; then
    echo "Error: APK not found: $APK_SRC" >&2
    exit 1
fi

find_tool() {
    local name="$1"
    if command -v "$name" >/dev/null 2>&1; then
        command -v "$name"
        return 0
    fi
    local roots=()
    [[ -n "${ANDROID_HOME:-}" ]] && roots+=("$ANDROID_HOME")
    [[ -n "${ANDROID_SDK_ROOT:-}" ]] && roots+=("$ANDROID_SDK_ROOT")
    roots+=("$HOME/.gemini/antigravity/scratch/.android-sdk" "$HOME/Android/Sdk" "/usr/lib/android-sdk")
    for root in "${roots[@]}"; do
        if [[ -d "$root/build-tools" ]]; then
            local found
            found="$(find "$root/build-tools" -maxdepth 2 -type f -name "$name" 2>/dev/null | sort -V | tail -n 1 || true)"
            if [[ -n "$found" && -x "$found" ]]; then
                echo "$found"
                return 0
            fi
        fi
    done
    return 1
}

APKSIGNER="$(find_tool apksigner || true)"
AAPT2="$(find_tool aapt2 || true)"

if [[ -z "$APKSIGNER" || -z "$AAPT2" ]]; then
    echo "Error: apksigner and aapt2 are required (set ANDROID_HOME or install Android build-tools)." >&2
    exit 1
fi

echo "Verifying APK signature..."
"$APKSIGNER" verify --min-sdk-version 30 --print-certs "$APK_SRC"

BADGING="$("$AAPT2" dump badging "$APK_SRC" | head -n 5)"
PKG_NAME="$(printf '%s\n' "$BADGING" | sed -n "s/.*package: name='\([^']*\)'.*/\1/p" | head -n 1)"
VERSION_CODE="$(printf '%s\n' "$BADGING" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" | head -n 1)"
VERSION_NAME="$(printf '%s\n' "$BADGING" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p" | head -n 1)"

if [[ "$PKG_NAME" != "$EXPECTED_PKG" ]]; then
    echo "Error: Expected package '$EXPECTED_PKG', got '$PKG_NAME'." >&2
    exit 1
fi
if [[ ! "$VERSION_CODE" =~ ^[0-9]+$ || "$VERSION_CODE" -le 0 ]]; then
    echo "Error: Invalid versionCode '$VERSION_CODE'." >&2
    exit 1
fi
if [[ -z "$VERSION_NAME" ]]; then
    echo "Error: Empty versionName." >&2
    exit 1
fi

SAFE_VER="$(printf '%s' "$VERSION_NAME" | tr -c 'A-Za-z0-9._-' '_')"
APK_NAME="GrokWear-v${SAFE_VER}-b${VERSION_CODE}.apk"
APK_DEST="${RELEASE_DIR}/${APK_NAME}"
APK_TMP="${APK_DEST}.tmp.$$"
JSON_DEST="${RELEASE_DIR}/latest.json"
JSON_TMP="${JSON_DEST}.tmp.$$"

SHA256="$(sha256sum "$APK_SRC" | awk '{print $1}')"
SIZE_BYTES="$(stat -c '%s' "$APK_SRC")"
PUBLISHED_AT="$(date -u +'%Y-%m-%dT%H:%M:%SZ')"
APK_URL="${BASE_URL}/releases/${APK_NAME}"

mkdir -p "$RELEASE_DIR"

cp "$APK_SRC" "$APK_TMP"
chmod 0644 "$APK_TMP"
mv -f "$APK_TMP" "$APK_DEST"

python3 - "$JSON_TMP" "$VERSION_CODE" "$VERSION_NAME" "$APK_URL" "$SHA256" "$SIZE_BYTES" "$PUBLISHED_AT" "${CHANGELOG[@]}" <<'PY'
import json, sys
out_path = sys.argv[1]
payload = {
    "versionCode": int(sys.argv[2]),
    "versionName": sys.argv[3],
    "apkUrl": sys.argv[4],
    "sha256": sys.argv[5],
    "sizeBytes": int(sys.argv[6]),
    "publishedAt": sys.argv[7],
    "changelog": [line for line in sys.argv[8:] if line.strip()],
}
with open(out_path, "w", encoding="utf-8") as f:
    json.dump(payload, f, indent=2)
    f.write("\n")
PY
chmod 0644 "$JSON_TMP"
mv -f "$JSON_TMP" "$JSON_DEST"

echo ""
echo "Published Grok Wear v${VERSION_NAME} (versionCode ${VERSION_CODE}):"
echo "  File:     ${APK_DEST}"
echo "  Manifest: ${JSON_DEST}"
echo "  SHA-256:  ${SHA256}"
echo "  Size:     ${SIZE_BYTES} bytes"

if command -v curl >/dev/null 2>&1; then
    echo ""
    echo "Checking live HTTPS endpoints..."
    MANIFEST_STATUS="$(curl -sS -o /dev/null -w '%{http_code}' "${BASE_URL}/releases/latest.json" || echo "000")"
    APK_STATUS="$(curl -sS -I -o /dev/null -w '%{http_code}' "${APK_URL}" || echo "000")"
    echo "  GET ${BASE_URL}/releases/latest.json -> HTTP ${MANIFEST_STATUS}"
    echo "  HEAD ${APK_URL} -> HTTP ${APK_STATUS}"
    if [[ "$MANIFEST_STATUS" != "200" || "$APK_STATUS" != "200" ]]; then
        echo "Warning: Live HTTPS check did not return 200 for both endpoints." >&2
        exit 1
    fi
fi
