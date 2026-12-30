#!/usr/bin/env bash
# Builds DOSland.apk without Gradle. Works in Termux (phone, ARM) and on desktop Linux/macOS.
#
# Missing pieces are installed automatically:
#   - Termux packages (openjdk-17, zip, unzip, curl, aapt) via `pkg`, when pkg exists
#   - Android command-line tools, platform android-34 and build-tools 34.0.0 into the SDK
#     via sdkmanager, downloaded from dl.google.com when they are not present
#
# Usage: ./build.sh            (SDK location: $ANDROID_HOME, else ~/android-sdk)
set -eu
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/android-sdk}}"
export ANDROID_HOME="$SDK"
PLATFORM=android-34
BT_VER=34.0.0
CMDLINE_URL="${CMDLINE_URL:-https://dl.google.com/android/repository/commandline-tools-linux-11076708_latest.zip}"
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"
SRC=app/src/main
BUILD=build
OUT=DOSland.apk
KS="$HOME/.dosland-debug.keystore"
BT="$SDK/build-tools/$BT_VER"

say() { echo "== $*"; }
die() { echo "error: $*" >&2; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

# Installs a Termux package if the command is missing and pkg is available.
ensure_cmd() {  # ensure_cmd <command> <termux-package>
  have "$1" && return 0
  if have pkg; then
    say "Installing $2 with pkg"
    pkg install -y "$2" >/dev/null || die "pkg install $2 failed"
  fi
  have "$1" || die "$1 not found. Install it (Termux: pkg install $2)."
}

# A tool runs here only if it does not fail with "cannot execute" (exit 126/127).
# SDK aapt/aapt2 are native x86 Linux binaries and fail on ARM phones.
runs() {
  local rc=0
  "$1" </dev/null >/dev/null 2>&1 || rc=$?
  [ "$rc" -ne 126 ] && [ "$rc" -ne 127 ]
}

fetch() {  # fetch <url> <dest>
  if have curl; then curl -fL --retry 3 -o "$2" "$1"
  elif have wget; then wget -q -O "$2" "$1"
  else die "need curl or wget to download $1"; fi
}

say "Checking tools"
ensure_cmd javac openjdk-17
ensure_cmd jar openjdk-17
ensure_cmd keytool openjdk-17
ensure_cmd zip zip
ensure_cmd unzip unzip
if ! have curl && ! have wget; then ensure_cmd curl curl; fi

# 1. Command-line tools (sdkmanager) if the SDK has none.
SDKMGR="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMGR" ]; then
  say "Downloading Android command-line tools"
  mkdir -p "$SDK/cmdline-tools"
  TMPZIP="$SDK/cmdline-tools-download.zip"
  fetch "$CMDLINE_URL" "$TMPZIP" || die "download failed: $CMDLINE_URL"
  rm -rf "$SDK/cmdline-tools/latest" "$SDK/cmdline-tools/tmp"
  unzip -q "$TMPZIP" -d "$SDK/cmdline-tools/tmp"
  mv "$SDK/cmdline-tools/tmp/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$SDK/cmdline-tools/tmp" "$TMPZIP"
fi

# 2. Platform and build-tools, if missing.
if [ ! -f "$ANDROID_JAR" ] || [ ! -d "$BT" ]; then
  say "Installing $PLATFORM and build-tools $BT_VER with sdkmanager (accepting licenses)"
  yes | "$SDKMGR" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
  "$SDKMGR" --sdk_root="$SDK" "platforms;$PLATFORM" "build-tools;$BT_VER" "platform-tools" \
    || die "sdkmanager could not install platform/build-tools (check the network)"
fi
[ -f "$ANDROID_JAR" ] || die "android.jar still missing at $ANDROID_JAR"

# 3. Pick the tools. Prefer ones that actually run on this machine.
pick() {  # pick <name>: prints a runnable path or nothing
  if [ -x "$BT/$1" ] && runs "$BT/$1"; then echo "$BT/$1"; return 0; fi
  if have "$1" && runs "$(command -v "$1")"; then command -v "$1"; return 0; fi
  return 1
}

AAPT2="$(pick aapt2 || true)"
AAPT="$(pick aapt || true)"
if [ -z "$AAPT2" ] && [ -z "$AAPT" ]; then
  ensure_cmd aapt aapt   # Termux's native aapt works on ARM
  AAPT="$(pick aapt || true)"
  [ -n "$AAPT" ] || die "no runnable aapt found"
fi

APKSIGNER="$(pick apksigner || true)"
[ -n "$APKSIGNER" ] || die "apksigner not found in $BT"

D8="$(pick d8 || true)"
[ -n "$D8" ] || die "d8 not found in $BT"

say "Using: aapt=${AAPT2:-$AAPT} d8=$D8 apksigner=$APKSIGNER"

rm -rf "$BUILD"
mkdir -p "$BUILD/classes" "$BUILD/dex"

say "[1/5] Packaging manifest and assets"
if [ -n "$AAPT2" ]; then
  "$AAPT2" link -o "$BUILD/unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "$SRC/AndroidManifest.xml" -A "$SRC/assets" \
    --min-sdk-version 24 --target-sdk-version 34
else
  "$AAPT" package -f -M "$SRC/AndroidManifest.xml" -A "$SRC/assets" \
    -I "$ANDROID_JAR" -F "$BUILD/unsigned.apk"
fi

compile() {  # compile <javac -g option>
  rm -rf "$BUILD/classes" "$BUILD/classes.jar"
  mkdir -p "$BUILD/classes"
  javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options "$1" -cp "$ANDROID_JAR" -d "$BUILD/classes" \
    $(find "$SRC/java" -name '*.java')
  # d8 gets one jar, not dozens of loose class files.
  jar --create --file "$BUILD/classes.jar" -C "$BUILD/classes" .
}

dex() {  # dex: runs d8 on the jar, writes classes.dex
  rm -rf "$BUILD/dex"; mkdir -p "$BUILD/dex"
  "$D8" --min-api 24 --lib "$ANDROID_JAR" --output "$BUILD/dex" "$BUILD/classes.jar"
}

say "[2/5] Compiling Java"
compile -g
say "[3/5] Dexing"
if ! dex; then
  # R8 has crashed on debug info before. Retry without it.
  say "d8 failed; recompiling without debug info and retrying"
  compile -g:none
  dex || die "d8 failed again (see the output above)"
fi

say "[4/5] Adding classes.dex"
(cd "$BUILD/dex" && zip -q -j ../unsigned.apk classes.dex)

say "[5/5] Signing with a debug key"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass android -keypass android \
    -alias dosland -keyalg RSA -keysize 2048 -validity 20000 -dname "CN=DOSland" >/dev/null
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias dosland --out "$OUT" "$BUILD/unsigned.apk"

echo "Built $OUT"
