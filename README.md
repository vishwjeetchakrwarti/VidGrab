# VidGrab

**A multi-source Android video downloader with a built-in video-sniffing browser.**

Paste a link, share one from any app, or browse inside VidGrab and let it find the videos for you. Downloads run through one pipeline backed by NewPipe Extractor, yt-dlp, N_m3u8DL-RE and FFmpeg.

![Platform](https://img.shields.io/badge/platform-Android%208.0%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?logo=kotlin&logoColor=white)
![Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose&logoColor=white)
![minSdk](https://img.shields.io/badge/minSdk-26-blue)
![targetSdk](https://img.shields.io/badge/targetSdk-34-blue)
![License](https://img.shields.io/badge/license-GPL--3.0-green)

---

## Table of Contents

* [Features](#features)
* [How It Works](#how-it-works)
* [Download Engines](#download-engines)
* [Tech Stack](#tech-stack)
* [Getting Started](#getting-started)
* [Project Structure](#project-structure)
* [Permissions](#permissions)
* [Self-Update System](#self-update-system)
* [In-App Contact Us Backend](#in-app-contact-us-backend)
* [Testing](#testing)
* [Distribution](#distribution)
* [Out of Scope](#out-of-scope)
* [Licenses and Credits](#licenses-and-credits)
* [Disclaimer](#disclaimer)

---

## Features

### Three ways to start a download

| Method | What happens |
| - | - |
| **Paste** | Paste a URL on Home and tap **Fetch**. An expandable **Advanced Options** card accepts Origin, Referer, User-Agent, Cookie and custom headers. |
| **Share** | Share a link from any app. A **Quick Download** sheet opens at once. If no stream is found, it offers **Open in Internal Browser**. |
| **Browse** | Open the in-app browser. A small download icon with a count lists every video found on the page, one row per video. |

### Downloading

* **Smart router** that picks the right engine per URL and falls back automatically when one fails.
* **Stream selection** with Mix (video + audio), Video-only, Audio-only and Subtitle groups, plus options to include chapters and thumbnail.
* **Multiple audio tracks** with language/codec chips, merged into MKV with ISO 639-2 language metadata and a default-audio flag.
* **Fast multi-slice downloader** for direct streams (up to 4 parallel workers on `googlevideo.com`, up to 32 elsewhere) with crash-safe resume.
* **Parallel downloads** (1-8, default 2) and a per-download **thread count** (1-32, default 4).
* **Pause, resume, cancel and retry**, including recovery of interrupted downloads after a restart.
* **Stream-copy only.** FFmpeg remuxes with `-c copy`, so nothing is re-encoded.
* **Sidecar subtitles and thumbnails.**

### Playlists

* A playlist link opens in the app and starts analysing immediately.
* **Fetch Results** shows the union of qualities found across the playlist, with availability counts such as `22 of 23`.
* If a video lacks the chosen quality, it automatically falls back to the next lower one.
* **Choose Video** lets you tick individual videos or enter a range like `1-5,9`.

### In-app browser

* Up to **10 tabs** with a visual tab switcher and undo for closed tabs.
* **Network monitoring** detects HLS, DASH, direct files, audio and page-level video plays, with no VPN or certificate needed.
* **DRM-protected streams** are flagged.
* **Built-in ad blocker** using host lists, URL rules and cosmetic CSS, with a per-page blocked-count.
* **Desktop site** toggle, fullscreen video, and safe handling of external `intent:`, `tel:` and `mailto:` redirects.
* Pages cannot request camera, microphone, location or notifications.
* **Detected** tab keeps captured videos grouped by site host.

### SponsorBlock (YouTube)

* Cut or chapter-mark community-submitted segments: Sponsor, Unpaid/Self promotion, Interaction reminder, Intermission/Intro animation, Endcards/Credits, Preview/Recap, Filler tangent/Jokes, Non-music section, and Highlight.
* Presets: **All**, **Sponsor only**, **Recommended**, or **More options** for per-category control (`Off`, `Remove`, `Add as chapter`).
* Per-video override on the Fetch Results screen, even when the global toggle is off.
* Segment data is fetched in parallel with the download and applied locally with FFmpeg.

### In-app Contact Us

* **Split email input** (username + `@` + domain dropdown with `gmail.com`, `outlook.com`, `yahoo.com`, and `Other` custom domain input).
* **Confirmed email address** auto-generated as a read-only field with strict format validation.
* **Title**, **Message**, and optional **Attachments** (no extra input box): up to **5 files** and **15 MB combined** across `JPG, JPEG, PNG, WEBP, GIF, MP4, MOV, WEBM, MP3, WAV, M4A, AAC, OGG`.
* Client-side and server-side validation of file count, total size, extension, MIME type, and file header magic bytes, keeping entered data intact if submission fails.

### Storage and notifications

* Files are staged privately, then published to `MediaStore.Downloads` (Android 10+), the public `Download/VidGrab` folder (Android 8-9), or a folder you choose via SAF.
* Downloads appear in the system file manager on Android 8 through 16.
* Notification channels for progress, completion and updates, with Pause, Cancel, Open, Share and Retry actions.

### Appearance

* Light theme by default with a manual **Dark** toggle in Settings.
* Lavender-indigo Material 3 palette with tabular numerals for speeds, sizes and counts.

---

## How It Works

```text
Entry points
├── Home (paste URL + Advanced Options)
├── ShareReceiverActivity (ACTION_SEND -> Quick Download or Playlist)
└── In-app browser / MediaDetector (Detected tab)
        │
        ▼
Routing
├── Playlist URL (not .m3u8/.mpd) ──► PlaylistEngine (yt-dlp, N_m3u8DL-RE)
└── Single URL ─────────────────────► DownloadRouter
                                        ├── .m3u8 / .mpd ──► N_m3u8DL-RE ──(fail)──► yt-dlp
                                        ├── NewPipe site ──► NewPipe Extractor ─(fail)──► yt-dlp
                                        └── Other sites  ──► yt-dlp (up to 2 retries with backoff)
        │
        ▼
Stream selection and enqueue
└── 2x storage check -> permission check -> notification prompt -> Room upsert
        │
        ▼
DownloadForegroundService (parallel slots 1-8)
├── Stage directory
├── Video + audio fetched concurrently -> dual progress bars
├── SponsorBlock lookup in parallel
├── FFmpeg remux (stream copy, multi-audio tags, cuts, chapters)
└── StoragePublisher -> MediaStore / public Downloads / SAF
```

Transient failures (timeouts, DNS errors, HTTP 429/5xx) are retried at most twice. Permanent failures (private, geo-blocked, removed, DRM-protected) stop immediately and show the engine's own message with **Retry** and **Check for updates** actions.

---

## Download Engines

| Engine | Used for | Notes |
| - | - | - |
| **NewPipe Extractor** `v0.27.0` | YouTube, SoundCloud, Bandcamp, PeerTube, media.ccc.de | Fast extraction plus a dedicated HTTP/1.1 multi-slice downloader. Skipped when a Cookie or Authorization header is present. |
| **yt-dlp** (`youtubedl-android` `0.18.1`) | All other sites, playlists, fallback downloads | Runs with `-N` threads. Multi-audio merges to MKV. |
| **N_m3u8DL-RE** `v0.6.0-beta` | HLS (`.m3u8`) and DASH (`.mpd`) | Native `arm64-v8a` binary (`libnm3u8dlre.so`) on ARMv8 builds; pure-Kotlin HLS/DASH manifest parser and downloader automatically used on `armeabi-v7a` and `x86_64`. |
| **FFmpeg** `9.0` | Remux, mux, SponsorBlock trim and chapters | Bundled `libffmpeg.so`. Stream copy only. |

---

## Tech Stack

| Area | Technology |
| - | - |
| Language | Kotlin `1.9.24` |
| UI | Jetpack Compose (BOM `2024.06.00`), Material 3 |
| Build | Android Gradle Plugin `8.5.2`, KSP |
| Persistence | Room `2.6.1`, DataStore `1.1.1` |
| Networking | OkHttp `4.12.0`, `kotlinx-serialization-json` `1.6.3` |
| Images | Coil `2.6.0` |
| Browser | System WebView via `androidx.webkit` `1.11.0` |
| Security | Android Keystore AES-GCM (captured headers), `security-crypto` |
| Background | Foreground service (`dataSync`), WorkManager `2.9.1` |
| SDK | `minSdk 26` · `targetSdk 34` · `compileSdk 34` |
| ABIs | `universal` (`arm64-v8a` + `x86_64`), `arm64-v8a`, `x86_64`, `armeabi-v7a` |

---

## Getting Started

### Prerequisites

* Android Studio (current stable) with Android SDK 34
* JDK 17
* A device or emulator running Android 8.0 (API 26) or higher
* Windows PowerShell, to run the binary download script

### Build

1. **Clone the repository**

   ```bash
   git clone https://github.com/vishwjeetchakrwarti/VidGrab.git
   cd VidGrab
   ```

2. **Fetch the native binaries.** This downloads the N_m3u8DL-RE and FFmpeg binaries and writes `app/src/main/assets/engines.json`.

   ```powershell
   ./scripts/download_binaries.ps1
   ```

3. **Configure `local.properties`** (Android Studio sets `sdk.dir` automatically; optionally add your Contact Us Google Apps Script Web App URL & token):

   ```properties
   sdk.dir=/path/to/Android/sdk
   CONTACT_US_ENDPOINT_URL=https://script.google.com/macros/s/<DEPLOY_ID>/exec
   CONTACT_US_APP_TOKEN=<optional-shared-secret>
   ```

4. **Build and install**

   ```bash
   # Debug APK
   ./gradlew installDebug

   # Architecture-specific release builds (PowerShell on Windows uses .\gradlew.bat)
   ./gradlew assembleRelease -PtargetAbis="arm64-v8a,x86_64"   # Universal APK
   ./gradlew assembleRelease                                  # arm64-v8a & x86_64 split APKs
   ./gradlew assembleRelease -PtargetAbis="armeabi-v7a"       # armeabi-v7a APK (excludes libnm3u8dlre.so)
   ```

> **APK size:** `universal` builds bundle native Python/yt-dlp and FFmpeg libraries for both `arm64-v8a` and `x86_64` (~112 MB signed release). Single-ABI builds are ~50-62 MB.

> **Android 15:** the download service has a 6-hour limit per 24 hours. When it is reached, downloads pause and a notification explains why.

---

## Project Structure

```text
VidGrab/
├── build.gradle.kts                 # Root plugin declarations
├── settings.gradle.kts              # Repositories (Google, Maven Central, JitPack) and :app
├── backend/
│   └── contact_us_apps_script.gs    # Google Apps Script Gmail Web App backend for Contact Us
├── scripts/
│   └── download_binaries.ps1        # Fetches N_m3u8DL-RE and FFmpeg binaries, writes engines.json
└── app/
    ├── build.gradle.kts             # SDK config, ABI splits, BuildConfig fields, release signing
    ├── proguard-rules.pro           # R8 keep rules
    └── src/
        ├── main/
        │   ├── assets/              # engines.json, detect_hook.js, detect_policy.json, adblock/
        │   ├── jniLibs/             # Bundled native binaries (arm64-v8a libnm3u8dlre.so)
        │   └── java/com/videodownloader/app/
        │       ├── data/
        │       │   ├── engine/      # DownloadRouter, NewPipe, yt-dlp, N_m3u8DL-RE, FFmpeg, Playlist, SponsorBlock
        │       │   ├── browser/     # Tabs, media detector, ad blocker, header encryption
        │       │   ├── model/       # Settings, downloads, playlists, streams, SponsorBlock, ContactUs models
        │       │   ├── local/       # Room database
        │       │   ├── repository/  # Download, settings, and Contact Us validator/repository
        │       │   ├── storage/     # Staging and MediaStore / SAF publishing
        │       │   ├── notification/# Channels, notifications, action receiver
        │       │   └── update/      # EngineBootstrap, AppArchitectureHelper, UpdateManager, install receivers
        │       ├── service/         # DownloadForegroundService
        │       └── ui/              # Compose screens: home, fetchresults, quickpopup, detected,
        │                            #   downloadmanager, playlist, browser, settings (Updates, About, ContactUs),
        │                            #   theme, navigation
        └── test/                    # JVM unit tests (V5FeaturesUnitTest.kt)
```

---

## Permissions

| Permission | Why |
| - | - |
| `INTERNET`, `ACCESS_NETWORK_STATE` | Downloading, browsing, offline checks, Contact Us submission |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` | Download service |
| `POST_NOTIFICATIONS` (Android 13+) | Progress, completion and update notifications |
| `WRITE_EXTERNAL_STORAGE` (max SDK 28) | Saving to Downloads on Android 8-9 only |
| `REQUEST_INSTALL_PACKAGES` | Installing app updates |

VidGrab does **not** request `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_*` or `READ_EXTERNAL_STORAGE`.

---

## Self-Update System

**Settings → Updates** detects the installed APK build variant (`Universal (arm64-v8a + x86_64)`, `arm64-v8a`, `armeabi-v7a`, or `x86_64`) and checks components against GitHub releases:

| Component | Source | Applied |
| - | - | - |
| yt-dlp | `yt-dlp/yt-dlp` | After app restart |
| NewPipe Extractor | `TeamNewPipe/NewPipeExtractor` | After app restart |
| N_m3u8DL-RE | `nilaoda/N_m3u8DL-RE` | After restart on `arm64-v8a`; `Built-in` Kotlin engine on `armeabi-v7a` / `x86_64` |
| VidGrab | [`vishwjeetchakrwarti/VidGrab`](https://github.com/vishwjeetchakrwarti/VidGrab/releases) | Matching ABI APK downloaded, verified, and installed via Android `PackageInstaller` |

* Checks run only when you tap **Check** or open the screen after 12 hours. There are no background checks or automatic downloads.
* Downloads resume with HTTP Range and are verified by SHA-256 (`digest` / `SHA256SUMS.txt`).
* App updates verify package name, `versionCode`, packaged ABI compatibility, and signing certificate before installing.
* Engine updates are staged, smoke-tested on the next launch, and **automatically rolled back** if the test fails.

> Keep one release signing key permanently. A changed key makes every in-app update fail.

---

## In-App Contact Us Backend

1. Open [script.google.com](https://script.google.com) under your receiving Gmail account and paste [`backend/contact_us_apps_script.gs`](backend/contact_us_apps_script.gs).
2. In **Project Settings → Script properties**, add `RECIPIENT_EMAIL` (your receiving Gmail address) and optionally `CONTACT_US_APP_TOKEN` (shared secret).
3. Deploy as **Web app** (**Execute as: Me**, **Who has access: Anyone**).
4. Add `CONTACT_US_ENDPOINT_URL` and `CONTACT_US_APP_TOKEN` to your local gitignored `local.properties` before building release APKs.

---

## Testing

Run the JVM unit tests:

```bash
./gradlew testDebugUnitTest
```

`V5FeaturesUnitTest` covers playlist union and fallback quality matching, range parsing (`1-5,9`), playlist vs. manifest URL classification, default audio selection, MKV enforcement for multi-audio, dual-stream progress, parallel-download bounds, SponsorBlock presets and intervals, N_m3u8DL-RE progress-line parsing, Contact Us email/attachment/magic-byte validation & HTTP submission, and ABI update asset selection.

---

## Distribution

Download pre-built signed APKs from [**GitHub Releases**](https://github.com/vishwjeetchakrwarti/VidGrab/releases):

* `vidgrab-universal-release-signed.apk` (`arm64-v8a` + `x86_64`)
* `vidgrab-arm64-v8a-release-signed.apk` (`arm64-v8a`)
* `vidgrab-x86_64-release-signed.apk` (`x86_64`)
* `vidgrab-armeabi-v7a-release-signed.apk` (`armeabi-v7a`, built-in Kotlin HLS/DASH without native N_m3u8DL-RE binary)
* `SHA256SUMS.txt` (SHA-256 verification checksums)

---

## Out of Scope

* Clipboard auto-detection
* Scheduled or Wi-Fi-only downloads
* Background update checks and silent app updates
* SponsorBlock for sites other than YouTube
* Subtitle embedding (sidecar only)
* Detecting videos in other apps (detection works only inside the in-app browser)
* Bookmarks, history, private mode and per-site ad-blocker exceptions

---

## Licenses and Credits

Bundling GPL-3.0 components means VidGrab should be distributed under GPL-3.0-compatible terms, with source available.

| Component | License |
| - | - |
| [youtubedl-android](https://github.com/yausername/youtubedl-android) | GPL-3.0 |
| [NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor) | GPL-3.0 |
| [yt-dlp](https://github.com/yt-dlp/yt-dlp) | Unlicense |
| [N_m3u8DL-RE](https://github.com/nilaoda/N_m3u8DL-RE) | MIT |
| [FFmpeg](https://ffmpeg.org) (minimal build) | LGPL-3.0 |
| [androidx.webkit](https://developer.android.com/jetpack/androidx/releases/webkit) | Apache-2.0 |

* Ad filter lists are built from **EasyList** and **EasyPrivacy**. Check their current licenses and keep their notices.
* SponsorBlock segment data from [sponsor.ajay.app](https://sponsor.ajay.app) is licensed under **CC BY-NC-SA 4.0** (attribution required, non-commercial). Review the terms before any paid distribution.

This is not legal advice.

---

## Disclaimer

VidGrab is intended for downloading content you own or have permission to save. You are responsible for complying with the terms of service of the sites you use and the copyright laws that apply to you.

---

**Author:** Vishwjeet Chakrwarti
