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
// Keep standalone web updates isolated between the main and main32 APK lines.
const updateChannel = process.env.LAMPA_UPDATE_CHANNEL ||
  (process.env.GITHUB_REF_NAME === "main" ? "main" : "main32");
if (updateChannel !== "main" && updateChannel !== "main32") {
  throw new Error("Unsupported Lampa update channel: " + updateChannel);
}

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
const playerSourcePath = path.join(sourceRoot, "src", "interaction", "player.js").replace(/\\/g, "/");
const gstAudioSourcePath = path.join(sourceRoot, "src", "interaction", "player", "gst_audio.js").replace(/\\/g, "/");
let androidExternalHandoffPatched = false;
let gstAudioTracksPatched = false;
const embeddedAndroidShellCompatibility = {
  name: "lampa-android-shell-compatibility",
  transform(code, id) {
    const sourceId = id.split("?")[0].replace(/\\/g, "/");

    if (sourceId === gstAudioSourcePath) {
      const originalIsGst = `function isGst(data){
    return Boolean(data && data.torrent_hash && String(data.url || '').indexOf('/gst/') >= 0)
}`;
      const patchedIsGst = `function isGst(data){
    return Boolean(data && (data.torrent_hash || data.lampac_gst_probe_url) &&
        String(data.url || '').indexOf('/gst/') >= 0)
}`;
      if (code.split(originalIsGst).length !== 2) {
        throw new Error("The upstream Lampa GstAudio predicate changed; review Lampac probe metadata handling");
      }
      code = code.replace(originalIsGst, patchedIsGst);

      const originalAudioIndex = "        audio: index,";
      const patchedAudioIndex = "        audio: typeof tr.index === 'number' ? tr.index : index,";
      if (code.split(originalAudioIndex).length !== 2) {
        throw new Error("The upstream Lampa GStreamer audio selector changed; review its track mapping");
      }
      code = code.replace(originalAudioIndex, patchedAudioIndex);

      const originalStart = `function start(data){
    stop()

    if(!isGst(data) || data.voiceovers || !Torserver.url()) return

    let id = SubsTorserver.fileIndex(data)

    if(id < 0) return

    let mine     = session
    let embedded = null
    let external = null

    // дорожки файла и внешние приходят отдельными запросами: показываем, когда есть оба ответа
    let ready = ()=>{
        if(mine !== session || embedded === null || external === null) return

        show(data, embedded, external, mine)
    }

    probe_net.timeout(60000)

    probe_net.silent(Torserver.url() + '/gst/' + encodeURIComponent(data.torrent_hash) + '/probe?index=' + id, (json)=>{
        if(mine !== session) return

        let probe = parseGst(json)

        embedded = probe ? probe.tracks.filter(tr=>tr.type == 'audio') : []

        ready()
    }, ()=>{
        if(mine !== session) return

        embedded = []

        ready()
    }, false, {dataType: 'json'})

    audio_net.timeout(20000)

    audio_net.silent(Torserver.url() + '/audio/' + encodeURIComponent(data.torrent_hash) + '/' + id, (json)=>{
        if(mine !== session) return

        external = Array.isArray(json) ? json.filter(Boolean) : []

        ready()
    }, ()=>{
        // старый TorrServer без /audio: остаются только дорожки файла
        if(mine !== session) return

        external = []

        ready()
    }, false, {dataType: 'json'})
}`;
      const patchedStart = `function probeAudioTracks(json){
    const probe = json && (json.probe || json);
    const rawTracks = probe && (probe.tracks || probe.Tracks);

    if(Array.isArray(rawTracks)){
        return rawTracks.filter(track=>{
            const type = String(track.type || track.Type || '').toLowerCase();
            return type === 'audio';
        }).map(track=>({
            type: 'audio',
            index: typeof track.index === 'number'
                ? track.index
                : typeof track.Index === 'number' ? track.Index : null,
            lang: track.language || track.Language || '',
            title: track.title || track.Title || '',
            channels: track.channels || track.Channels || 0,
            rate: track.rate || track.Rate || 0,
            codec: track.codec || track.Codec || track.capsName || track.CapsName || ''
        }));
    }

    const parsed = parseGst(probe);
    return parsed ? parsed.tracks.filter(track=>track.type === 'audio') : [];
}

function start(data){
    stop()

    const torrentServerUrl = Torserver.url();
    const lampacProbe = data && data.lampac_gst_probe;
    const lampacProbeUrl = data && data.lampac_gst_probe_url;
    const hasLampacProbe = Boolean(lampacProbe || lampacProbeUrl);

    if(!isGst(data) || data.voiceovers || (!torrentServerUrl && !hasLampacProbe)) return

    let id = typeof data.lampac_gst_file_index === 'number'
        ? data.lampac_gst_file_index
        : SubsTorserver.fileIndex(data);

    if(id < 0 && !hasLampacProbe) return

    let mine     = session
    let embedded = null
    let external = null

    // Дорожки файла и внешние дорожки собираются независимо; меню открывается после обоих ответов.
    let ready = ()=>{
        if(mine !== session || embedded === null || external === null) return

        show(data, embedded, external, mine)
    }

    if(lampacProbe){
        embedded = probeAudioTracks(lampacProbe);
    }
    else if(lampacProbeUrl){
        probe_net.timeout(60000)
        probe_net.silent(lampacProbeUrl, (json)=>{
            if(mine !== session) return

            embedded = probeAudioTracks(json)
            ready()
        }, ()=>{
            if(mine !== session) return

            embedded = []
            ready()
        }, false, {dataType: 'json'})
    }
    else if(torrentServerUrl){
        probe_net.timeout(60000)
        probe_net.silent(torrentServerUrl + '/gst/' + encodeURIComponent(data.torrent_hash) + '/probe?index=' + id, (json)=>{
            if(mine !== session) return

            embedded = probeAudioTracks(json)
            ready()
        }, ()=>{
            if(mine !== session) return

            embedded = []
            ready()
        }, false, {dataType: 'json'})
    }
    else{
        embedded = []
    }

    // Lampac's embedded probe describes the selected file's own tracks.
    // Do not wait for TorrServer's optional external-audio API before showing them.
    if(!hasLampacProbe && torrentServerUrl && id >= 0){
        audio_net.timeout(20000)
        audio_net.silent(torrentServerUrl + '/audio/' + encodeURIComponent(data.torrent_hash) + '/' + id, (json)=>{
            if(mine !== session) return

            external = Array.isArray(json) ? json.filter(Boolean) : []
            ready()
        }, ()=>{
            // Старый TorrServer без /audio: остаются встроенные дорожки файла.
            if(mine !== session) return

            external = []
            ready()
        }, false, {dataType: 'json'})
    }
    else{
        external = []
        ready()
    }

    if(lampacProbe){
        ready()
    }
}`;
      const count = code.split(originalStart).length - 1;
      if (count !== 1) {
        throw new Error("The upstream Lampa GStreamer start() handler changed; review the Lampac audio-probe bridge");
      }
      code = code.replace(originalStart, patchedStart);
      gstAudioTracksPatched =
        code.includes("data.lampac_gst_probe") &&
        code.includes("data.lampac_gst_probe_url") &&
        code.includes("(data.torrent_hash || data.lampac_gst_probe_url)") &&
        code.includes("!hasLampacProbe && torrentServerUrl") &&
        code.includes("typeof tr.index === 'number' ? tr.index : index");
      if (!gstAudioTracksPatched) {
        throw new Error("The Lampa in-player GStreamer audio compatibility transform was incomplete");
      }
      return { code, map: null };
    }

    if (sourceId === playerSourcePath) {
      // Lampa defaults Android devices to Android.openPlayer(), not to the final
      // fallback branch below. Route this actual default branch through our host bridge.
      // Make the Lampa per-content player selector authoritative on Android.
      // A stale runas/data.launch_player value must not silently send playback to WebView.
      const originalPlayerPreference = `    if(data.launch_player) launch_player = data.launch_player

`;
      const patchedPlayerPreference = `    if(data.launch_player) launch_player = data.launch_player

    const configuredPlayer = Storage.field(player_need);
    if (Platform.is('android') && (configuredPlayer === 'android' || configuredPlayer === 'lampa' || configuredPlayer === 'inner')) {
        launch_player = configuredPlayer;
        console.log('[Project Kino] player selector', player_need, configuredPlayer);
    }

`;
      if (code.split(originalPlayerPreference).length !== 2) {
        throw new Error("The Lampa player preference block changed; review Android player routing");
      }
      code = code.replace(originalPlayerPreference, patchedPlayerPreference);

      const upstreamAndroidLaunch = `            Android.openPlayer(data.url, data)

            listener.send('external',data)`;
      const externalAndroidLaunch = `            const dataPlaylist = Array.isArray(data.playlist) ? data.playlist : [];
            const playerPlaylist = window.Lampa && window.Lampa.PlayerPlaylist &&
                typeof window.Lampa.PlayerPlaylist.get === 'function'
                ? window.Lampa.PlayerPlaylist.get()
                : [];
            // data.playlist URLs have already passed through Torserver.toPlayUrl()
            // in upstream Android.start(); PlayerPlaylist still has provider URLs.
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
            const dataHasCurrent = dataPlaylist.some(matchesCurrentEpisode);
            const playerHasCurrent = Array.isArray(playerPlaylist) &&
                playerPlaylist.length > 1 && playerPlaylist.some(matchesCurrentEpisode);
            // Never append the current episode to an unrelated, stale playlist.
            const sourcePlaylist = dataPlaylist.length > 1 && dataHasCurrent
                ? dataPlaylist
                : playerHasCurrent
                    ? playerPlaylist
                    : dataHasCurrent
                        ? dataPlaylist
                        : [];

            // Some Lampa providers expose deferred episode URLs as functions.
            // They cannot be serialized into Android's native queue contract. Still
            // honor the selected Android player for the current, already-resolved item;
            // the native bridge will show the system chooser and mark this as one episode.
            if (sourcePlaylist.some(item => item && typeof item.url === 'function')) {
                const externalData = Object.assign({}, data, {
                    url: currentUrl,
                    playlist: [],
                    currentIndex: 0,
                    playlistDeferred: true
                });
                window.__lampaAndroidExternalPlaybackData = externalData;
                if (typeof AndroidJS !== 'undefined' &&
                    typeof AndroidJS.openExternalPlayer === 'function' &&
                    AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))) {
                    data.url = externalData.url;
                    listener.send('external', externalData);
                } else {
                    window.__lampaAndroidExternalPlaybackData = null;
                    launchInner();
                }
                if (data.launch_player) delete data.launch_player;
                return;
            }

            const sourceUsesResolvedUrls = sourcePlaylist === dataPlaylist;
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
            }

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
        code.includes("const configuredPlayer = Storage.field(player_need)") &&
        code.includes("launch_player = configuredPlayer") &&
        code.includes("AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))") &&
        code.includes("entry.sourceIndex === sourceCurrentIndex") &&
        code.includes("externalData.currentIndex = selectedIndex") &&
        code.includes("playlistDeferred: true") &&
        code.includes("playlist: []");

      // Preserve upstream Lampa fallback: selecting "Встроенный" must
      // always run the original HTML5 player and its native episode controls.
      return { code, map: null };
    }

    return null;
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

// Social/community feed is intentionally not part of this Android TV build.
// The upstream Shots plugin adds friend-feed rows and makes unauthenticated
// CUB requests at startup, so do not package either its source or compiled JS.
await rm(path.join(pluginOutputRoot, "shots"), { recursive: true, force: true });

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
const bootDiagnosticsScript = `<script>
(function () {
    function report(prefix, error, source, line, column) {
        var message = prefix + ': ' + (error && error.message ? error.message : String(error || 'unknown'));
        if (source) message += ' @ ' + source + ':' + (line || 0) + ':' + (column || 0);
        if (error && error.stack) message += '\\n' + error.stack;
        console.error('[LampaBoot] ' + message);
    }
    window.addEventListener('error', function (event) {
        report('window.error', event.error || event.message, event.filename, event.lineno, event.colno);
    }, true);
    window.addEventListener('unhandledrejection', function (event) {
        report('unhandledrejection', event.reason, '', 0, 0);
    });
})();
</script>`;
const bridgeScript = [
  '<script>window.__LAMPA_LAMPAC_URL__ = "http://127.0.0.1:9118";</script>',
  '<script src="plugins/modification.js"></script>'
].join("\n");
html = html.replace(appScriptTag, bootDiagnosticsScript + "\n" + appScriptTag + "\n" + bridgeScript);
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
    channel: updateChannel,
    appVersion: "3.4.9"
  }, null, 2),
  "utf8"
);

const appJs = await readFile(path.join(outputRoot, "app.js"));
const css = await readFile(path.join(outputRoot, "css", "app.css"));
const builtAppJs = appJs.toString("utf8");
if (builtAppJs.includes("Utils.onceInit(")) {
  throw new Error("A module still calls Utils.onceInit at top level; this can reintroduce a circular initialization crash");
}
if (builtAppJs.includes("var _uid = Utils.uid()")) {
  throw new Error("Socket must not call Utils.uid() during module evaluation; this is an eager circular-import crash");
}
const onceInitOffsets = [];
let onceInitSearchOffset = 0;
while ((onceInitSearchOffset = builtAppJs.indexOf("onceInit", onceInitSearchOffset)) >= 0) {
  onceInitOffsets.push(onceInitSearchOffset);
  onceInitSearchOffset += "onceInit".length;
}
console.log("[Lampa boot diagnostics] onceInit occurrences in built app.js:", onceInitOffsets.length);
console.log("[Lampa boot diagnostics] generated app.js line 9453:",
  builtAppJs.split(String.fromCharCode(10))[9452] || "<line absent; source is not app.js line 9453>");
const shotsPluginOutput = path.join(outputRoot, "plugins", "shots");
try {
  await readFile(path.join(shotsPluginOutput, "shots.js"));
  throw new Error("The social Shots feed must not be packaged in the Android TV build");
} catch (error) {
  if (error && error.code !== "ENOENT") throw error;
}

if (!builtAppJs.includes("AndroidJS.openExternalPlayer")) {
  throw new Error("The upstream Android player handoff is missing from the Lampa bundle");
}
if (!builtAppJs.includes("openExternalPlayer")) {
  throw new Error("The external Android player integration is missing from the Lampa bundle");
}
if (!builtAppJs.includes("__lampaAndroidExternalPlaybackData")) {
  throw new Error("The external Android playback-result session hook is missing from the Lampa bundle");
}
if (!androidExternalHandoffPatched) {
  throw new Error("The default Android player branch is not routed through the native playlist bridge");
}
if (!gstAudioTracksPatched) {
  throw new Error("The Lampac GStreamer audio track selector is not integrated with the in-player panel");
}
if (appJs.length < 100_000 || css.length < 20_000) {
  throw new Error("The built Lampa web assets appear incomplete");
}
console.log("Complete Lampa web assets: app.js=" + appJs.length + ", app.css=" + css.length);
