#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-/opt/android-ndk}}"
BUILD_TOOLS="$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n1)"
PLATFORM="$(find "$SDK/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' | sort -V | tail -n1)"
ANDROID_JAR="$PLATFORM/android.jar"

OUT="$ROOT/build"
APK_NAME="${APK_NAME:-transfuse.apk}"
rm -rf "$OUT"
mkdir -p "$OUT/res-flat" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/apk/lib/arm64-v8a"

echo "[1/6] building Blood android-arm64 cdylib..."
ANDROID_NDK_HOME="$NDK" blood build transfuse_app --emit cdylib --target android-arm64 -o "$OUT/apk/lib/arm64-v8a/libapp.so"

echo "[2/6] compiling Android resources..."
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/android-app/res" -o "$OUT/res.zip"
AAPT_ARGS=(
	-I "$ANDROID_JAR"
	--manifest "$ROOT/android-app/AndroidManifest.xml"
	--java "$OUT/gen"
	-o "$OUT/base.apk"
)
if [ -n "${VERSION_CODE:-}" ] || [ -n "${VERSION_NAME:-}" ]; then
	AAPT_ARGS+=(--replace-version)
fi
if [ -n "${VERSION_CODE:-}" ]; then
	AAPT_ARGS+=(--version-code "$VERSION_CODE")
fi
if [ -n "${VERSION_NAME:-}" ]; then
	AAPT_ARGS+=(--version-name "$VERSION_NAME")
fi
"$BUILD_TOOLS/aapt2" link "${AAPT_ARGS[@]}" "$OUT/res.zip"

echo "[3/6] compiling Java host..."
find "$ROOT/android-app/java" "$OUT/gen" -name "*.java" >"$OUT/sources.txt"
javac --release 21 -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"

echo "[4/6] dexing with d8..."
mapfile -t CLASSES < <(find "$OUT/classes" -name "*.class")
"$BUILD_TOOLS/d8" --min-api 28 --lib "$ANDROID_JAR" --output "$OUT/dex" "${CLASSES[@]}"

echo "[5/6] packaging and aligning APK..."
cp "$OUT/base.apk" "$OUT/unaligned.apk"
(cd "$OUT/dex" && zip -q -u "$OUT/unaligned.apk" classes.dex)
(cd "$OUT/apk" && zip -q -r -u "$OUT/unaligned.apk" lib)
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "[6/6] signing APK..."
KEYSTORE="${ANDROID_KEYSTORE_PATH:-${HOME}/.config/transfuse/debug.keystore}"
KS_PASS="${ANDROID_KEYSTORE_PASSWORD:-android}"
K_ALIAS="${ANDROID_KEY_ALIAS:-transfuse}"
K_PASS="${ANDROID_KEY_PASSWORD:-$KS_PASS}"
if [ ! -f "$KEYSTORE" ]; then
	mkdir -p "$(dirname "$KEYSTORE")"
	keytool -genkeypair -v -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$K_PASS" \
		-alias "$K_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
		-dname "CN=transfuse,O=dev,C=US" >/dev/null 2>&1
fi
"$BUILD_TOOLS/apksigner" sign \
	--ks "$KEYSTORE" \
	--ks-key-alias "$K_ALIAS" \
	--ks-pass "pass:$KS_PASS" \
	--key-pass "pass:$K_PASS" \
	--out "$OUT/$APK_NAME" \
	"$OUT/aligned.apk"

echo "built: $OUT/$APK_NAME ($(du -h "$OUT/$APK_NAME" | cut -f1))"
