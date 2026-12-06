import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { Script } from "node:vm";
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

// Project-specific fixes live in the vendored source files; the build verifies them.
const playerSourcePath = path.join(sourceRoot, "src", "interaction", "player.js").replace(/\\/g, "/");
const gstAudioSourcePath = path.join(sourceRoot, "src", "interaction", "player", "gst_audio.js").replace(/\\/g, "/");
let androidExternalHandoffPatched = false;
let gstAudioTracksPatched = false;

// Android compatibility is maintained in the vendored Lampa source itself.
// This Rollup plugin is deliberately verification-only: it fails the build if
// an upstream refresh accidentally removes one of the project-owned fixes.
const embeddedAndroidShellCompatibility = {
  name: "lampa-android-shell-compatibility-source-verifier",
  transform(code, id) {
    const sourceId = id.split("?")[0].replace(/\\/g, "/");

    if (sourceId === gstAudioSourcePath) {
      const required = [
        "function probeAudioTracks(json)",
        "data.lampac_gst_probe",
        "data.lampac_gst_probe_url",
        "typeof tr.index === 'number' ? tr.index : index",
        "!hasLampacProbe && torrentServerUrl"
      ];
      const missing = required.filter(marker => !code.includes(marker));
      if (missing.length) {
        throw new Error("Lampa GStreamer source fixes are missing: " + missing.join(", "));
      }
      gstAudioTracksPatched = true;
    }

    if (sourceId === playerSourcePath) {
      const required = [
        "const configuredPlayer = Storage.field(player_need)",
        "AndroidJS.openExternalPlayer(externalData.url, JSON.stringify(externalData))",
        "entry.sourceIndex === sourceCurrentIndex",
        "externalData.currentIndex = selectedIndex",
        "playlistDeferred: true",
        "data.playlist = externalData.playlist"
      ];
      const missing = required.filter(marker => !code.includes(marker));
      if (missing.length) {
        throw new Error("Lampa Android player source fixes are missing: " + missing.join(", "));
      }
      androidExternalHandoffPatched = true;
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

function validateInlineJavaScript(html, sourceName) {
  const classicTypes = new Set([
    "text/javascript",
    "application/javascript",
    "text/ecmascript",
    "application/ecmascript"
  ]);
  let validated = 0;
  const scriptPattern = /<script\b([^>]*)>([\s\S]*?)<\/script\s*>/gi;
  for (const match of html.matchAll(scriptPattern)) {
    const attributes = match[1] || "";
    const typeMatch = /\btype\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i.exec(attributes);
    const type = (typeMatch?.[1] || typeMatch?.[2] || typeMatch?.[3] || "").trim().toLowerCase();
    if (type && !classicTypes.has(type)) continue;

    const source = match[2] || "";
    if (!source.trim()) continue;
    validated += 1;
    try {
      new Script(source, { filename: sourceName + "#inline-script-" + validated });
    } catch (error) {
      throw new Error(
        sourceName + " contains invalid inline JavaScript in script #" +
        validated + ": " + (error && error.message ? error.message : String(error))
      );
    }
  }
  return validated;
}

const appScriptTag = '<script src="app.js"></script>';
if (!html.includes(appScriptTag)) {
  throw new Error("The upstream Lampa index no longer has the expected app.js entry point");
}
const bootDiagnosticsScript = `<script>
(function () {
    function describeTarget(target) {
        if (!target || target === window) return '';
        var details = [];
        if (target.tagName) details.push(String(target.tagName).toLowerCase());
        if (target.id) details.push('#' + target.id);
        if (target.src) details.push('src=' + target.src);
        if (target.href) details.push('href=' + target.href);
        return details.join(' ');
    }
    function report(prefix, error, source, line, column, target) {
        var details = [];
        if (error && typeof error === 'object') {
            if (error.name) details.push('name=' + error.name);
            if (error.message) details.push('message=' + error.message);
            if (error.stack) details.push('stack=' + String(error.stack).slice(0, 4000));
        } else if (error !== undefined && error !== null) {
            details.push('message=' + String(error));
        }
        var targetInfo = describeTarget(target);
        if (targetInfo) details.push('target=' + targetInfo);
        if (source) details.push('source=' + source + ':' + (line || 0) + ':' + (column || 0));
        if (!details.length) details.push('exception details unavailable');
        console.error('[LampaBoot] ' + prefix + ': ' + details.join(' | '));

        // A standalone Lampa web update can be complete but still contain a
        // syntactically invalid inline script. Retry once with the APK bundle.
        var syntaxFailure = (error && typeof error === 'object' && error.name === 'SyntaxError') ||
            String(error || '').indexOf('SyntaxError') >= 0;
        var localIndex = typeof source === 'string' &&
            source.indexOf('http://127.0.0.1:9118/app/index.html') === 0;
        if (syntaxFailure && localIndex && window.AndroidJS &&
            typeof AndroidJS.useBundledLampaAssets === 'function') {
            var fallbackActivated = false;
            try {
                fallbackActivated = AndroidJS.useBundledLampaAssets() === true;
            } catch (fallbackError) {
                console.warn('[LampaBoot] Could not activate bundled Lampa assets');
            }
            if (fallbackActivated) {
                window.setTimeout(function () {
                    window.location.replace('/app/index.html?bundled-fallback=1');
                }, 0);
            }
        }
    }
    window.addEventListener('error', function (event) {
        report(
            'window.error',
            event.error || event.message,
            event.filename,
            event.lineno,
            event.colno,
            event.target
        );
    }, true);
    window.addEventListener('unhandledrejection', function (event) {
        report('unhandledrejection', event.reason, '', 0, 0, null);
    });
})();
</script>`;
const bridgeScript = [
  '<script>window.__LAMPA_LAMPAC_URL__ = "http://127.0.0.1:9118";</script>',
  '<script src="plugins/modification.js"></script>'
].join("\n");
html = html.replace(appScriptTag, bootDiagnosticsScript + "\n" + appScriptTag + "\n" + bridgeScript);
const validatedInlineScripts = validateInlineJavaScript(html, "generated Lampa index.html");
console.log("[Lampa boot diagnostics] validated inline JavaScript blocks:", validatedInlineScripts);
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
