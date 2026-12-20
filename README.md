# SnapVault

**FB / TikTok / YouTube video downloader for Android** — paste a link, pick a
quality, and save the video straight to your gallery. Built with Kotlin +
Jetpack Compose. Downloads are extracted on-device (no third-party server):

- **YouTube** — InnerTube player API. Includes single-file 360p and HD
  (up to 1080p) split video+audio streams that are merged on-device.
- **Facebook** — public embed endpoint (HD / SD direct MP4).
- **TikTok** — page data extraction with the site's proof-of-work check solved
  client-side. No-watermark qualities from the page's bitrate list.

Owner: **SEEKER OF TRUTH**

## Download APK

**Latest release:** https://github.com/wegalad-netizen/snapvault/releases/latest/download/SnapVault-v6.0.2.apk

The same APK file is also in this repo as [`SnapVault.apk`](SnapVault.apk) in the file list above, and every build is published on the [Releases page](../../releases).

## Features

- Paste link (or use **Share** from the YouTube/TikTok/Facebook app)
- Quality / format picker — video, HD video+audio, and audio-only options, with an **Include sound** toggle for silent video-only downloads (TikTok HEVC split streams are auto-merged with their sound track)
- Download history stored locally on the phone (no account needed)
- Background downloads with queue, pause/resume (survives restarts), retry, speed/ETA, and optional Wi-Fi-only mode
- Batch downloads: paste many links at once or import a YouTube playlist; clipboard link auto-detect
- Library tab: search, sort, storage totals, duplicate badges, rename, play/share/delete
- Optional cookie import + browser (WebView) fallback for login-walled TikTok/Facebook links
- Settings stats: anonymous unique-install user count (first launch only, no personal data), GitHub download total, and your own download count
- Simple in-app video player (standard media controls); practice tools live in the editor: A-B line looping, speed/pitch rehearsal, timestamp bookmarks, tap-a-subtitle-line seeking, and record-your-take with A/B comparison
- Extract audio (M4A/WAV) and trim/export clips from Library; organize files into projects with notes and favorites
- Practice extras: tap-to-seek waveform with visible loop region, saved voice presets (speed/pitch), audio-only mode, loop-this-line from subtitles, favorite takes with WAV export
- **Voice-over studio:** record takes synced to the video position and export a mixed voice-over WAV (`Mix VO` on any take); **basic voice remover** (center-channel cancellation) exports a voice-reduced WAV from Library
- **CapCut-style editor** (`Edit video` in Library): CapCut-like layout (preview on top, timeline with filmstrip + draggable trim handles + waveform/playhead + voice/music tracks, bottom tool tabs: Edit / Audio / Voice / Music / Speed), **split clips at the playhead into segments** (select/delete/undo, per-clip speed, boundaries on the timeline), record voice-over onto the video at the playhead, add background music from your Library, balance original vs. voice volume, rotate, custom filter sliders, fade transitions, undo/redo, custom burned-in text with position/color/size, format crop (9:16/1:1/16:9), multi-take mixing, style presets, and export an edited MP4 — with parallel chunked downloads for large files and nightly live extractor smoke tests
- Simple **in-app audio player** for downloaded audio files (seek bar + ±10s skips)
- **WhatsApp Status downloader** (Status tab): scan WhatsApp Status folders, view them in a WhatsApp-style full-screen story viewer (segmented progress bars, tap left/right to move, auto-advance, swipe-down to close, save/share in-viewer), save individual or all new ones into Movies/Pictures/SnapVault (Android “All files access” permission)
- Freeze-frame export (save current frame as JPG from the editor); slimmed release APK via R8 shrinking; faster parallel stats/update checks
- Editor **burn-in subtitles + filter presets** via GPU rendering (soft-subtitle fallback), segment splitting with per-clip speed, rotate, custom burned-in text overlays (position/color/size), format crop (9:16/1:1/16:9), and multi-segment export; **teleprompter** in the editor’s Voice tab; settings **backup/restore**; parser regression tests in CI; F-Droid flavor (updater disabled) alongside the GitHub build
- iOS: editor (trim/voice/music/volume export via compositions), player A-B loop + speed + bookmarks + teleprompter script, iOS 15+ deployment target (iPhone 6s and newer)
- **Auto-save WhatsApp statuses** hourly in the background (Status tab toggle, WorkManager); **Quick Settings tile + home widget** for one-tap clipboard downloads; editor exports can embed downloaded subtitles as a soft MP4 track
- Security: cookies **and the persisted download queue** (signed URLs) encrypted at rest (Android Keystore AES-GCM), signed URLs redacted from error/crash logs, clipboard cleared after tile/widget downloads, HTTPS-only network policy, hardened WebView fallback — no app lock/PIN by design
- Editor upgrades: custom filter sliders (brightness/contrast/saturation/warmth), fade transitions between split clips, undo/redo, exact GL presentation timestamps; Settings **Diagnostics** card copies the latest crash/download-error log in one tap; zip backups now include recorded take audio; nightly live extractor smoke tests in CI; iOS background downloads + teleprompter auto-scroll
- iOS downloads now use a **background URLSession** (finish with the app closed, relaunch-safe); nightly live extractor smoke tests in CI; zip backups include recorded take audio; teleprompter font-size/follow-playback controls
- Download progress with notifications, saved to `Movies/SnapVault`
- **In-app auto-updater** — checks GitHub Releases on launch, downloads the
  new APK, and installs it from inside the app (Settings → Check for updates
  to check manually)

## Download the APK

Grab the latest signed build from the
[Releases](../../releases) page, or from the _Build APK_ workflow artifacts.

## Auto-updates & releases

Releases are signed with a stable keystore stored in GitHub Actions secrets
(`KEYSTORE_BASE64`, `KEY_ALIAS`, `KEY_STORE_PASSWORD`, `KEY_PASSWORD`), so
users can update in place. To publish an update:

1. Bump `versionCode` / `versionName` in `app/build.gradle.kts`
2. Push a tag like `v1.0.1` — the Release workflow builds, signs, and
   publishes the APK asset
3. The app's updater compares the tag against the installed version

## Build locally

Requires JDK 17 and the Android SDK (platform 34).

```bash
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

> First clone on a machine without Gradle: the wrapper is generated by CI
> (`gradle wrapper --gradle-version 8.9`). If you have Gradle 8.9 installed,
> run that once and commit the generated `gradle/wrapper/` files.

## Notes & disclaimer

Extraction depends on each platform's public web endpoints and can change
without notice; per-network blocks (e.g. TikTok IP blocks) may require a
different network. Only download content you have the right to save.
