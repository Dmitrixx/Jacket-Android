import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { cp, mkdir, readFile, readdir, rm, writeFile, copyFile } from "node:fs/promises";

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const sourceRoot = path.join(repoRoot, "third_party", "lampa-source");
const require = createRequire(path.join(sourceRoot, "package.json"));
const { rollup } = require("rollup");
const { babel } = require("@rollup/plugin-babel");
const commonjs = require("@rollup/plugin-commonjs");
const { nodeResolve } = require("@rollup/plugin-node-resolve");
const worker = require("rollup-plugin-web-worker-loader");
const sass = require("sass");
const autoprefixer = require("autoprefixer");
const postcss = require("postcss");

const outputRoot = path.join(repoRoot, "app", "src", "main", "assets", "lampa");
const publicRoot = path.join(sourceRoot, "public");

for (const required of [
  path.join(sourceRoot, "LICENSE"),
  path.join(sourceRoot, "src", "app.js"),
  path.join(sourceRoot, "src", "sass", "app.scss"),
  path.join(publicRoot, "index.html")
]) {
  await readFile(required);
}

await rm(outputRoot, { recursive: true, force: true });
await rm(path.join(sourceRoot, "dest"), { recursive: true, force: true });
await mkdir(outputRoot, { recursive: true });
await cp(publicRoot, outputRoot, { recursive: true });

// This wrapper-specific transform is build-time only; the vendored upstream source stays untouched.
const torrentSourcePath = path.join(sourceRoot, "src", "interaction", "torrent.js").replace(/\\/g, "/");
const playerSourcePath = path.join(sourceRoot, "src", "interaction", "player.js").replace(/\\/g, "/");
let torrentExternalHandoffPatched = false;
let androidExternalHandoffPatched = false;
const embeddedAndroidShellCompatibility = {
  name: "lampa-android-shell-compatibility",
  transform(code, id) {
    const sourceId = id.split("?")[0].replace(/\\/g, "/");

    if (sourceId === playerSourcePath) {
      // Torrent starts have an earlier "inner player" branch in upstream Lampa.
      // Intercept torrent media before that branch so the external-player chooser
      // receives the actual TorrServer/GStreamer playback URL, not the magnet URI.
      const upstreamTorrentStart = "    if(launch_player == 'lampa' || launch_player == 'inner' || Video.verifyTube(data.url)) launchInner()";
      const externalTorrentStart = `    /* LAMPA_ANDROID_TORRENT_EXTERNAL */
    if (
        data.torrent_hash &&
        navigator.userAgent.toLowerCase().indexOf('lampa-android') >= 0 &&
        typeof AndroidJS !== 'undefined' &&
        typeof AndroidJS.openExternalPlayer === 'function' &&
        !Video.verifyTube(data.url)
    ) {
        const torrentData = Object.assign({}, data);
        torrentData.url = Torserver.toPlayUrl(data.url);
        if (Array.isArray(torrentData.playlist)) {
            torrentData.playlist = torrentData.playlist
                .filter(item => item && typeof item.url === 'string')
                .map(item => Object.assign({}, item, { url: Torserver.toPlayUrl(item.url) }));
        }

        // Lampa keeps its episode queue separately from the current play() data.
        // Read that queue before handing playback to Android so ViMu receives every
        // episode, including the selected start index, rather than a single URL.
        const playerPlaylist = window.Lampa && window.Lampa.PlayerPlaylist &&
            typeof window.Lampa.PlayerPlaylist.get === 'function'
            ? window.Lampa.PlayerPlaylist.get()
            : [];
        if ((!Array.isArray(torrentData.playlist) || torrentData.playlist.length < 2) &&
            Array.isArray(playerPlaylist) && playerPlaylist.length > 1) {
            torrentData.playlist = playerPlaylist
                .filter(item => item && typeof item.url === 'string')
                .map(item => Object.assign({}, item, { url: Torserver.toPlayUrl(item.url) }));
        }
        if (Array.isArray(torrentData.playlist) &&
            !torrentData.playlist.some(item => item.url === torrentData.url)) {
            torrentData.playlist.push(Object.assign({}, data, { url: torrentData.url }));
        }

        // Resolve the selected episode before the Android bridge serializes this
        // session. Comparing only the final URL is fragile: TorServer can switch
        // preload/play query flags or proxy origins while preserving the file id.
        const currentPlaylist = Array.isArray(torrentData.playlist) ? torrentData.playlist : [];
        const sameEpisode = item => {
            if (!item) return false;
            if (item.id != null && data.id != null &&
                String(item.id) === String(data.id)) return true;
            if (item.path && data.path && item.path === data.path) return true;
            if (item.url === torrentData.url || item.url === data.url) return true;
            return item.episode != null && data.episode != null &&
                String(item.episode) === String(data.episode) &&
                String(item.season || '') === String(data.season || '');
        };
        const selectedIndex = currentPlaylist.findIndex(sameEpisode);
        torrentData.currentIndex = selectedIndex >= 0 ? selectedIndex : 0;

        // The active episode's saved timeline may be attached to its playlist item
        // rather than the top-level play() object. Forward it to Android as well.
        const selectedTorrentItem = currentPlaylist[torrentData.currentIndex];
        const hasTopLevelResume = torrentData.timeline &&
            (Number(torrentData.timeline.time) > 0 || Number(torrentData.timeline.percent) > 0);
        if (!hasTopLevelResume && selectedTorrentItem && selectedTorrentItem.timeline) {
            torrentData.timeline = Object.assign({}, selectedTorrentItem.timeline);
        }

        // Preserve the original in-memory playlist, including per-episode callbacks.
        // JSON serialization for Android Intents would otherwise discard those functions.
        window.__lampaAndroidExternalPlaybackData = torrentData;
        if (AndroidJS.openExternalPlayer(torrentData.url, JSON.stringify(torrentData))) {
            data.url = torrentData.url;
            data.playlist = torrentData.playlist;
            listener.send('external', torrentData);
        }
        else {
            window.__lampaAndroidExternalPlaybackData = null;
            launchInner();
        }
    }
    else if(launch_player == 'lampa' || launch_player == 'inner' || Video.verifyTube(data.url)) launchInner()`;
      const torrentOccurrences = code.split(upstreamTorrentStart).length - 1;
      if (torrentOccurrences !== 1) {
        throw new Error(
          "The upstream Lampa torrent player branch changed; review the external torrent handoff"
        );
      }
      code = code.replace(upstreamTorrentStart, externalTorrentStart);
      // Verify the handoff against the transformed upstream source before Rollup
      // renames imported module bindings in the generated bundle.
      torrentExternalHandoffPatched =
        code.includes("torrentData.url = Torserver.toPlayUrl(data.url)") &&
        code.includes("AndroidJS.openExternalPlayer(torrentData.url, JSON.stringify(torrentData))");


      // Lampa defaults Android devices to Android.openPlayer(), not to the final
      // fallback branch below. Route this actual default branch through our host bridge.
      const upstreamAndroidLaunch = `            Android.openPlayer(data.url, data)

            listener.send('external',data)`;
      const externalAndroidLaunch = `            const dataPlaylist = Array.isArray(data.playlist) ? data.playlist : [];
            const playerPlaylist = window.Lampa && window.Lampa.PlayerPlaylist &&
                typeof window.Lampa.PlayerPlaylist.get === 'function'
                ? window.Lampa.PlayerPlaylist.get()
                : [];
            // Upstream Android playback has already converted data.url and data.playlist
            // with Torserver.toPlayUrl(). PlayerPlaylist, however, still contains the
            // provider's original URLs. Match against the current episode BEFORE
            // converting the selected source queue, and keep its original index.
            const currentUrl = data.url;
            const matchesCurrentEpisode = item => {
                if (!item) return false;
                if (item.id != null && data.id != null &&
                    String(item.id) === String(data.id)) return true;
                if (item.path && data.path && item.path === data.path) return true;
                if (typeof item.url === 'string' &&
                    (item.url === currentUrl || Torserver.toPlayUrl(item.url) === currentUrl)) return true;
                return item.episode != null && data.episode != null &&
                    String(item.episode) === String(data.episode) &&
                    String(item.season || '') === String(data.season || '');
            };
            const dataHasCurrent = dataPlaylist.length > 1 &&
                dataPlaylist.some(matchesCurrentEpisode);
            const playerHasCurrent = Array.isArray(playerPlaylist) &&
                playerPlaylist.length > 1 && playerPlaylist.some(matchesCurrentEpisode);
            const sourcePlaylist = dataHasCurrent
                ? dataPlaylist
                : playerHasCurrent
                    ? playerPlaylist
                    : dataPlaylist.length
                        ? dataPlaylist
                        : (Array.isArray(playerPlaylist) ? playerPlaylist : []);
            // A deferred provider URL is a JavaScript callback, not a serializable
            // stream address. Keep the entire episode queue in Lampa's own player.
            if (sourcePlaylist.some(item => item && typeof item.url === 'function')) {
                launchInner();
                if (data.launch_player) delete data.launch_player;
                return;
            }
            // URL callbacks are resolved by Lampa at episode-selection time and
            // cannot be serialized into an Android media playlist.
            if (sourcePlaylist.some(item => item && typeof item.url === 'function')) {
                launchInner();
                if (data.launch_player) delete data.launch_player;
                return;
            }
            const sourceUsesResolvedUrls = sourcePlaylist === dataPlaylist;
            // Lampa resolves function-valued episode URLs only when an episode is
        // selected. Keep this queue in the built-in player instead of dropping episodes.
        if (sourcePlaylist.some(item => item && typeof item.url === 'function')) {
            launchInner();
            if (data.launch_player) delete data.launch_player;
            return;
        }
        const sourceCurrentIndex = sourcePlaylist.findIndex(matchesCurrentEpisode);
            const preparedPlaylist = sourcePlaylist.map((item, sourceIndex) => {
                if (!item || typeof item.url !== 'string') return null;
                const url = sourceUsesResolvedUrls ? item.url : Torserver.toPlayUrl(item.url);
                if (typeof url !== 'string' || !url) return null;
                return { item, sourceIndex, url };
            }).filter(Boolean);

            const externalData = Object.assign({}, data);
            externalData.url = currentUrl;
            externalData.playlist = preparedPlaylist.map(entry =>
                Object.assign({}, entry.item, { url: entry.url })
            );
            let selectedIndex = preparedPlaylist.findIndex(
                entry => entry.sourceIndex === sourceCurrentIndex
            );
            if (selectedIndex < 0) {
                selectedIndex = externalData.playlist.findIndex(item => item.url === externalData.url);
            }
            if (selectedIndex < 0) {
                externalData.playlist.push(Object.assign({}, data, { url: externalData.url }));
                selectedIndex = externalData.playlist.length - 1;
            }
            externalData.currentIndex = selectedIndex;
            const selectedItem = externalData.playlist[selectedIndex];
            if ((!externalData.timeline ||
                !(Number(externalData.timeline.time) > 0 || Number(externalData.timeline.percent) > 0)) &&
                selectedItem && selectedItem.timeline) {
                externalData.timeline = Object.assign({}, selectedItem.timeline);
            }`

            // Keep original JS objects/callbacks in WebView; Android receives only serializable metadata.
            window.__lampaAndroidExternalPlaybackData = externalData;
            if (typeof AndroidJS === 'undefined' ||
                typeof AndroidJS.openExternalPlayer !== 'function' ||
                !AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))) {
                window.__lampaAndroidExternalPlaybackData = null;
                launchInner();
                return;
            }
            data.url = externalData.url;
            data.playlist = externalData.playlist;
            listener.send('external', externalData)`;
      const androidLaunchOccurrences = code.split(upstreamAndroidLaunch).length - 1;
      if (androidLaunchOccurrences !== 1) {
        throw new Error(
          "The upstream Lampa Android player branch changed; review the native episode-queue handoff"
        );
      }
      code = code.replace(upstreamAndroidLaunch, externalAndroidLaunch);
      androidExternalHandoffPatched =
        code.includes("AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))") &&
        code.includes("entry.sourceIndex === sourceCurrentIndex") &&
        code.includes("externalData.currentIndex = selectedIndex");

      // Keep the normal Lampa HTML5 player as fallback for non-torrent playback.
      const upstreamFallback = "    }\n    else launchInner()\n\n    if(data.launch_player) delete data.launch_player";
      const externalFallback = `    }
    else if (
        navigator.userAgent.toLowerCase().indexOf('lampa-android') >= 0 &&
        typeof AndroidJS !== 'undefined' &&
        typeof AndroidJS.openExternalPlayer === 'function'
    ) {
        // The Web player stores episode queues in PlayerPlaylist, while some
        // providers also pass data.playlist. Prefer only a queue that actually
        // contains the episode being opened; PlayerPlaylist can otherwise be a
        // leftover queue from the previously viewed title.
        const externalData = Object.assign({}, data);
        const normalizedCurrentUrl = Torserver.toPlayUrl(data.url);
        const dataPlaylist = Array.isArray(data.playlist) ? data.playlist : [];
        const playerPlaylist = window.Lampa && window.Lampa.PlayerPlaylist &&
            typeof window.Lampa.PlayerPlaylist.get === 'function'
            ? window.Lampa.PlayerPlaylist.get()
            : [];
        const matchesCurrentEpisode = item => {
            if (!item) return false;
            if (item.id != null && data.id != null &&
                String(item.id) === String(data.id)) return true;
            if (item.path && data.path && item.path === data.path) return true;
            if (typeof item.url === 'string' &&
                (item.url === data.url || Torserver.toPlayUrl(item.url) === normalizedCurrentUrl)) return true;
            return item.episode != null && data.episode != null &&
                String(item.episode) === String(data.episode) &&
                String(item.season || '') === String(data.season || '');
        };
        const dataHasCurrent = dataPlaylist.length > 1 &&
            dataPlaylist.some(matchesCurrentEpisode);
        const playerHasCurrent = Array.isArray(playerPlaylist) &&
            playerPlaylist.length > 1 && playerPlaylist.some(matchesCurrentEpisode);
        const sourcePlaylist = dataHasCurrent
            ? dataPlaylist
            : playerHasCurrent
                ? playerPlaylist
                : dataPlaylist.length
                    ? dataPlaylist
                    : (Array.isArray(playerPlaylist) ? playerPlaylist : []);
        // Function-valued URLs are resolved by Lampa only when the user selects
        // an episode. They cannot be handed to Android as a static media queue.
        if (sourcePlaylist.some(item => item && typeof item.url === 'function')) {
            launchInner();
            if (data.launch_player) delete data.launch_player;
            return;
        }
        const sourceCurrentIndex = sourcePlaylist.findIndex(matchesCurrentEpisode);
        const preparedPlaylist = sourcePlaylist.map((item, sourceIndex) => {
            if (!item || typeof item.url !== 'string') return null;
            const url = Torserver.toPlayUrl(item.url);
            if (typeof url !== 'string' || !url) return null;
            return { item, sourceIndex, url };
        }).filter(Boolean);

        externalData.url = normalizedCurrentUrl;
        externalData.playlist = preparedPlaylist.map(entry =>
            Object.assign({}, entry.item, { url: entry.url })
        );
        let selectedIndex = preparedPlaylist.findIndex(
            entry => entry.sourceIndex === sourceCurrentIndex
        );
        if (selectedIndex < 0) {
            selectedIndex = externalData.playlist.findIndex(item => item.url === normalizedCurrentUrl);
        }
        if (selectedIndex < 0) {
            externalData.playlist.push(Object.assign({}, data, { url: normalizedCurrentUrl }));
            selectedIndex = externalData.playlist.length - 1;
        }
        externalData.currentIndex = selectedIndex;

        // Some providers keep resume metadata on PlayerPlaylist items only.
        const selectedExternalItem = externalData.playlist[selectedIndex];
        const hasTopLevelResume = externalData.timeline &&
            (Number(externalData.timeline.time) > 0 || Number(externalData.timeline.percent) > 0);
        if (!hasTopLevelResume && selectedExternalItem && selectedExternalItem.timeline) {
            externalData.timeline = Object.assign({}, selectedExternalItem.timeline);
        }

        // Keep the original JavaScript objects and their callback functions in WebView.
        window.__lampaAndroidExternalPlaybackData = externalData;
        if (AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))) {
            listener.send('external', externalData)
        }
        else {
            window.__lampaAndroidExternalPlaybackData = null;
            launchInner();
        }
    }
    else launchInner()

    if(data.launch_player) delete data.launch_player`
      const occurrences = code.split(upstreamFallback).length - 1;
      if (occurrences !== 1) {
        throw new Error(
          "The upstream Lampa player fallback changed; review the external-player integration"
        );
      }
      return { code: code.replace(upstreamFallback, externalFallback), map: null };
    }

    if (sourceId !== torrentSourcePath) return null;

    // The upstream warning is intended for Android browsers and Media Station X.
    // This app is already an installed Android APK with its own WebView bridge,
    // but it intentionally keeps Lampa's web platform/player path. Recognize only
    // our private WebView marker so Chrome and MSX still receive the upstream hint.
    const upstreamGuard = "if(navigator.userAgent.toLowerCase().indexOf('android') >= 0 && !Platform.is('android') && !Torserver.gstWork()) return Platform.install('apk')";
    const appGuard = "if(navigator.userAgent.toLowerCase().indexOf('android') >= 0 && navigator.userAgent.toLowerCase().indexOf('lampa-android') < 0 && !Platform.is('android') && !Torserver.gstWork()) return Platform.install('apk')";
    const occurrences = code.split(upstreamGuard).length - 1;
    if (occurrences !== 1) {
      throw new Error(
        "The upstream Lampa Android APK hint changed; review the embedded-shell compatibility patch"
      );
    }
    return { code: code.replace(upstreamGuard, appGuard), map: null };
  }
};

const bundle = await rollup({
  input: path.join(sourceRoot, "src", "app.js"),
  plugins: [
    embeddedAndroidShellCompatibility,
    babel({
      babelHelpers: "bundled",
      presets: [require.resolve("@babel/preset-env")]
    }),
    commonjs(),
    nodeResolve(),
    worker()
  ],
  onwarn(warning, warn) {
    if (warning.code === "CIRCULAR_DEPENDENCY") return;
    warn(warning);
  }
});

try {
  await bundle.write({
    file: path.join(outputRoot, "app.js"),
    format: "iife",
    sourcemap: false
  });
} finally {
  await bundle.close();
}

// Keep the upstream Gulp build's browser-platform substitution.
const appBundlePath = path.join(outputRoot, "app.js");
const appBundle = (await readFile(appBundlePath, "utf8"))
  .replace(/return kIsNodeJS/g, "return false");
await writeFile(appBundlePath, appBundle, "utf8");

// The upstream Gulp plugins task starts Rollup streams but calls done()
// synchronously. Wrap those streams in a Promise in a temporary build-only
// Gulpfile so CI waits for every full plugin bundle and CSS include to finish.
const gulpFilePath = path.join(sourceRoot, "gulpfile.js");
let gulpFileText = await readFile(gulpFilePath, "utf8");
const bubbleStreamPattern = /rollup\(\{\s*input: plgFolder\+name,/;
if (!bubbleStreamPattern.test(gulpFileText)) {
  throw new Error("The upstream Lampa plugin bundler changed; review its build task before proceeding");
}
gulpFileText = gulpFileText.replace(bubbleStreamPattern, match => "return " + match);
const pluginsStart = gulpFileText.indexOf("function plugins(done) {");
const pluginsEnd = gulpFileText.indexOf("\nfunction plugin_sass", pluginsStart);
if (pluginsStart < 0 || pluginsEnd < 0) {
  throw new Error("The upstream Lampa plugins task could not be located");
}
const awaitedPluginsTask = `function plugins() {
    const jobs = [];
    fs.readdirSync(plgFolder).filter(function (file) {
        return fs.statSync(plgFolder + '/' + file).isDirectory();
    }).forEach(folder => {
        const entry = plgFolder + folder + '/' + folder + '.js';
        if (fs.existsSync(entry)) {
            const stream = bubbleFile(folder + '/' + folder + '.js');
            jobs.push(new Promise((resolve, reject) => {
                stream.once('error', reject);
                stream.once('finish', resolve);
            }));
        }

        const cssDir = plgFolder + folder + '/css';
        if (fs.existsSync(cssDir) &&
            fs.readdirSync(cssDir).some(file => file.endsWith('.scss'))) {
            const stream = plugin_sass(plgFolder + folder);
            jobs.push(new Promise((resolve, reject) => {
                stream.once('error', reject);
                stream.once('finish', resolve);
            }));
        }
    });
    return Promise.all(jobs);
}`;
gulpFileText = gulpFileText.slice(0, pluginsStart) +
  awaitedPluginsTask + gulpFileText.slice(pluginsEnd);
const temporaryGulpFile = path.join(sourceRoot, ".lampa-build-gulpfile.js");
const gulpCli = path.join(sourceRoot, "node_modules", "gulp", "bin", "gulp.js");
await writeFile(temporaryGulpFile, gulpFileText, "utf8");
try {
  execFileSync(
    process.execPath,
    [gulpCli, "--gulpfile", temporaryGulpFile, "pack_plugins"],
    { cwd: sourceRoot, stdio: "inherit" }
  );
} finally {
  await rm(temporaryGulpFile, { force: true });
}
const pluginSourceRoot = path.join(sourceRoot, "plugins");
const pluginOutputRoot = path.join(outputRoot, "plugins");
const compiledPluginRoot = path.join(sourceRoot, "dest");
const requiredPluginBundles = [
  "collections/collections.js",
  "dlna/dlna.js",
  "iptv/iptv.js",
  "online/online.js",
  "radio/radio.js",
  "tracks/tracks.js"
];
for (const relative of requiredPluginBundles) {
  await readFile(path.join(compiledPluginRoot, relative));
}
await cp(pluginSourceRoot, pluginOutputRoot, { recursive: true, force: true });
await cp(compiledPluginRoot, pluginOutputRoot, { recursive: true, force: true });

const compiledCss = sass.compile(path.join(sourceRoot, "src", "sass", "app.scss"), {
  style: "expanded",
  loadPaths: [path.join(sourceRoot, "src", "sass")]
});
const prefixedCss = await postcss([
  autoprefixer(["last 100 versions", "> 1%", "ie 8", "ie 7", "ios 6", "android 4"])
]).process(compiledCss.css, {
  from: path.join(sourceRoot, "src", "sass", "app.scss"),
  to: path.join(outputRoot, "css", "app.css"),
  map: false
});
await mkdir(path.join(outputRoot, "css"), { recursive: true });
await writeFile(path.join(outputRoot, "css", "app.css"), prefixedCss.css, "utf8");

const indexPath = path.join(outputRoot, "index.html");
let html = await readFile(indexPath, "utf8");
html = html.replace("http://www.youtube.com/iframe_api", "https://www.youtube.com/iframe_api");

const appScriptTag = '<script src="app.js"></script>';
if (!html.includes(appScriptTag)) {
  throw new Error("The upstream Lampa index no longer has the expected app.js entry point");
}
const bridgeScript = [
  '<script>window.__LAMPA_LAMPAC_URL__ = "http://127.0.0.1:9118";</script>',
  '<script src="plugins/modification.js"></script>'
].join("\n");
html = html.replace(appScriptTag, appScriptTag + "\n" + bridgeScript);
await writeFile(indexPath, html, "utf8");

const modificationSource = path.join(repoRoot, "lampa-android", "modification.js");
const modificationTarget = path.join(outputRoot, "plugins", "modification.js");
await mkdir(path.dirname(modificationTarget), { recursive: true });
await copyFile(modificationSource, modificationTarget);
await copyFile(path.join(sourceRoot, "LICENSE"), path.join(outputRoot, "LICENSE"));
const sourceCommit = (await readFile(path.join(sourceRoot, ".upstream-commit"), "utf8")).trim();
if (!/^[0-9a-f]{40}$/.test(sourceCommit)) {
  throw new Error("The vendored Lampa source commit marker is missing or invalid");
}
// Identify the actual generated web payload rather than the Android repository
// commit. Ordinary native-only changes then do not produce a fake Lampa update.
const bundleHash = createHash("sha256");
async function hashWebTree(directory, relative = "") {
  const entries = (await readdir(directory, { withFileTypes: true }))
    .sort((a, b) => a.name.localeCompare(b.name));
  for (const entry of entries) {
    if (!relative && entry.name === "build-info.json") continue;
    const absolute = path.join(directory, entry.name);
    const name = path.posix.join(relative, entry.name);
    bundleHash.update(name.replace(/\\/g, "/"));
    bundleHash.update("\\0");
    if (entry.isDirectory()) {
      await hashWebTree(absolute, name);
    } else if (entry.isFile()) {
      bundleHash.update(await readFile(absolute));
      bundleHash.update("\\0");
    }
  }
}
await hashWebTree(outputRoot);
const buildId = bundleHash.digest("hex").slice(0, 40);
await writeFile(
  path.join(outputRoot, "build-info.json"),
  JSON.stringify({
    upstream: "yumata/lampa-source",
    commit: sourceCommit,
    sourceCommit,
    buildId,
    appVersion: "3.4.7"
  }, null, 2),
  "utf8"
);

const appJs = await readFile(path.join(outputRoot, "app.js"));
const css = await readFile(path.join(outputRoot, "css", "app.css"));
const builtAppJs = appJs.toString("utf8");
if (!builtAppJs.includes("lampa-android")) {
  throw new Error("The embedded Android shell compatibility patch is missing from the Lampa bundle");
}
if (!builtAppJs.includes("openExternalPlayer")) {
  throw new Error("The external Android player integration is missing from the Lampa bundle");
}
if (!builtAppJs.includes("__lampaAndroidExternalPlaybackData")) {
  throw new Error("The external Android playback-result session hook is missing from the Lampa bundle");
}
if (!torrentExternalHandoffPatched || !builtAppJs.includes("openExternalPlayer")) {
  throw new Error("The external Android torrent handoff is missing from the Lampa bundle");
}
if (!androidExternalHandoffPatched) {
  throw new Error("The default Android player branch is not routed through the native playlist bridge");
}
if (appJs.length < 100_000 || css.length < 20_000) {
  throw new Error("The built Lampa web assets appear incomplete");
}
console.log("Complete Lampa web assets: app.js=" + appJs.length + ", app.css=" + css.length);
