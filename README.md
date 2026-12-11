# VidGrab

**A multi-source Android video downloader with a built-in video-sniffing browser.**

Paste a link, share one from any app, or browse inside VidGrab and let it find the videos for you. Downloads run through one pipeline backed by NewPipe Extractor, yt-dlp, N\_m3u8DL-RE and FFmpeg.

!\[Platform](https://img.shields.io/badge/platform-Android%208.0%2B-3DDC84?logo=android\&logoColor=white)
!\[Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-7F52FF?logo=kotlin\&logoColor=white)
!\[Jetpack Compose](https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?logo=jetpackcompose\&logoColor=white)
!\[minSdk](https://img.shields.io/badge/minSdk-26-blue)
!\[targetSdk](https://img.shields.io/badge/targetSdk-34-blue)
!\[License](https://img.shields.io/badge/license-GPL--3.0-green)

\---

## Table of Contents

* [Features](#features)
* [How It Works](#how-it-works)
* [Download Engines](#download-engines)
* [Tech Stack](#tech-stack)
* [Getting Started](#getting-started)
* [Project Structure](#project-structure)
* [Permissions](#permissions)
* [Self-Update System](#self-update-system)
* [Testing](#testing)
* [Documentation](#documentation)
* [Distribution](#distribution)
* [Out of Scope](#out-of-scope)
* [Licenses and Credits](#licenses-and-credits)
* [Disclaimer](#disclaimer)

\---

## Features

### Three ways to start a download

|Method|What happens|
|-|-|
|**Paste**|Paste a URL on Home and tap **Fetch**. An expandable **Advanced Options** card accepts Origin, Referer, User-Agent, Cookie and custom headers.|
|**Share**|Share a link from any app. A **Quick Download** sheet opens at once. If no stream is found, it offers **Open in Internal Browser**.|
|**Browse**|Open the in-app browser. A small download icon with a count lists every video found on the page, one row per video.|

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

### Storage and notifications

* Files are staged privately, then published to `MediaStore.Downloads` (Android 10+), the public `Download/VidGrab` folder (Android 8-9), or a folder you choose via SAF.
* Downloads appear in the system file manager on Android 8 through 16.
* Notification channels for progress, completion and updates, with Pause, Cancel, Open, Share and Retry actions.

### Appearance

* Light theme by default with a manual **Dark** toggle in Settings.
* Lavender-indigo Material 3 palette with tabular numerals for speeds, sizes and counts.

\---

## How It Works

```text
Entry points
├── Home (paste URL + Advanced Options)
├── ShareReceiverActivity (ACTION\_SEND -> Quick Download or Playlist)
└── In-app browser / MediaDetector (Detected tab)
        │
        ▼
Routing
├── Playlist URL (not .m3u8/.mpd) ──► PlaylistEngine (yt-dlp, N\_m3u8DL-RE)
└── Single URL ─────────────────────► DownloadRouter
                                        ├── .m3u8 / .mpd ──► N\_m3u8DL-RE ──(fail)──► yt-dlp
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

\---

## Download Engines

|Engine|Used for|Notes|
|-|-|-|
|**NewPipe Extractor** `v0.27.0`|YouTube, SoundCloud, Bandcamp, PeerTube, media.ccc.de|Fast extraction plus a dedicated HTTP/1.1 multi-slice downloader. Skipped when a Cookie or Authorization header is present.|
|**yt-dlp** (`youtubedl-android` `0.18.1`)|All other sites, playlists, fallback downloads|Runs with `-N` threads. Multi-audio merges to MKV.|
|**N\_m3u8DL-RE** `v0.6.0-beta`|HLS (`.m3u8`) and DASH (`.mpd`)|Bundled Android arm64 binary with a pure-Kotlin manifest parser and downloader fallback.|
|**FFmpeg** `9.0`|Remux, mux, SponsorBlock trim and chapters|Bundled `libffmpeg.so`. Stream copy only.|

\---

## Tech Stack

|Area|Technology|
|-|-|
|Language|Kotlin `1.9.24`|
|UI|Jetpack Compose (BOM `2024.06.00`), Material 3|
|Build|Android Gradle Plugin `8.5.2`, KSP|
|Persistence|Room `2.6.1`, DataStore `1.1.1`|
|Networking|OkHttp `4.12.0`|
|Images|Coil `2.6.0`|
|Browser|System WebView via `androidx.webkit` `1.11.0`|
|Security|Android Keystore AES-GCM (captured headers), `security-crypto`|
|Background|Foreground service (`dataSync`), WorkManager `2.9.1`|
|SDK|`minSdk 26` · `targetSdk 34` · `compileSdk 34`|
|ABIs|`arm64-v8a`, `x86\_64`|

\---

## Getting Started

### Prerequisites

* Android Studio (current stable) with Android SDK 34
* JDK 17
* A device or emulator running Android 8.0 (API 26) or higher
* Windows PowerShell, to run the binary download script

### Build

1. **Clone the repository**

```bash
   git clone https://github.com/<your-username>/vidgrab.git
   cd vidgrab
   ```

2. **Fetch the native binaries.** This downloads the N\_m3u8DL-RE and FFmpeg arm64 binaries into `app/src/main/jniLibs/arm64-v8a/` and writes `app/src/main/assets/engines.json`.

```powershell
   ./scripts/download\_binaries.ps1
   ```

3. **Point Gradle at your SDK.** Android Studio creates `local.properties` automatically. Otherwise add:

```properties
   sdk.dir=/path/to/Android/sdk
   ```

4. **Build and install a debug APK**

```bash
   ./gradlew installDebug
   ```

   On Windows, use `gradlew.bat installDebug`.

> \*\*APK size:\*\* universal debug builds are around 150 MB because they include native Python and FFmpeg libraries for both ABIs. Use per-ABI splits or an arm64-only build to shrink release APKs substantially.

> \*\*Android 15:\*\* the download service has a 6-hour limit per 24 hours. When it is reached, downloads pause and a notification explains why.

\---

## Project Structure

```text
VideoDownloader/
├── build.gradle.kts            # Root plugin declarations
├── settings.gradle.kts         # Repositories (Google, Maven Central, JitPack) and :app
├── scripts/
│   └── download\_binaries.ps1   # Fetches N\_m3u8DL-RE and FFmpeg binaries, writes engines.json
└── app/
    └── src/
        ├── main/
        │   ├── assets/         # engines.json, detect\_hook.js, detect\_policy.json, adblock/
        │   ├── jniLibs/        # Bundled native binaries
        │   └── java/com/videodownloader/app/
        │       ├── data/
        │       │   ├── engine/         # DownloadRouter, NewPipe, yt-dlp, N\_m3u8DL-RE, FFmpeg, Playlist, SponsorBlock
        │       │   ├── browser/        # Tabs, media detector, ad blocker, header encryption
        │       │   ├── model/          # Settings, downloads, playlists, streams, SponsorBlock models
        │       │   ├── local/          # Room database
        │       │   ├── repository/     # Download and settings repositories
        │       │   ├── storage/        # Staging and MediaStore / SAF publishing
        │       │   ├── notification/   # Channels, notifications, action receiver
        │       │   └── update/         # Bootstrap, UpdateManager, install receivers
        │       ├── service/            # DownloadForegroundService
        │       └── ui/                 # Compose screens: home, fetchresults, quickpopup, detected,
        │                               #   downloadmanager, playlist, browser, settings, theme, navigation
        └── test/                       # JVM unit tests
```

See [`PROJECT\_STRUCTURE.md`](PROJECT_STRUCTURE.md) for the complete file-by-file reference.

\---

## Permissions

|Permission|Why|
|-|-|
|`INTERNET`, `ACCESS\_NETWORK\_STATE`|Downloading, browsing, offline checks|
|`FOREGROUND\_SERVICE`, `FOREGROUND\_SERVICE\_DATA\_SYNC`|Download service|
|`POST\_NOTIFICATIONS` (Android 13+)|Progress, completion and update notifications|
|`WRITE\_EXTERNAL\_STORAGE` (max SDK 28)|Saving to Downloads on Android 8-9 only|
|`REQUEST\_INSTALL\_PACKAGES`|Installing app updates|

VidGrab does **not** request `MANAGE\_EXTERNAL\_STORAGE`, `READ\_MEDIA\_\*` or `READ\_EXTERNAL\_STORAGE`. The browser, tabs, ad blocker, playlists and SponsorBlock add no further permissions.

\---

## Self-Update System

**Settings → Updates** checks four components against their GitHub releases:

|Component|Source|Applied|
|-|-|-|
|yt-dlp|`yt-dlp/yt-dlp`|After app restart|
|NewPipe Extractor|`TeamNewPipe/NewPipeExtractor`|After app restart|
|N\_m3u8DL-RE|`nilaoda/N\_m3u8DL-RE`|After app restart|
|VidGrab|`vidgrab-app/vidgrab`|After you confirm the Android installer|

* Checks run only when you tap **Check for updates** or open the screen after 12 hours. There are no background checks or automatic downloads.
* Downloads resume with HTTP Range and are verified by SHA-256.
* App updates also verify the package name, `versionCode` and signing certificate before installing.
* Engine updates are staged, smoke-tested on the next launch, and **automatically rolled back** if the test fails.

> Keep one release signing key permanently. A changed key makes every in-app update fail.

\---

## Testing

Run the JVM unit tests:

```bash
./gradlew test
```

`V5FeaturesUnitTest` covers playlist union and fallback quality matching, range parsing (`1-5,9`), playlist vs. manifest URL classification, default audio selection, MKV enforcement for multi-audio, dual-stream progress, parallel-download bounds, SponsorBlock presets and intervals, and N\_m3u8DL-RE progress-line parsing.

Device-dependent behaviour such as the N\_m3u8DL-RE exec probe should be tested on at least one Android 13, 14 and 15 device.

\---

## Documentation

|Document|Contents|
|-|-|
|[Engine and App Specification](android-video-downloader-spec.md)|Router rules, engines, browser detection, screens, edge cases, update system|
|[Design and UI Copy Specification](Video_Downloader_Android_App_Design_Spec.md)|Visual system, components, exact UI copy|
|[Project Structure](PROJECT_STRUCTURE.md)|Folder tree, architecture flow, file-by-file reference|

\---

## Distribution

Google Play policy generally prohibits apps that facilitate downloading from platforms like YouTube. Distribute via **GitHub Releases**, direct APK, or F-Droid. Publish a `SHA256SUMS` file (or rely on the GitHub `digest` field) with every release asset.

\---

## Out of Scope

* Clipboard auto-detection
* Scheduled or Wi-Fi-only downloads
* Background update checks and silent app updates
* SponsorBlock for sites other than YouTube
* Subtitle embedding (sidecar only)
* Detecting videos in other apps (detection works only inside the in-app browser)
* Bookmarks, history, private mode and per-site ad-blocker exceptions

\---

## Licenses and Credits

Bundling GPL-3.0 components means VidGrab should be distributed under GPL-3.0-compatible terms, with source available.

|Component|License|
|-|-|
|[youtubedl-android](https://github.com/yausername/youtubedl-android)|GPL-3.0|
|[NewPipe Extractor](https://github.com/TeamNewPipe/NewPipeExtractor)|GPL-3.0|
|[yt-dlp](https://github.com/yt-dlp/yt-dlp)|Unlicense|
|[N\_m3u8DL-RE](https://github.com/nilaoda/N_m3u8DL-RE)|MIT|
|[FFmpeg](https://ffmpeg.org) (minimal build)|LGPL-3.0|
|[androidx.webkit](https://developer.android.com/jetpack/androidx/releases/webkit)|Apache-2.0|

* Ad filter lists are built from **EasyList** and **EasyPrivacy**. Check their current licenses and keep their notices.
* SponsorBlock segment data from [sponsor.ajay.app](https://sponsor.ajay.app) is licensed under **CC BY-NC-SA 4.0** (attribution required, non-commercial). Review the terms before any paid distribution.

This is not legal advice.

\---

## Disclaimer

VidGrab is intended for downloading content you own or have permission to save. You are responsible for complying with the terms of service of the sites you use and the copyright laws that apply to you.

\---

**Author:** Vishwjeet Chakrwarti

