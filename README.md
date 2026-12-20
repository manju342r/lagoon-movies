<p align="center">
  <img src="docs/assets/banner.svg" alt="Lagoon — 4K Cinema on Every Screen" width="100%" />
</p>

<p align="center">
  <a href="https://github.com/lagoonitself/lagoon-movies/releases/latest">
    <img src="https://img.shields.io/github/v/release/lagoonitself/lagoon-movies?color=E50914&label=Latest%20Release&style=for-the-badge" alt="Latest Release" />
  </a>
  <img src="https://img.shields.io/badge/Android%20TV-4K%20HDR-18181B?style=for-the-badge&logo=android&logoColor=E50914" alt="Android TV" />
  <img src="https://img.shields.io/badge/Android%20Mobile-Touch%20UI-18181B?style=for-the-badge&logo=android&logoColor=E50914" alt="Android Mobile" />
  <img src="https://img.shields.io/badge/Desktop-Windows%2C%20macOS%20%26%20Linux-18181B?style=for-the-badge&logo=electron&logoColor=E50914" alt="Desktop" />
  <a href="https://github.com/lagoonitself/lagoon-music">
    <img src="https://img.shields.io/badge/Sister%20App-Lagoon%20Music-FA2D48?style=for-the-badge&logo=applemusic&logoColor=white" alt="Lagoon Music" />
  </a>
  <a href="https://github.com/lagoonitself">
    <img src="https://img.shields.io/badge/Made%20by-Anil%20(@lagoonitself)-E50914?style=for-the-badge&logo=github&logoColor=white" alt="Made by Anil" />
  </a>
</p>

<p align="center">
  <b>Lagoon Movies</b> is a fast, native-feeling 4K cinema suite built for <b>Android TV</b>, <b>Android Mobile</b>, <b>macOS</b>, <b>Windows</b>, and <b>Linux</b>.<br/>
  No bloated frameworks, no repetitive recommendation loops — just instant browsing, parallel range streaming, on-device ML discovery, and hardware-accelerated playback.
</p>

---

## Downloads — [Latest Release (`v2.5.0`)](https://github.com/lagoonitself/lagoon-movies/releases/latest)

| Platform | Package | Notes |
| --- | --- | --- |
| **Android TV / Google TV** | [**`lagoon-tv.apk`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-tv.apk) · Downloader code **`6376406`** | D-pad first, 4K UI, hardware ExoPlayer, Leanback banner, in-app OTA updates |
| **Android Phone & Tablet** | [**`lagoon-mobile.apk`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-mobile.apk) | Portrait, landscape & tablet responsive touch UI, PiP, in-app OTA updates |
| **macOS (Apple Silicon / arm64)** | [**`Lagoon-Movies-arm64.dmg`**](https://github.com/manju342r/lagoon-movies/releases/latest/download/Lagoon-Movies-arm64.dmg) | Native Apple Silicon DMG — bundles Temurin JRE 21 + `mpv` (MoltenVK/Metal) |
| **Windows 10 / 11 (x64)** | [**`Lagoon-Setup.exe`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/Lagoon-Setup.exe) | One-click installer — bundles Java 21 runtime + `mpv`, in-app OTA updates |
| **Windows 10 / 11 Portable** | [**`Lagoon-Portable.exe`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/Lagoon-Portable.exe) | Run directly from anywhere without installing, self-updating |
| **Linux Desktop (x64)** | [**`lagoon-desktop-linux.tar.gz`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-desktop-linux.tar.gz) | Includes one-command `./install.sh` + desktop entry, in-app OTA updates |
| **Update Feed & Checksums** | [**`update.json`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/update.json) · [**`SHA256SUMS.txt`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/SHA256SUMS.txt) | Signed OTA update manifest & SHA-256 verification hashes |

---

## How to Install

### Android TV / Google TV / Fire TV *(No Laptop Needed — ~30 Seconds)*

1. Open the **Google Play Store** (or Amazon Appstore) on your TV and install the free app **Downloader by AFTVnews**.
2. Open **Downloader** and enter the code **`6376406`** (or `aftv.news/6376406`) in the URL box, then press **Go**.
3. Wait a few seconds — the latest `lagoon-tv.apk` downloads automatically and opens Android's **Install** prompt.
4. *(First time only)* If Android asks for permission, click **Settings** → turn on **Allow from this source** for Downloader → press **Back** → click **Install**.
5. Open **Lagoon Movies** from your TV Apps row!

> **Alternative (Phone → TV):** Install the free **Send Files to TV** app on both your phone and TV, download [**`lagoon-tv.apk`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-tv.apk) on your phone, send it to your TV, and click **Install**.

### Android Phone & Tablet

1. Tap [**`lagoon-mobile.apk`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-mobile.apk) on your phone to download.
2. Open the downloaded file from your notifications or Files app.
3. *(First time only)* Allow **Install unknown apps** for your browser/Files app, then tap **Install**.

### macOS (Apple Silicon)

1. Download and open [**`Lagoon-Movies-arm64.dmg`**](https://github.com/manju342r/lagoon-movies/releases/latest/download/Lagoon-Movies-arm64.dmg).
2. Drag **Lagoon Movies.app** into **Applications**.
3. *(First time only — ad-hoc signed build)* Right-click **Lagoon Movies.app** → **Open**, or run:

```bash
xattr -dr com.apple.quarantine "/Applications/Lagoon Movies.app"
```

Everything (Java 21 runtime + `mpv` with Metal/VideoToolbox hardware decoding) is bundled — no extra setup needed.

### Windows 10 / 11

- **Recommended (Installer):** Download and run [**`Lagoon-Setup.exe`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/Lagoon-Setup.exe). *(If Windows SmartScreen appears, click **More info** → **Run anyway**.)* Everything (Java 21 + `mpv`) is bundled — no extra setup needed.
- **Portable (No Install):** Download and double-click [**`Lagoon-Portable.exe`**](https://github.com/lagoonitself/lagoon-movies/releases/latest/download/Lagoon-Portable.exe) from anywhere.

### Linux Desktop

Make sure `electron`, `java` (21+), and `mpv` are installed, then run:

```bash
curl -fL https://github.com/lagoonitself/lagoon-movies/releases/latest/download/lagoon-desktop-linux.tar.gz -o /tmp/lagoon-linux.tar.gz
tar -xzf /tmp/lagoon-linux.tar.gz -C /tmp
bash /tmp/lagoon-desktop-linux/install.sh
```

Launch **Lagoon Movies** from your application menu or run `lagoon` in a terminal.

### Automatic Over-the-Air (OTA) Updates

Once installed (`v2.5.0` or newer), you never need to repeat the manual install steps:
- Whenever a new version is released, an **Update now** button appears automatically at the top of Lagoon Movies (and anytime under **My Lagoon Movies → Check for updates**).
- Click **Update now** — Lagoon downloads the new version, verifies its SHA-256 checksum, and installs it directly on your TV, phone, Windows PC, or Linux desktop while keeping your watch history and **My list**.

---

## Screenshots

<table>
  <tr>
    <td width="67%" valign="top">
      <p align="center"><b>Android TV &amp; Desktop — Home</b></p>
      <img src="docs/assets/screenshot-tv-home.png" alt="Lagoon TV and Desktop Home" width="100%" />
      <br/><br/>
      <p align="center"><b>Exploratory Detail View — More Like This, Fresh Picks &amp; Hidden Gems</b></p>
      <img src="docs/assets/screenshot-tv-detail.png" alt="Lagoon Detail Page with Fresh Picks and Hidden Gems" width="100%" />
    </td>
    <td width="33%" valign="top">
      <p align="center"><b>Android Mobile</b></p>
      <img src="docs/assets/screenshot-mobile-home.png" alt="Lagoon Mobile Home" width="100%" />
    </td>
  </tr>
</table>

---

## Highlights & Engineering

- **Parallel Range Streaming (`ParallelRangeFetcher`)** — Splits large progressive streams into adaptive concurrent HTTP range workers (up to 8–24 workers on desktop, tuned for Android TV & mobile memory) with cached head slices and instant seek recovery.
- **On-Device ML Discovery & Anti-Slop Engine (`RecommendationEngine` + `CatalogRecommender`)**
  - Trains locally on your watch history, saved **My list**, language preferences, cast/director affinity, and thumbs-down signals — **zero tracking or cloud accounts**.
  - **MMR diversification** + session impression tracking ensures **More like this** never repeats the same list twice.
  - Dedicated **Hidden gems to explore** rails, **Fresh picks** button on every title, and **Shuffle picks** in category views.
  - Automatic anti-slop gate filters out unrated placeholders, future unreleased entries, and broken metadata.
- **Honest 4K & Wrong-Film Guards (`StreamSniffer` + `MediaIdentity`)**
  - Verifies actual container dimensions, runtime match (rejects wrong films before playback starts), and decodable device audio tracks (rejects unplayable DTS/Atmos tracks when a playable Hindi/Telugu/Tamil/English track exists).
- **Native Hardware Playback on Every Device**
  - **Android TV & Mobile:** Hardware-accelerated ExoPlayer (`NativePlayer`) with custom remote/touch OSD, preferred audio language auto-selection, and Picture-in-Picture.
  - **Windows & Linux Desktop:** Electron shell + Java 21 G1GC local engine + dedicated `mpv` playback window with custom Lua OSD (`mpv/freedooom.lua`), pipelined JSON IPC, GPU-composited rail scrolling, and passive compositor wheel input.

---

## Repository Structure

```text
lagoon/
├── freedooom/           # Android TV app (Java + ExoPlayer + 4K D-pad WebView UI)
├── freedooom-mobile/    # Android Mobile & Tablet app (Touch UI + PiP + ExoPlayer)
├── freedooom-desktop/   # macOS, Windows & Linux Desktop app (Electron + Java 21 Engine + mpv)
└── docs/assets/         # README banner & screenshots
```

---

## Build, Test & Deploy from Source

### Prerequisites
- **JDK 21** (Temurin 21 recommended)
- **Android SDK** (`aapt2`, `d8`, `zipalign`, `apksigner` for APK builds)
- **Node.js 22+ & `mpv`** (for Desktop development)
- **Python 3 + `uv` / Playwright** (for automated UI test suites)

### Quick Commands

```bash
# Android TV — run full Java + Playwright (960p/720p/1080p/4K) test suite & build APK
bash freedooom/tests/run.sh
bash freedooom/build.sh
# -> freedooom/build/freedooom.apk

# Install directly onto an Android TV over Wi-Fi ADB
adb connect <TV_IP>:5555
adb -s <TV_IP>:5555 install -r freedooom/build/freedooom.apk

# Android Mobile — run full Java + Playwright (phone/landscape/tablet) suite & build APK
bash freedooom-mobile/tests/run.sh
bash freedooom-mobile/build.sh
# -> freedooom-mobile/build/freedooom-mobile.apk

# Desktop (macOS, Linux & Windows) — build Java engine, run smoke test, or package installers
cd freedooom-desktop
npm ci
npm run engine
npm start
# npm run mac       # builds dist/Lagoon-Movies-arm64.dmg (macOS)
# npm run windows   # builds dist/Lagoon-Setup.exe & dist/Lagoon-Portable.exe
```

---

<p align="center">
  <sub>
    <b>(╯°□°)╯︵ ┻━┻  "my first software btw — works on my TV, ship it"</b><br/>
    Made with questionable amounts of love &amp; caffeine by <a href="https://github.com/lagoonitself"><b>Anil (@lagoonitself)</b></a>
  </sub>
</p>
