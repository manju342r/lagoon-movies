#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p vendor/{dl,mpv-win,jdk-win}
fetch() {
  local file=vendor/dl/$1
  if [[ ! -f "$file" ]]; then
    curl -fL --retry 3 "$2" -o "$file.part"
    mv "$file.part" "$file"
  fi
  echo "$3  $file" | sha256sum -c -
}
fetch jdk-win.zip 'https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/OpenJDK21U-jdk_x64_windows_hotspot_21.0.13.1_2.zip' bbebea1469996b276683c9299c227b294f85c847039c82633218186a4ad4fbf2
fetch mpv-win.7z 'https://github.com/shinchiro/mpv-winbuild-cmake/releases/download/20261210/mpv-x86_64-20261210-git-afd386480c.7z' f91b579ecbbf620c7dcd4de100e5a79589fb5ea224e9d2e95c78c792d5eea63a
bsdtar -xf vendor/dl/mpv-win.7z -C vendor/mpv-win mpv.exe d3dcompiler_43.dll
bsdtar -xf vendor/dl/jdk-win.zip -C vendor/jdk-win '*/jmods/*' '*/release'
if [[ ! -f build/jre/bin/java.exe ]]; then
  jlink --module-path vendor/jdk-win/jdk-21.0.13.1+2/jmods --add-modules java.base,java.logging,java.net.http,java.xml,jdk.httpserver,jdk.crypto.ec,jdk.charsets,jdk.unsupported \
    --no-header-files --no-man-pages --strip-debug --compress=zip-6 --output build/jre
fi
