# Powerfin v1.1 — Jellyfin to Poweramp Bridge

Powerfin connects your **Jellyfin 12.x** music library directly to **Poweramp** on **Android 12+** (`minSdk 31`) via Android's Storage Access Framework (`DocumentsProvider`) and the official Poweramp Track Provider API.

## Key Features

- **Works standalone (Standard API) or enhanced with the optional Jellyfin 12.x plugin:**
  - **Standard Jellyfin API Mode (No Plugin Required):** Full library sync, original-quality downloads with HTTP byte-range seeking, embedded & `.lrc` lyrics (`/Audio/{id}/Lyrics`), scrobbling (`/Users/{id}/PlayedItems`), album artwork, and one-tap **Rescan Jellyfin** with live scan progress.
  - **Enhanced Plugin Mode (Optional Jellyfin 12.x Plugin):** Auto-detected via `GET /Powerfin/ping`. Adds **sub-second incremental delta sync** (`GET /Powerfin/sync`) and **live-streamed, server-cached Opus / AAC / MP3 transcoding** (`GET /Powerfin/audio/{id}`): cold tracks begin streaming audio chunks immediately (`~40–100 ms` TTFB, `X-Accel-Buffering: no` for reverse proxies) while caching once on disk (with lossless `+faststart` remuxing for AAC) so replays and seeks get instant HTTP `206 Partial Content` byte ranges. Plugin-only features (such as transcoded codecs) are automatically disabled in the app when the plugin is not installed or active, with live diagnostics and debug info if anything is misconfigured.
- **Clean Canonical Library Structure (Zero Duplicates & Intact Poweramp Stats):**
  - Exposes a single canonical `Library/<Album — Artist>/<FileName>` tree grouped strictly 1:1 by `album_id` (eliminating multi-artist/featured album duplicates).
  - Track metadata (`documentId`, `displayName`, `title`, `lastModified`, `size`, `url`) never mutates when a song is cached or evicted — preserving Poweramp's **Recently Played**, **Recently Added**, play counts, ratings, and your Poweramp playlists.
  - Exposes `Cached Offline.m3u8` (ordered by most recently cached/played) and `Favorites.m3u8` using encoded track document IDs (`track%3A<id>`) so entries resolve natively with full metadata, cover art, and offline playback.
- **Offline Audio & Album Art Caching:**
  - Stores cached tracks and lightweight deduplicated album covers in persistent app storage (`getExternalFilesDir`) so Android's cache cleaner never wipes them.
  - Flexible retention policies: **Forever (Unlimited)**, **Size Limit (1–32,000 MB)**, or **Last N Played Tracks**, with confirmation previews before any change evicts existing cached songs.
  - Live progress bars for full-library Wi-Fi caching and album-art prefetching, configurable lookahead pre-caching (`Off` / `1` / `2` / `3` / `5` next tracks), and a built-in **Cached Tracks** browser (Most Recent / Largest / A–Z) showing exact cached codec & transcode source per track.
  - Unified proxy-safe **Live Stream + Cache** architecture via an internal `127.0.0.1` loopback bridge: supports Forward & Reverse Proxies, live-streams cold transcodes immediately, caches in 1× bandwidth, and serves cached songs 100% offline with exact HTTP `206` seeking.
- **Networking, Proxies & Backup:**
  - Structured Server URL form (`https://` / `http://`, host auto-parse, port defaulting to `8096`).
  - Optional **Forward Proxy** (HTTP or HTTPS proxy endpoint with optional HTTP Basic credentials) and **Reverse Proxy** (base path, Basic Auth using `X-Emby-Authorization`, and custom headers).
  - Schema-enforced **Settings JSON Export & Import** (with optional exclusion of passwords/tokens).
- **Compact Split ARM APKs:**
  - R8 minified and resource-shrunk release builds split into `powerfin-android-arm64-v8a.apk` (~2.4 MB) and `powerfin-android-armeabi-v7a.apk` (~2.4 MB).

## Releases & CI

Every GitHub Release bundles the latest signed split ARM APKs (`arm64-v8a` & `armeabi-v7a`) together with the latest Jellyfin 12.x plugin ZIP:

- **Android workflow** (`.github/workflows/build-android.yml`): runs unit tests (including `SettingsSchemaTest` and Poweramp provider/API tests), builds & verifies signed split release APKs when `android-app/**` changes, and carries over the latest Jellyfin plugin ZIP.
- **Jellyfin plugin workflow** (`.github/workflows/build-jellyfin-plugin.yml`): builds `.NET 10` `Jellyfin.Plugin.Powerfin_*.zip` when `jellyfin-plugin/**` changes, carries over the latest signed split ARM APKs, and updates `manifest.json`.

## Setup

### 1. Optional: Install the Jellyfin 12.x Plugin
1. In Jellyfin **Dashboard → Plugins → Repositories → Add**, add:
   ```text
   https://raw.githubusercontent.com/Whatevser/poweramp-jellyfin-plugin/main/manifest.json
   ```
2. Install **Powerfin Bridge** from the Catalog and restart Jellyfin.
3. *(Optional)* Configure transcode codec/bitrate and server cache cap under **Dashboard → Plugins → Powerfin Bridge**.

### 2. Install & Connect on Android 12+
1. Download the APK matching your device from [GitHub Releases](../../releases/latest):
   - **`powerfin-android-arm64-v8a.apk`** — modern 64-bit ARM Android phones (most devices)
   - **`powerfin-android-armeabi-v7a.apk`** — legacy 32-bit ARM Android devices
2. Open **Powerfin**, sign in to your Jellyfin server (Enhanced vs Standard mode is detected automatically), and tap **Disable Battery Limit** to protect background caching from Doze/OEM kills.
3. Open **Poweramp → Settings → Library → Music Folders → Add folder or storage → Powerfin** and select the **Powerfin** root (so `Library/` and `Cached Offline.m3u8` / `Favorites.m3u8` are indexed together).
