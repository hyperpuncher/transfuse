#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/.github/screenshots"
W=631
H=1406
R=34

# Optional first arg: adb transport id (e.g. ./scripts/update-screenshots.sh 10)
TID="${1:-}"
if [ -z "$TID" ]; then
    TID="$(adb devices -l | awk '/device / && !/TB320FC/ { for (i=1; i<=NF; i++) if ($i ~ /^transport_id:/) { sub(/^transport_id:/, "", $i); print $i; exit } }')"
fi
if [ -z "$TID" ]; then
    echo "error: no phone connected via adb (pass transport_id as arg 1)" >&2
    exit 1
fi

TMP="$(mktemp -d /tmp/transfuse-ss.XXXXXX)"
ORIG_RAW="$(adb -t "$TID" shell cmd uimode night 2>&1 || true)"
ORIG_MODE="auto"
case "$ORIG_RAW" in
    *auto*) ORIG_MODE="auto" ;;
    *yes*) ORIG_MODE="yes" ;;
    *no*) ORIG_MODE="no" ;;
esac

cleanup() {
    adb -t "$TID" shell cmd uimode night "$ORIG_MODE" >/dev/null 2>&1 || true
    rm -rf "$TMP"
}
trap cleanup EXIT

process_shot() {
    local src="$1" dst="$2" mask_col="${3:-}"
    local extra=()
    if [ -n "$mask_col" ]; then
        extra=(-fill "$mask_col" -draw "rectangle 72,1345 520,1418")
    fi
    magick "$src" "${extra[@]}" -resize "${W}x${H}!" -alpha on \
        \( -size "${W}x${H}" xc:none -fill white \
           -draw "roundrectangle 0,0 $((W - 1)),$((H - 1)) ${R},${R}" \) \
        -compose DstIn -composite \
        -quality 92 -define webp:method=6 "$dst"
}

mkdir -p "$OUT"

adb -t "$TID" shell cmd uimode night no >/dev/null
sleep 0.6
adb -t "$TID" shell am force-stop dev.transfuse.app
adb -t "$TID" shell am start -n dev.transfuse.app/.MainActivity >/dev/null
sleep 2
adb -t "$TID" exec-out screencap -p > "$TMP/apps-light.png"

adb -t "$TID" shell input tap 985 190
sleep 0.8
adb -t "$TID" exec-out screencap -p > "$TMP/settings-light.png"

adb -t "$TID" shell cmd uimode night yes >/dev/null
sleep 0.8
adb -t "$TID" exec-out screencap -p > "$TMP/settings-dark.png"

adb -t "$TID" shell input keyevent 4
sleep 0.8
adb -t "$TID" exec-out screencap -p > "$TMP/apps-dark.png"

process_shot "$TMP/apps-dark.png" "$OUT/apps-dark.webp"
process_shot "$TMP/apps-light.png" "$OUT/apps-light.webp"
process_shot "$TMP/settings-dark.png" "$OUT/settings-dark.webp" "#161619"
process_shot "$TMP/settings-light.png" "$OUT/settings-light.webp" "#FFFFFF"

echo "updated screenshots in $OUT"
