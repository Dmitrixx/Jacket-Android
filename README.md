# Lampa for Android

A personal Android and Android TV shell for an upstream-based, Russian-only Lampa client and the full Lampac NextGen server.

## Included

- Upstream Lampa source pinned in third_party/lampa-source, trimmed to the Russian locale and without CUB friends/profiles, friend feeds, or the discovery feed.
- Complete Lampac NextGen source pinned in third_party/lampac-source.
- Complete upstream Lampa playback and player settings. The `Android` option uses the native Android player bridge and playlist-aware external-player integrations; the `Встроенный` option keeps playback in Lampa's original HTML5 player.
- Official full Lampac release archive, checksum-verified and extracted without filtering module files.
- App-private ARM64/ARMv7 Debian Forky-slim PRoot runtime with a matching .NET 10 build, Chromium/Google Chrome, FFmpeg, GStreamer and the dependencies used by the upstream Lampac image.
- Installer removes the OCI download-layer cache after Debian is installed and omits unused development-header packages; all Lampac modules and runtime dependencies are retained.
- User-started local server on 127.0.0.1:9118.
- Loopback-only external-media compatibility proxy for Lampac online VOD (`/proxy/`, `/proxy-dash/`) and TorrServer/GStreamer (`/ts/stream`, `/ts/gst`): external players can probe media with HEAD, seek with HTTP Range requests, and receive the original Content-Length/chunked streaming framing.
- In-app Lampac module manager discovers the installed server manifests and applies module choices through `BaseModule.SkipModules` without reinstalling Lampac.
- Applies an idempotent compatibility patch to the dynamic Aladin module before Lampac starts, preventing oversized `/proxy/` URLs while preserving the existing server installation and provider configuration.
- Keeps checked online balancers available for manual retry in Lampa's source selector and records safe HTTP diagnostics when VLC/MX requests a proxied media URL.

## In-app updates

- Open Lampa's standard `Настройки` screen and select the `Lampac` section; no separate floating Lampac button is shown.
- Lampa web assets and Lampac server releases are checked and updated independently; neither requires a new APK for ordinary upstream changes.
- Lampa bundles are downloaded only from this repository's release assets and verified against a SHA-256 manifest before activation.
- Lampac is updated only from a newer stable upstream release with an official SHA-256 asset digest; the app stages the archive, preserves user configuration/data, then restarts the server.
- The previous Lampac release is kept until the new server passes startup; failed startup triggers rollback. The Android shell/native bridge still needs a separately signed APK update.

## First start

1. Install the signed APK over the existing app. Do not uninstall it or clear app data.
2. Open Lampa's standard `Настройки` screen, select `Lampac`, then choose `Открыть управление Lampac`.
3. Select Install full Lampac. The first installation downloads the full upstream server archive (about 480 MB), the matching .NET Runtime and native dependencies. Several gigabytes of internal storage are required. ARM32 Android uses Debian Chromium instead of Google Chrome.
4. Keep the foreground service notification active while the server installs and starts.

The server data, providers and init.conf are stored in the app-private directory and survive APK upgrades.

The WebView uses the same `lampa_client` platform marker as the official Lampa Android client, plus a private `Lampa-Android/1` marker for this wrapper's native bridge. This enables Lampa's original Android player settings for online video, IPTV and torrents. Browser and Media Station X users are unaffected.


## Updating

The application ID intentionally remains app.jacket.mobile. A newer APK signed with the same persistent key updates the existing installation and preserves app data.

## Scope

This repository has been reduced to Lampa, its Android WebView host and the full Lampac runtime. Jacket catalog/search screens, Jacket-native player, tracker UI, custom torrent engine and media catalog modules have been removed.

The complete upstream Lampac package is installed. Its module manifests and the user's configuration still determine each module's default state. Runtime dependencies used by the upstream deployment are installed, but some integrations require Linux services, browser sandbox capabilities, multicast/network features or device resources that differ under Android PRoot. Physical-device validation is required before claiming every feature works on every handset.

The HTTP listener is loopback-only by default. Do not expose this unauthenticated local server to a LAN or public network without reviewing upstream access controls.

## Build

Clone with submodules enabled, install npm dependencies in third_party/lampa-source, then run Gradle lint, unit tests, debug and release build tasks.

Release builds use the existing persistent signing credentials configured in GitHub Actions or local environment variables. Never commit the keystore or passwords.