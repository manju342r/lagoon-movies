#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

ARCH="${1:-$(uname -m)}"
case "$ARCH" in
  arm64|aarch64)
    MPV_URL='https://github.com/mpv-player/mpv/releases/download/v0.42.0/mpv-v0.42.0-macos-15-arm.zip'
    MPV_SHA='be1b8d2445e6880860869c080b8710dee189721f1fa4689840db6a2c10d7be69'
    MPV_ZIP='mpv-mac-arm64.zip'
    ;;
  x86_64|x64)
    MPV_URL='https://github.com/mpv-player/mpv/releases/download/v0.42.0/mpv-v0.42.0-macos-15-intel.zip'
    MPV_SHA=''
    MPV_ZIP='mpv-mac-x64.zip'
    ;;
  *)
    echo "Unsupported macOS arch: $ARCH" >&2
    exit 1
    ;;
esac

mkdir -p vendor/dl vendor/mpv-mac

file="vendor/dl/$MPV_ZIP"
if [[ ! -f "$file" ]]; then
  curl -fL --retry 3 "$MPV_URL" -o "$file.part"
  mv "$file.part" "$file"
fi
if [[ -n "$MPV_SHA" ]]; then
  echo "$MPV_SHA  $file" | shasum -a 256 -c -
fi

if [[ ! -x vendor/mpv-mac/mpv.app/Contents/MacOS/mpv ]]; then
  rm -rf vendor/mpv-mac
  mkdir -p vendor/mpv-mac
  unzip -q -o "$file" -d vendor/mpv-mac
  tar -xzf vendor/mpv-mac/mpv.tar.gz -C vendor/mpv-mac
  rm -f vendor/mpv-mac/mpv.tar.gz vendor/mpv-mac/mpv.app/Contents/MacOS/.gitkeep
fi

# Build compact macOS JRE via jlink from local JDK 21
if [[ ! -x build/jre-mac/bin/java ]]; then
  JDK_HOME="${JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
  rm -rf build/jre-mac
  "$JDK_HOME/bin/jlink" \
    --module-path "$JDK_HOME/jmods" \
    --add-modules java.base,java.logging,java.net.http,java.xml,jdk.httpserver,jdk.crypto.ec,jdk.charsets,jdk.unsupported \
    --no-header-files --no-man-pages --strip-debug --compress=zip-6 \
    --output build/jre-mac
fi

# Generate macOS .icns icon from build-res/icon.png if missing
if [[ ! -f build-res/icon.icns ]]; then
  iconset="$(mktemp -d)/icon.iconset"
  mkdir -p "$iconset"
  for sz in 16 32 128 256 512; do
    sips -z "$sz" "$sz" build-res/icon.png --out "$iconset/icon_${sz}x${sz}.png" >/dev/null
    sz2=$((sz * 2))
    sips -z "$sz2" "$sz2" build-res/icon.png --out "$iconset/icon_${sz}x${sz}@2x.png" >/dev/null
  done
  iconutil -c icns "$iconset" -o build-res/icon.icns
  rm -rf "$(dirname "$iconset")"
fi
