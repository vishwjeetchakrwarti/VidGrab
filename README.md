# Video Downloader — Android Studio Project

Kotlin + Jetpack Compose (Material 3) implementation of the multi-source Android
video downloader spec (yt-dlp + N_m3u8DL-RE, background-fetching VPN sniffer,
share-intent quick download, background download manager).

## Opening the project

1. Android Studio (Koala/2024.1+ recommended, for AGP 8.5.x / Kotlin 1.9.24).
2. **File → Open** → select this `VideoDownloader/` folder.
3. Let Gradle sync. The wrapper jar (`gradle/wrapper/gradle-wrapper.jar`) isn't
   included — this sandbox has no network access to Gradle's distribution
   server to fetch it. Android Studio will prompt to regenerate it on first
   open ("Gradle wrapper not found" → **OK** / **Migrate**), or run
   `gradle wrapper --gradle-version 8.7` once if you have a local Gradle install.
4. Sync will pull dependencies from Google's Maven, Maven Central, and
   JitPack (for `youtubedl-android`) — all declared in `settings.gradle.kts`.

## What's fully implemented

- Project scaffold, manifest, permissions, notification channels (§5, §6)
- Data models, `DownloadRouter` routing table (§2.1)
- `YtDlpEngine` (extraction + download via `youtubedl-android`)
- Room-backed download queue (survives process death, §7) + DataStore settings
- All 6 screens: Home, Advanced Options, Fetch Results (§4.3 selection rules),
  Quick Download popup (§4.4), Download Manager (§4.6), Settings +
  Apps-to-Monitor (§4.7)
- Light-default / manual-dark theme toggle (no system-theme following)
- Notification flows: download progress, video-detected with tap-to-cycle
  quality chip, completion

## What's structurally stubbed (needs on-device work)

These are wired with the right shape (classes, call sites, TODOs) but need
real-device iteration to finish — see the doc comments at each site:

- **`SniffVpnService` / `LocalProxyServer`** (§3.1): TUN packet loop, TCP
  reassembly, and TLS termination against the locally-generated CA. This is
  the single most device-and-traffic-dependent part of the spec; get the VPN
  interface + a "does traffic even flow" version working first, then layer in
  inspection.
- **`CertificateManager`**: CA keypair/cert generation (needs a lib like
  Bouncy Castle — plain JCA doesn't cover CA-cert basic constraints).
- **`N3u8DlEngine`**: vendor the actual N_m3u8DL-RE binary under
  `app/src/main/jniLibs/<abi>/libnm3u8dlre.so` and confirm its current CLI
  flags / stdout progress format against the version you pin.
- **`FfmpegRemuxer`**: confirm whether `youtubedl-android`'s bundled
  `:ffmpeg` module's API covers a plain `-c copy` remux before wiring the
  call site (already flagged as a build-time check in the spec).
- **`DownloadForegroundService.processQueue()`**: the retry/backoff loop is
  left high-level pending real network-drop testing.
- **`DownloadRepository`**: `StreamSelection`/`RequestHeaders` need
  `@Serializable` annotations added before the JSON persistence round-trips;
  currently placeholder JSON.
- Storage-location folder picker (SAF `OpenDocumentTree`) — needs an
  `ActivityResultLauncher` wired from `MainActivity` into `SettingsScreen`.
- Launcher icon is placeholder art (blue rounded square + down-arrow glyph).

## Dependency versions

Pinned versions in `app/build.gradle.kts` (AGP 8.5.2, Compose BOM 2024.06.00,
`youtubedl-android` 0.17.3, Room 2.6.1) were current as of this project's
generation — bump them in Android Studio's version catalogs / suggested
upgrades before shipping, since these libraries move fast.
