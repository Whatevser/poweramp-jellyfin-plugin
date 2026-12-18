# Powerfin — Jellyfin to Poweramp Bridge

Powerfin connects your **Jellyfin 12.x** music library directly to **Poweramp** on **Android 12+** (`minSdk 31`) with local-like metadata, album art, lyrics, seekbar waveforms, and a persistent **forever cache** that keeps every played track on disk.

## Key Capabilities

- **Works WITH and WITHOUT the Jellyfin plugin:**
  - **Enhanced Mode (Plugin Installed):** Auto-detected via `GET /Powerfin/ping`. Enables sub-second delta sync, precomputed 100-bar Poweramp seekbar waveforms, guaranteed HTTP `206 Partial Content` byte-range serving, optional server-cached Opus/AAC/MP3 transcodes with intact tags, and direct scrobble writeback.
  - **Standard Mode (No Plugin):** Falls back seamlessly to standard Jellyfin 10.11 / 12.x REST APIs (`/Users/{id}/Items`, `/Items/{id}/Download`, `/Audio/{id}/Lyrics`, `/Users/{id}/PlayedItems/{id}`).
- **Forever Cache & Anti-Kill Architecture:**
  - Stores cached tracks under persistent app storage (`getExternalFilesDir("audio_cache")`) so Android's cache cleaner never wipes them.
  - Serves cached tracks to Poweramp via a direct kernel `ParcelFileDescriptor`—completely immune to Android Doze, cgroup app freezer, or OEM background killers.
  - Isolates `PowerfinDocumentsProvider` in a tiny `:provider` process and supports both **Progressive Burst-Cache (1x data)** and **Direct Stream + Background Cache** strategies, plus automatic next-track pre-caching on `TRACK_CHANGED`.

## Building with GitHub Actions

1. Push this repository to GitHub.
2. Open the **Actions** tab — **Build Powerfin (Jellyfin Plugin + Android APK)** runs automatically on every push and builds:
   - `jellyfin-plugin-powerfin` (`Jellyfin.Plugin.Powerfin_*.zip`)
   - `powerfin-android-debug-apk` (ready to sideload directly onto any Android 12+ phone)
   - `powerfin-android-release-apk` (signed if you configure `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` secrets)
3. Tag a release (`git tag v1.0.0 && git push --tags`) to publish all artifacts and automatically update `manifest.json`.

## Setup

### 1. Optional: Install the Jellyfin 12.x Plugin
- In Jellyfin **Dashboard → Plugins → Repositories → Add**, add your raw GitHub `manifest.json` URL:
  `https://raw.githubusercontent.com/<USER>/<REPO>/main/manifest.json`
- Install **Powerfin Bridge**, restart Jellyfin, and optionally run **Scheduled Tasks → Powerfin: Precompute Audio Waveforms**.

### 2. Install & Connect on Android 12+
1. Sideload the APK built by GitHub Actions.
2. Open **Powerfin**, sign in with your Jellyfin URL + credentials (auto-detects Enhanced vs Standard mode), and tap **Disable Battery Limit** to whitelist Powerfin from Doze/OEM killers.
3. Open **Poweramp → Settings → Library → Music Folders → Add folder or storage → Powerfin** and select your library folders (`Artists`, `Albums`, `Cached Offline`, or `Favorites`).
