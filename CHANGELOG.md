# Changelog

## 3.0.88 — Diagnose PRoot startup on projectors
- Report the detected Android version, process bitness, supported ABIs and kernel before package setup.
- Run a minimal Debian-shell test and verify the shared host-to-guest /tmp bind before apt/dpkg.
- Enable PRoot verbose diagnostics for the preflight and package command; do not start package installation when the preflight fails.

## 3.0.87 — Projector ARM32 TLS verification
- Remove the false-negative sentinel symbol check: the upstream PRoot build strips its final ELF symbol table.
- Verify the actual packaged ARM32 PRoot PT_TLS segment instead; require Bionic-compatible alignment, aligned file offset and zero virtual-address skew.
- Keep the explicit 64-byte SHF_TLS .tdata alignment and strict ELF validation; do not modify ELF program headers to conceal linker misalignment.

## 3.0.86 — Projector ARM32 TLS
- Replace the ineffective C `__thread aligned(64)` marker with an explicit initialized `SHF_TLS .tdata` assembler section aligned to 64 bytes.
- Force `_tls_align_dummy` into the ARM32 static PRoot link with `-Wl,-u,_tls_align_dummy`, so the TLS alignment sentinel cannot be discarded.
- Verify the sentinel symbol survives the final link before checking the resulting ARM32 PT_TLS segment.
- Fail the projector native build unless PT_TLS has Bionic-compatible alignment and zero address skew.

## 3.0.85 — Projector
- Update the embedded PRoot engine to the Android hard-link and rename fixes from oonid/pr, including atomic link-count updates and rollback on failed rename operations that can occur during Debian dpkg-divert/package installation.
- Rebuild both ARM64 and ARMv7 PRoot, loader and pr-cli native payloads from the updated source instead of packaging the stale ARM64 submodule binaries.
- Run a dpkg-divert hard-link preflight before installing Debian system packages and capture the full PRoot/dpkg wrapper log from the beginning, including the last stage reached if PRoot crashes.
- Report PRoot SIGSEGV (exit code 139) separately in the installation diagnostics.

## 3.0.84
- Recognize Android TV remote OK key variants (DPAD_CENTER, ENTER and NUMPAD_ENTER) so the focused Lampa virtual-keyboard button is activated.
- Preserve navigation-key handling while allowing printable input to reach the hidden Android text-input bridge.

## 3.0.83
- Make the player type selected in Lampa settings authoritative for Android video, IPTV and torrent playback, preventing stale per-source player overrides from silently forcing the WebView player.
- When Android package discovery returns no visible video handlers, pass the video intent to the system chooser instead of silently falling back to Lampa.
- Route Lampac GStreamer HLS manifests, initialization files, media segments and subtitles through the external-player HTTP proxy so HEAD and byte-range handling also work for transcoded streams.

## 3.0.82
- Honor Lampa's selected Android player when no installed application supports episode queues; open Android's system video-app chooser instead of silently switching to the WebView player.
- Preserve full episode queues for queue-capable external players and clearly warn when a generic video app receives only the current episode.
- Hand off the current episode when a provider exposes deferred playlist callbacks that cannot be serialized into Android's native media queue.
- Explain the built-in fallback when Android has no compatible external video application.

## 3.0.81
- Start Lampac GStreamer playback through the player-facing HLS endpoint instead of blocking the file list while collecting audio tracks.
- Move the audio probe to Lampa's player-start lifecycle and expose embedded tracks in the player's audio panel.
- Keep torrent hash and source file indexes on every converted playlist item so the in-player selector works across episodes.
- Avoid waiting for TorrServer's optional external-audio endpoint when Lampac already provides the embedded track probe.

## 3.0.80
- Enable AVI-to-H.264 transcoding by default for embedded Lampac while preserving an explicit user opt-out.
- Restore in-player audio-track selection for Lampac GStreamer streams and retain episode/torrent metadata through playlist playback.
- Fix Android native HTTP handling so Lampa's `post_data: false` GET requests are not sent as POST.

## 3.0.79
- Fix the second Lampa startup cycle: Socket previously called Utils.uid() at module load, before Utils had finished initialization; generate the socket UID lazily on first use.
- Add a pre-app.js JavaScript exception handler that records full stack traces in the native diagnostic journal; reject eager Socket UID initialization during web builds.

## 3.0.78
- Fix the Lampa startup crash caused by a circular module dependency when Utils.onceInit was accessed during module evaluation.
- Move the once-only initializer into a dependency-free helper and migrate all active Lampa call sites; add a build-time guard against regression.

## 3.0.77
- Correct the Compose AndroidView factory to attach delayed Lampa loading to the actual WebView instance.

## 3.0.76
- Start the embedded Lampa WebView only after it has a measured, non-zero viewport; add viewport fallbacks to Lampa bootstrap.
- Gate Lampac bootstrap requests on native server state to avoid connection-refused retry storms while Lampac is stopped.
- Include the loopback port and viewport metrics in startup diagnostics; add native Lampac plugin-state reporting.

## 3.0.75
- Add WebView/Lampa startup diagnostics: JavaScript console errors, loading progress, local resource 404s, HTTP errors and a boot-timeout recovery dialog.
- Add an on-screen diagnostic journal with a manual Lampa reload action.

## 3.0.74 — Clean incompatible Lampa rollback bundles

- Remove an incompatible or incomplete previous web bundle after restoring the APK-matched assets.
- Keep future Lampa web updates retryable after a cross-branch update has been rolled back.

## 3.0.73 — Isolate Lampa web updates by APK branch

- Publish separate standalone Lampa web bundles for the `main` and `main32` app channels.
- Select only web-update releases matching the channel embedded in the installed APK; no more cross-branch web bundle replacement.
- On upgrade, ignore and roll back an already-installed web bundle from the other channel, restoring the APK's compatible bundled Lampa assets.
- Preserve Lampac configuration, provider credentials, saved plugins and player/torrent behavior.

## 3.0.72 — Remove remaining friends dependency from Lampa card options

- Remove the final card-options import and action that referenced the deleted CUB friends subsystem.
- Keep ordinary card options and AI recommendations intact.
- Preserve the Russian-only language setup and previously repaired settings imports.

## 3.0.71 — Remove stale language-selector dependency after Russian-only cleanup

- Remove the obsolete language-picker import and event handler from Lampa settings; the language-selection module was intentionally removed in the Russian-only build.
- Keep Russian as the only interface and TMDB language.
- No changes to playback, online providers, Lampac runtime, torrents, or Android TV player controls.

## 3.0.70 — Fix Lampa web bundle after social/feed removal

- Fix the Rollup build failure by removing stale `feed` and `friend` imports from Lampa's component registry after those modules and their assets were pruned.
- Keep the Russian-only locale configuration and disabled social/discovery features.
- No changes to player, online providers, Lampac runtime, or torrent functionality.

## 3.0.69 — Russian-only Lampa; remove social and feed modules

- Keep only the Russian Lampa dictionary in both source and public language assets; remove every other locale and the language metadata catalog.
- Force the interface and TMDB language to `ru` at startup, disable language selection and remove the language-picker UI.
- Remove the CUB friends subsystem: friend list and profile component, friend activity feed, friend recommendations, friend selectors, related templates, styles, icons and translation keys.
- Remove the general discovery-feed screen, menu route, feed templates, styles and translations.
- Keep the ordinary Lampa account, bookmarks, viewing history, player, torrent, IPTV and extension functionality; the Lampac module manager is unchanged.

## 3.0.68 — Lampa 3.4.9 and TV-first Lampac controls

- Synchronize the embedded Lampa source to upstream commit `d5e729f76a37d440aabb2964300da93c3fc67336` (upstream app version 3.4.9, CSS 3.4.8).
- Refresh the bundled web build identity to report Lampa 3.4.9.
- Improve the professional Lampac settings panel for Android TV: larger D-pad targets, clearer category names and descriptions, visible remote-control hints and larger switch/edit controls.
- Keep the underlying `init.conf` keys and values unchanged; friendly names are presentation-only, and existing backup/diagnostic/save behavior is retained.
- Resolve the latest official stable Lampac release during fresh installation and in the update center (1.91.1 is the current stable release as of 2026-12-01); require GitHub-published SHA-256 and asset size before installing.

## 3.0.67 — Restore the native Lampa HTTP bridge

- Implement the upstream `AndroidJS.httpReq(json, requestId)`, `getResp(requestId)` and binary-body capability methods required by Lampa and Lampac extensions.
- Execute native HTTP requests asynchronously and return the expected `Lampa.Android.httpCall()` completion callback and response payload.
- Preserve request methods, custom headers, redirects, timeouts, response headers, Base64 request/response bodies and the upstream 2 MiB response safety limit.
- Keep plugin-provided headers intact; do not overwrite Referer or inject client-identification headers into unrelated third-party requests.

## 3.0.66 — Restore the original Lampa Android player settings

- Append the official `lampa_client` WebView user-agent marker so Lampa detects the host as Android and exposes its upstream player selectors for online video, IPTV and torrents.
- Remove the wrapper-specific torrent and final-fallback overrides that bypassed the user's selected player and forced playback outside Lampa.
- Keep only the narrow native bridge on Lampa's original `Android.openPlayer()` branch; preserve the upstream HTML5 player when `Встроенный` is selected.
- Keep the episode-queue bridge for Android external players, including source-index preservation, stale-queue rejection and deferred provider URL fallback.

## 3.0.65 — Visible Lampac parameter editor and PRoot cache binding fix

- Fix the advanced-settings content panel so parameter cards remain visible inside a single scrollable TV-friendly pane.
- Make every JSON object section an explicit D-pad-focusable button; expand its parameters with OK.
- Keep the parameter groups collapsed initially so the category view stays readable and each group opens deliberately.
- Create the legacy app-private `files/cache` directory expected by the embedded PRoot engine before launching it, preventing the missing-bind-path warning.

## 3.0.64 — Android episode playlists and TV-first Lampac settings

- Route Lampa's actual default Android player branch through the native external-player bridge instead of the unimplemented legacy AndroidJS.openPlayer path.
- Preserve the current episode index and send the full string-URL episode queue to compatible external players; prefer the installed default only when it supports playlists.
- Add the official Just+ nested playlist contract alongside ViMu, MX Player, DDD Player, UPlayer and Media3.
- Redesign professional Lampac settings as a TV-friendly category rail and parameter list; edit text, numeric values, secrets and JSON arrays in separate dialogs so D-pad navigation does not open the keyboard.
- Move search input into an explicit dialog and adapt category navigation width for phones and Android TV.

## 3.0.63 — Direct external playback and accurate resume position

- Remove the in-app external-player chooser: launch Android's existing default video app, or automatically select the first compatible handler when no default is configured.
- Keep dedicated MX Player and ViMu intents so their playlist and playback-result integrations remain available.
- Resolve the selected episode's saved Lampa timeline from either the current playback object or its playlist item.
- Restore playback from the saved timestamp, falling back to the saved percentage when an exact timestamp is unavailable; preserve Lampa's completed-episode behavior.
- Convert Lampa's fallback position value from seconds to Android intent milliseconds and add regression tests for resume-position calculation.

## 3.0.62 — TV-first tracker editor, focus-driven Lampac sections and precise ViMu playlist start

- Replace the all-trackers text-field wall with a D-pad-friendly tracker list and a separate per-tracker editor; edit host, username, and password only after explicit selection, and keep proxy/API and stream routing controls in the same tracker card.
- Make professional Lampac categories switch as focus moves across the TV remote row, while keeping a stable focus target so category changes do not drop D-pad focus.
- Resolve the selected torrent episode in Lampa before JSON serialization, carry its source playlist index to Android, and translate that index after invalid playlist URLs are filtered or rerouted.
- Read ViMu's returned playlist URL when updating playback progress, log the selected episode index and queue size, and align single-item/playlist result metadata with the documented ViMu API.

## 3.0.61 — ViMu single-stream handoff and torrent diagnostics

- Launch ViMu with a package-specific intent for both single videos and playlists; provide its documented filename, resume position, and resume flag for single streams.
- Report ViMu Engine result code 4 in the visible Lampac log instead of treating a player-side open failure as a generic missing-progress result.
- Log TorrServer HTTP status, content type, requested and returned byte ranges, time to first data, transferred bytes, and average stream throughput without exposing stream URLs or query tokens.
- Use a JVM-safe monotonic timer for relay throughput diagnostics so host-side unit tests do not invoke unmocked Android clock APIs.
- Keep the ViMu playlist MIME type and version-aware asusfilelist/asusnamelist handling for series.

## 3.0.60 — ViMu episode queue, live Lampac startup and TV settings navigation

- Read the active episode queue from Lampa PlayerPlaylist before opening external players; preserve episode callbacks and the selected episode index.
- Route ViMu through its playlist-aware file-list intent and exclude its generic video resolver entry when a configured ViMu playlist intent is available.
- Show each Lampac startup stage in the native settings, update the waiting status while .NET compiles modules, and display live PRoot/.NET output in a scrollable log panel.
- Add an indeterminate progress indicator while installation or server startup has no percentage to report.
- Replace the professional settings category text links with visible TV-focusable buttons and move D-pad focus to the category row after configuration loads.

## 3.0.59 — External-player playback progress and watched episodes

- Launch external video apps through Android Activity Results so Lampa can receive the playback position when a supported player closes.
- Add explicit MX Player and ViMu result contracts plus VLC, MPV and UPlayer result parsing, including playlist item identification and episode auto-next completion.
- Write returned position, duration and completion state through Lampa Timeline so local resume progress and supported account sync receive the update.
- Preserve the in-memory Lampa episode callbacks across the Android bridge so episodes opened in an external player can update their watched state.
- Add regression tests for MX/ViMu progress, completion, auto-next and players that return no progress data.

## 3.0.58 — Android TV D-pad scrolling and TorrServer settings

- Make the Lampac diagnostics list focusable and scroll it with the TV remote's Up/Down keys.
- Give expandable professional-settings groups a visible focus state and automatically expand the relevant section when a category is selected.
- Add the complete TorrServer module defaults to the professional configuration, preserving any existing port, release channel and password values.
- Ensure the TorrServer settings section exists before the professional editor opens, including on upgrades where the server has not yet been restarted.

## 3.0.57 — Android TV navigation, episode playlists and TorrServer diagnostics

- Request initial D-pad focus in the professional Lampac dialog and group its main tabs and configuration categories for predictable Android TV remote navigation.
- Pass episode playlists through the MX Player intent contract and add dedicated ViMu file-list intents with the currently selected episode index.
- Probe the configured local TorrServer TCP port separately from Lampac's `/ts/` proxy route, so diagnostics distinguish a stopped child process from a failing HTTP proxy.
- Keep the ARM32/ARM64 TorrServer executable-selection compatibility patch and report the two TorrServer health checks independently.

## 3.0.56 — Fix embedded TorrServer on ARM32 Android TV

- Select the TorrServer executable using the actual .NET process architecture inside PRoot, not the Android kernel architecture reported by uname.
- Detect and remove a cached TorrServer ELF binary whose class or machine does not match the ARM32/ARM64 runtime; Lampac downloads the compatible binary on the next startup.
- Add separate diagnostics for the TorrServer Lampa plugin and its proxied web interface, with a specific explanation for HTTP 500 responses.
- Add regression tests for architecture selection, idempotent source patching and safe cached-binary replacement.

## 3.0.55 — Native GStreamer video settings and playback profiles

- Add a TV-friendly GStreamer settings panel with standard Copy, compatibility and HDR-to-SDR profiles.
- Expose subtitle handling, GPU and hardware encoding preferences, supported transcode codecs, HLS segment/cache sizing, AAC parameters and resource limits.
- Preserve advanced GStreamer configuration such as trusted origins, per-device UID overrides and custom native paths when saving the curated settings.
- Validate documented segment/cache and audio-channel constraints before updating init.conf; rely on the existing backup and restart workflow to apply changes.
- Add unit tests for upstream defaults, advanced-key preservation and invalid configuration values.

## 3.0.54 — Full JacRed tracker catalog and per-tracker proxy routing

- Synchronize the native tracker manager with the 14 indexers defined by the current Lampac NextGen JacRed configuration.
- Populate missing tracker hosts and default enable flags on fresh installs and upgrades without overwriting custom mirrors, credentials, cookies, priorities, or explicit enable choices.
- Add separate per-tracker proxy switches for API/search requests and stream requests, with selection of a named globalproxy profile or the shared Lampac proxy.
- Validate tracker HTTP/HTTPS hosts and reject references to missing global proxy profiles before writing the configuration.
- Add regression tests for complete tracker coverage, preserved metadata, missing-host migration, and per-tracker proxy assignment.

## 3.0.44 — Reliable ByeDPI stop and stronger stream ad filtering

- Make ByeDPI Stop an unconditional command; query the isolated native service for its live state instead of trusting stale cross-process preferences.
- Handle explicit STOP and QUERY service actions in both VPN and SOCKS5 modes; keep the stop sequence graceful before shutting down the isolated native process.
- Extend HLS filtering to provider DATERANGE labels and explicit ad segment/asset URIs, and extend DASH filtering to explicit ad paths in Period BaseURL and segment templates.
- Fix parsing of comma-separated HLS DATERANGE and cue-continuation duration attributes.
- Update the in-app filter description to cover the embedded and external-player relay paths and document the remaining limitation for ads muxed into ordinary media segments.

## 3.0.43 — Universal ByeDPI profile for streaming and torrents

- Add a one-tap all-device VPN profile for online cinemas and torrent apps, with no domain whitelist.
- Use the upstream ByeDPI strategy `--disorder 1 --auto=torst --tlsrec 1+s`; it applies the TLS-record fallback after a timeout or reset.
- Enable IPv6 routing by default for new VPN setups and when applying the universal profile.
- Migrate only the previous built-in `--disorder 1` default; preserve custom user strategies.
- Clarify that TCP/HTTP(S) desynchronization does not modify UDP-based BitTorrent DHT/uTP traffic.

## 3.0.42 — Enable the protected Admin Panel; disable Music

- Enable the upstream AdminPanel module in the installed Lampac manifest. Its routes remain protected by Lampac's generated root password.
- Add an Admin Panel launch button and an explicit reveal/copy action for the generated root password in the native Lampac settings.
- Keep the Lampac listener on 127.0.0.1; the Admin Panel is not exposed on the LAN by this change.
- Keep Tracks and WatchTogether enabled; disable Music in the official module manifest, including migration of existing installs.
- Remove Music client-plugin routes from the default saved Lampa plugin list while preserving unrelated custom plugins.
- Add regression tests for module selection and private root-password retrieval.


## 3.0.41 — Enable core Lampac media modules

- Enable the Music, Tracks and WatchTogether modules in the installed official Lampac manifests; leave administrative, account-security and legacy Transcoding modules disabled.
- Enable the matching Lampa client plugins and add the Music and GStreamer client scripts without duplicating existing tokenized custom plugin URLs.
- Enable the GStreamer server setting by default while preserving explicit user overrides.
- Apply the selected manifest defaults to both fresh installs and existing Lampac runtimes.
- Fix the remaining XML API constant reference that blocked Android Kotlin compilation.
- Add regression tests for manifest selection, plugin registration and preserved settings.


## 3.0.40 — Add Lampa ad filter and ByeByeDPI companion menu

- Add a Lampa settings section for blocking known third-party advertising domains in embedded WebView requests.
- Add a separate optional tracker filter, disabled by default.
- Add dedicated Lampa settings entries for ad filtering and ByeByeDPI.
- Open the original ByeByeDPI app when installed, or its official GitHub releases page otherwise; keep its GPL-3.0-only source as a separate application rather than linking it into the GPL-2.0 Lampa APK.
- Document the limits of WebView domain filtering: ads stitched into HLS/DASH streams and requests handled by external video players are not removed.

## 3.0.39 — Fix ARMv7 Debian architecture selection

- Pin 32-bit Android to the ARMv7-only Debian 13 image instead of the generic multi-architecture Trixie tag.
- Verify that Debian's installed dpkg architecture is `armhf` before reusing an ARM32 rootfs; a mismatched `armel` rootfs is rebuilt.
- Preserve and migrate the existing Lampac `init.conf` during the rootfs repair.
- Add regression tests for the ARMv7 image selection and Debian ABI validation.

## 3.0.38 — Avoid inherited setgid permissions in Debian package staging

- Build the local PRoot init-provider DEB under the Debian rootfs `/root` instead of Android-bound `/tmp`, which can inherit setgid mode 2755.
- Explicitly clear the setgid bit from the generated control directory and validate its final mode is exactly 755 before invoking `dpkg-deb`.
- Extend installer tests to assert rootfs-local staging, exact mode validation and absence of the old `/tmp` path.


## 3.0.37 — Fix Debian PRoot init-provider package permissions

- Set the generated package control directory to mode 0755 and its control file to 0644 before invoking `dpkg-deb`.
- This handles Android/PRoot umask 077, which otherwise creates the DEBIAN control directory as 0700 and makes dpkg-deb reject the local init-provider package.
- Add unit assertions for the generated metadata permissions.


## 3.0.36 — Repair Debian PRoot init dependency resolution

- Stop installing `sysvinit-core` as an APT workaround: Debian Trixie's `sysvinit-core` conflicts with `systemd-sysv` and can leave the solver with an impossible dependency set.
- Register a tiny app-owned `Provides: init` package inside the private PRoot rootfs; Android owns PID 1, so the Debian container does not need an init daemon.
- Purge leftover `systemd-sysv` and `sysvinit-core` package states before package recovery, while keeping systemd packages excluded from APT.
- Add unit assertions covering the local init provider and ensuring runtime package installation no longer requests `sysvinit-core`.


## 3.0.35 — Restore Lampac installer build

- Restore the shared .NET runtime installation command used by both ARM64 and ARMv7 installers.
- Keep staged runtime validation and automatic rollback to the previous .NET directory when activation fails.
- Retain tests for archive-path validation, safe quoting and recovery of the previous runtime.
- Keep the Debian PRoot package-selection and systemd-exclusion fixes from 3.0.34.


## 3.0.22 — Support 32-bit ARM Android TV devices

- Add an ARMv7 PRoot and `pr-cli` build so embedded Lampac can run on 32-bit Android userspace.
- Select Debian, .NET 10, Node.js and Chromium packages matching the Android process ABI; keep the existing ARM64 Google Chrome and runtime path.
- Keep the full Lampac payload, configuration migration, media proxy and Lampa player integration shared between both architectures.
- Add CI generation and ELF validation for the ARMv7 native runtime plus unit coverage for ABI selection.
- Physical-device validation on 32-bit Android TV hardware is still required.


## 3.0.20 — Lampac controls inside Lampa settings

- Remove the separate floating Lampac button from the WebView screen.
- Add a remote-navigable Lampac section to Lampa's own Settings menu, next to the server settings.
- Open the existing native Lampac control panel from that section; keep install/start/stop, module management and both update flows intact.
- Expose the menu entry only when the installed APK provides the matching native bridge, preserving compatibility with older APKs receiving standalone Lampa web updates.

## 3.0.19 — In-app Lampa and Lampac updates

- Add an in-app update center with separate checks and actions for the Lampa web bundle and the embedded Lampac server.
- Publish checksum-manifested standalone Lampa web bundles from main builds so the Lampa interface can update without reinstalling the APK.
- Check the latest stable Lampac release and install only a newer semantic version with a published SHA-256 and bounded archive size.
- Stage, validate and swap updates atomically; preserve `init.conf`, local data, databases, user modules and configured overrides.
- Keep the previous Lampac installation until the new server passes its startup probe; automatically restore the previous version if the updated server fails to start.
- Keep the previous Lampa web bundle for recovery; re-create the WebView after a successful asset update.
- Add a weekly upstream Lampa source check that prepares a reviewable pull request; Android compatibility patches are checked by CI before an upstream sync can be merged.

## 3.0.18 — Balancer selection and external-player diagnostics

- Keep every checked Lampac balancer in the source selector, including grey entries marked as no-result, so the user can force-open/retry each provider.
- Preserve automatic selection of the best positive match; this change does not merge unrelated provider results into one combined list.
- Patch `Online/plugin.js` in-place before server startup; no Lampac reinstall or settings reset is needed.
- Add external-player relay diagnostics to Lampac logs: HTTP status and media content type for HEAD probes, playlists, and failed responses, without logging encrypted stream tokens or query strings.
- Add unit tests for idempotent selector patching and retain the existing Aladin short-proxy fix.

## 3.0.17 — Fix long Aladin proxy links

- Patch the dynamic Aladin controller before Lampac starts, enabling compact MD5 proxy keys for HLS URLs with large `Accepts-Controls` headers.
- Keep the generated `/proxy/` URL below Kestrel's request-line limit by storing headers server-side instead of serializing them into the URL.
- Apply the patch in-place to existing Lampac installs and make it idempotent; preserve `init.conf` and provider credentials.
- Add tests for the source patch, runtime file discovery and repeated startup.

## 3.0.16 — Fix external playback of Lampac online sources

- Route Lampac `/proxy/` and `/proxy-dash/` media URLs through the loopback compatibility server, alongside TorrServer/GStreamer streams.
- Route VLC/MX Player HEAD probes through the compatibility relay because Lampac's BaseMod middleware rejects HEAD before the `/proxy/` media handler.
- Forward the compatibility listener as the upstream Host so generated playlist and segment URLs continue to use the reachable proxy port.
- Keep HEAD-to-GET handling, Range support and raw HTTP response framing for online VOD and DASH streams.

## 3.0.15 — Repair external torrent stream relay

- Relay Lampac's raw HTTP response framing instead of using HttpURLConnection, which removes chunked transfer framing.
- Preserve Content-Length, Transfer-Encoding, Content-Range, redirects and streamed body bytes for VLC/MX Player.
- Forward the original Range and media negotiation headers, while keeping Authorization and Cookie headers out of the local proxy.
- Start the loopback player proxy on demand before handing media to another app.
- Set both Intent.data and EXTRA_STREAM for better compatibility with Android video players.

## 3.0.14 — Fix external playback of Lampac torrents

- Add a loopback-only media proxy for external Android players.
- Convert the player's HEAD media probe into a GET-to-headers probe because Lampac 1.90.2 blocks HEAD before the TorrServer route.
- Forward byte-range requests and stream responses without buffering the full video.
- Keep the compatibility proxy active only while the embedded Lampac foreground service is running.
- Add an in-app module manager that discovers available modules from their installed manifest.json files.
- Save per-module exclusions to BaseModule.SkipModules, preserve unrelated provider settings and custom exclusions, and restart Lampac to apply changes.


## 3.0.13 — Route torrent playback to external Android video players

- Intercept Lampa's earlier torrent-specific inner-player branch before the generic HTML5 fallback.
- Convert torrent source URLs and playlist entries through `Torserver.toPlayUrl` before handing them to the Android external-player chooser.
- Preserve the stream metadata and playlist for compatible video players.
- Fall back to Lampa's built-in player when the external chooser has no compatible handler or rejects the URL.
- Keep the change restricted to the embedded `Lampa-Android` WebView; browser and Media Station X playback are unchanged.

## 3.0.12 — Open Lampa streams in an external Android player

- Send Lampa media streams to Android's system video-app chooser by default inside the installed app.
- Pass the title, available request headers, playback position, playlist and subtitle URLs to compatible external players.
- Keep Lampa's HTML5 player as a fallback when the URL is unsupported or no installed video application can handle it.
- Keep external-player handoff restricted to the app's private `Lampa-Android` WebView marker; browser playback is unchanged.

## 3.0.11 — Avoid the false MediaStationX hint in the embedded app

- Keep the upstream Android APK recommendation in Chrome and Media Station X.
- Exempt only the app's private `Lampa-Android` WebView marker from that recommendation; the app is already an installed Android APK and uses its own native bridge.
- Preserve Lampa's web platform/player behavior instead of impersonating the full upstream Android client or silently switching torrent playback to an external Android player.

## 3.0.10 — Reduce persistent PRoot storage

- Clear verified OCI image-layer download cache after the Debian rootfs is confirmed installed; keep the Debian rootfs itself and only delete direct regular files in the dedicated cache directory.
- Remove unused development-header packages (OpenSSL, JPEG, PNG and WebP) from the runtime dependency set; runtime libraries remain installed through package dependencies.
- Report the reclaimed OCI cache size in the installation log.

## 3.0.9 — Replace the disabled sysusers stub with opensysusers

- The previous build returned success from `systemd-sysusers` without creating service accounts. Debian's `dbus-system-bus-common` requires that step to create the `messagebus` account, causing dbus and dependent GStreamer libraries to remain unconfigured.
- Install Forky's `opensysusers` compatibility provider before configuring pending packages.
- Forward the diverted `/usr/bin/systemd-sysusers` entrypoint to the opensysusers executable so package `.conf` files create their required users/groups without the systemd 260 kernel-dependent implementation.
- Continue disabling only systemd service-manager helpers and service starts, not sysusers account creation.
- Keep Debian rootfs, Lampac payload and provider configuration for in-place retries.


## 3.0.8 — Full Debian install log access
- Keep the final 160 installer log entries so the complete apt/dpkg tail is retained.
- Make the log panel vertically scrollable instead of showing only the last eight rows.
- Add a one-tap copy action for the full sanitized installer log so support can identify the failing Debian package.
- Keep the copy output sanitized by the existing Lampac log sanitizer.


## 3.0.7 — POSIX-safe Debian installer diagnostics

- Capture dpkg and apt output with POSIX shell redirection instead of Bash-only pipeline status variables.
- Display the final 120 log lines and preserve the original dpkg/apt exit code.
- Keep the temporary log until diagnostics are emitted, then remove it.
- Keep existing Debian rootfs and Lampac configuration intact.


## 3.0.6 — Debian package failure diagnostics
- Capture apt/dpkg output during system-library installation and Node.js repair.
- On failure, show the final 120 lines of the package log, including the failing package's maintainer-script output.
- Remove the temporary log after success.
- Preserve Debian rootfs and Lampac configuration during retries.


## 3.0.5 — PRoot systemd-sysusers kernel compatibility

- Divert `/usr/bin/systemd-sysusers` to an app-managed success stub before dpkg recovery and package installation.
- Address the systemd 260 `STATX_MNT_ID` dependency, which is unavailable on the POCO F3's Android 4.19 kernel and is surfaced as a misleading missing `basic.conf` error.
- Keep systemd-managed service account provisioning disabled in the app-private rootfs; the Android app starts Lampac directly and does not run systemd daemons.
- Preserve the Debian rootfs, Lampac files and provider configuration during retry.

## 3.0.4 — PRoot systemd divert

- Replace `/usr/bin/systemctl` and `/usr/bin/systemd-machine-id-setup` with permanent stubs before `dpkg --configure`. Debian maintainer scripts call those absolute paths, so the previous PATH shim never ran, and PRoot's `statx` failure (`Protocol driver not attached`, apt exit 100) aborted installation of the full Lampac runtime.
- Keep the stubs across later package upgrades with `dpkg-divert`. Do not restore the real systemd helpers: Lampac is started by Android, not by systemd.
- Ignore service starts through `/usr/sbin/policy-rc.d` (exit 101) and clear stale dpkg locks left by the interrupted attempt. An in-place update can resume the existing Debian rootfs; deleting app data is not required.

## 3.0.3 — PRoot systemd machine-id shim

- Use a temporary `/usr/local/bin/systemd-machine-id-setup` shim for the complete dpkg/apt transaction, including package upgrades and post-install scripts.
- Keep a valid persistent machine-id in the app-private Debian rootfs.
- Restore any pre-existing helper after the transaction, including on command failure.
- Avoid editing Debian's `systemd.postinst` file, which may be replaced when apt unpacks or upgrades the systemd package.

## 3.0.2 — PRoot systemd post-install repair

- Provision a persistent machine-id inside the private Debian rootfs before package configuration.
- Temporarily intercept the systemd machine-id setup helper during dpkg transactions because systemd is not PID 1 in Android PRoot.
- Keep the workaround scoped to package transactions and remove it automatically after success or failure.
- Recover interrupted dpkg configuration without replacing the Debian container or Lampac data.

## 3.0.1 — PRoot package installation repair

- Run Debian package maintainer scripts against the offline PRoot root instead of Android's init environment.
- Recover any interrupted dpkg configuration before installing Lampac's native dependencies or repairing Node.js.
- Keep the existing Debian container, Lampac payload and provider configuration during an in-place APK update.

## 3.0.0 — Lampa-only refactor

- Retained the complete upstream Lampa client and its own HTML5 player.
- Replaced Jacket catalog/search/player UI with a minimal Lampa Android host.
- Pinned the complete Lampac NextGen source and kept the full checksum-verified upstream runtime archive.
- Removed app-enforced module exclusions and configured the server to load the complete module set.
- Added Chromium, FFmpeg/FFprobe, GStreamer and the native dependencies used by the upstream deployment.
- Preserved the application ID, signing configuration and app-private Lampac data for in-place updates.