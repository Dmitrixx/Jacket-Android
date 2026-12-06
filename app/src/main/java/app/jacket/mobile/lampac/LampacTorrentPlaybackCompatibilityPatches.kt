package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject

/**
 * Extends the wait windows used by PidTor and TorrServer while a torrent's
 * first pieces are being acquired. PidTor is dynamically compiled by Lampac;
 * TorrServer's controller source is updated in-place before Core starts.
 */
internal object LampacTorrentPlaybackCompatibilityPatches {
    private const val PIDTOR_SEARCH_OLD =
        "var root = await Http.Get<RootObject>(uri, timeoutSeconds: 8, textJson: true);"
    private const val PIDTOR_SEARCH_NEW =
        "var root = await Http.Get<RootObject>(uri, timeoutSeconds: 15, textJson: true);"

    private const val PIDTOR_TRACKER_OLD = "string tracker = torrent.Tracker;"
    private const val PIDTOR_TRACKER_NEW = "string tracker = torrent.Tracker ?? string.Empty;"
    private const val PIDTOR_SKIP_TRACKER_OLD = """if (tracker == "selezen")"""
    private const val PIDTOR_SKIP_TRACKER_NEW = """if (string.Equals(tracker, "selezen", StringComparison.OrdinalIgnoreCase))"""
    private const val PIDTOR_INFO_SIZE_OLD = "string mediainfo = torrent.info.sizeName ?? string.Empty;"
    private const val PIDTOR_INFO_SIZE_NEW = "string mediainfo = torrent.info?.sizeName ?? string.Empty;"
    private const val PIDTOR_INFO_VOICES_OLD = "var voices = torrent.info.voices;"
    private const val PIDTOR_INFO_VOICES_NEW = "var voices = torrent.info?.voices;"
    private const val PIDTOR_LOSTFILM_OLD = """if (torrent.Tracker.ToLower() == "lostfilm")"""
    private const val PIDTOR_LOSTFILM_NEW = """if (string.Equals(tracker, "lostfilm", StringComparison.OrdinalIgnoreCase))"""
    private const val PIDTOR_TOLOKA_OLD = """else if (torrent.Tracker.ToLower() == "toloka")"""
    private const val PIDTOR_TOLOKA_NEW = """else if (string.Equals(tracker, "toloka", StringComparison.OrdinalIgnoreCase))"""

    private val PIDTOR_REDAPI_URI_PATTERN = Regex(
        """(?m)^(?<indent>[ \t]*)string uri = .*?/api/v2\.0/indexers/all/results\?title=.*;$"""
    )

    private const val PIDTOR_RESULTS_OLD = """            torrents = movies.ToList();

            return e.Success(torrents);"""
    private const val PIDTOR_RESULTS_NEW = """            torrents = movies.ToList();

            Serilog.Log.Information(
                "PidTor: JacRed returned {ResultCount} releases for {Title}; {AcceptedCount} passed filters (min_sid={MinSeeders}, forceAll={ForceAll}).",
                results.Length, title, torrents.Count, init.min_sid, init.forceAll
            );

            return e.Success(torrents);"""

    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null || root.Results == null || root.Results.Length == 0)
            {
                // Public JacRed mirrors occasionally return an empty/invalid response
                // while one of their tracker backends is failing. Retry only known
                // public mirrors; never forward a user's private API key to another host.
                var publicHosts = new[] { "jac.black", "ru.jac.black", "jac.red", "jacred.stream", "ru.jacred.stream", "jr.maxvol.pro" };
                if (Uri.TryCreate(init.redapi, UriKind.Absolute, out var primaryApiUri) &&
                    publicHosts.Contains(primaryApiUri.Host, StringComparer.OrdinalIgnoreCase))
                {
                    var fallbackMirrors = new[]
                    {
                        new { Host = "jac.black", ApiKey = "" },
                        new { Host = "jac.red", ApiKey = "" },
                        new { Host = "jacred.stream", ApiKey = "pp" },
                        new { Host = "jr.maxvol.pro", ApiKey = "" }
                    };

                    foreach (var mirror in fallbackMirrors)
                    {
                        if (string.Equals(primaryApiUri.Host, mirror.Host, StringComparison.OrdinalIgnoreCase))
                            continue;

                        var fallbackAddress = new UriBuilder(new Uri(uri))
                        {
                            Scheme = "https",
                            Host = mirror.Host,
                            Port = -1
                        };
                        var fallbackQuery = HttpUtility.ParseQueryString(fallbackAddress.Query);
                        fallbackQuery["apikey"] = mirror.ApiKey;
                        fallbackAddress.Query = fallbackQuery.ToString();

                        var fallbackRoot = await Http.Get<RootObject>(
                            fallbackAddress.Uri.ToString(), timeoutSeconds: 15, textJson: true);
                        if (fallbackRoot?.Results != null)
                            root = fallbackRoot;

                        if (root?.Results?.Length > 0)
                        {
                            Serilog.Log.Information(
                                "PidTor: JacRed fallback {Mirror} returned {ResultCount} releases for {Title}.",
                                mirror.Host, root.Results.Length, title
                            );
                            break;
                        }
                    }
                }
            }
            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; search is retryable.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; search is retryable.");
                return e.Fail("jacred:results");
            }
            if (root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""

    private const val PIDTOR_ADD_PUBLIC_OLD = "timeoutSeconds: 15, headers: ts.header"
    private const val PIDTOR_ADD_PUBLIC_NEW = "timeoutSeconds: 30, headers: ts.header"
    private val PIDTOR_ADD_AUTH_OLD = Regex(
        """timeoutSeconds:\s*15,(\s*headers:\s*HeadersModel\.Init\()"""
    )
    private val PIDTOR_ADD_AUTH_NEW = Regex(
        """timeoutSeconds:\s*30,(\s*headers:\s*HeadersModel\.Init\()"""
    )

    private const val PIDTOR_STAT_OLD = "timeoutSeconds: 20, headers: ts.header"
    private const val PIDTOR_STAT_NEW = "timeoutSeconds: 45, headers: ts.header"

    private const val PIDTOR_HLS_OLD = "TimeSpan.FromSeconds(60).TotalMilliseconds"
    private const val PIDTOR_HLS_NEW = "TimeSpan.FromSeconds(120).TotalMilliseconds"

    private const val TORRSERVER_TIMEOUT_OLD = "Timeout = TimeSpan.FromSeconds(30)"
    private const val TORRSERVER_TIMEOUT_NEW = "Timeout = TimeSpan.FromSeconds(120)"

    data class Report(
        val pidTorFilesFound: Int,
        val pidTorFilesUpdated: Int,
        val pidTorFilesAlreadyPatched: Int,
        val torrServerFilesFound: Int,
        val torrServerFilesUpdated: Int,
        val torrServerFilesAlreadyPatched: Int,
        val settingsFilesFound: Int,
        val settingsFilesUpdated: Int,
        val settingsFilesUnchanged: Int
    ) {
        val updatedFiles: Int
            get() = pidTorFilesUpdated + torrServerFilesUpdated + settingsFilesUpdated
    }

    fun apply(serverDirectory: File): Report {
        val roots = listOf(
            File(serverDirectory, "module"),
            File(serverDirectory, "mods")
        ).filter { it.isDirectory }

        fun findControllers(moduleName: String): List<File> =
            roots.flatMap { root ->
                root.walkTopDown()
                    .maxDepth(5)
                    .filter { file ->
                        file.isFile &&
                            file.name == "Controller.cs" &&
                            file.parentFile?.name?.equals(moduleName, ignoreCase = true) == true
                    }
                    .toList()
            }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        fun patchFiles(files: List<File>, transform: (String) -> String): Pair<Int, Int> {
            var updated = 0
            var alreadyPatched = 0
            files.forEach { file ->
                val original = file.readText(Charsets.UTF_8)
                val patched = transform(original)
                if (patched == original) {
                    alreadyPatched += 1
                } else {
                    writeAtomically(file, patched)
                    updated += 1
                }
            }
            return updated to alreadyPatched
        }

        val pidTorFiles = findControllers("PidTor")
        val (pidTorUpdated, pidTorAlready) = patchFiles(pidTorFiles, ::patchPidTorController)

        val torrServerFiles = findControllers("TorrServer")
        val (torrServerUpdated, torrServerAlready) =
            patchFiles(torrServerFiles, ::patchTorrServerController)

        // Patch both the module template (used on a first install) and the
        // user's existing data copy. Only the old bundled 83% value is migrated.
        val settingsFiles = (
            roots.map { File(it, "TorrServer/settings.json") } +
                File(serverDirectory, "data/ts/settings.json")
            ).filter { it.isFile }
            .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        var settingsUpdated = 0
        var settingsUnchanged = 0
        settingsFiles.forEach { settingsFile ->
            val original = settingsFile.readText(Charsets.UTF_8)
            val patched = patchTorrServerSettingsJson(original)
            if (patched != original) {
                writeAtomically(settingsFile, patched)
                settingsUpdated += 1
            } else {
                settingsUnchanged += 1
            }
        }

        return Report(
            pidTorFilesFound = pidTorFiles.size,
            pidTorFilesUpdated = pidTorUpdated,
            pidTorFilesAlreadyPatched = pidTorAlready,
            torrServerFilesFound = torrServerFiles.size,
            torrServerFilesUpdated = torrServerUpdated,
            torrServerFilesAlreadyPatched = torrServerAlready,
            settingsFilesFound = settingsFiles.size,
            settingsFilesUpdated = settingsUpdated,
            settingsFilesUnchanged = settingsUnchanged
        )
    }

    data class PidTorReport(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int,
        val patchErrors: List<String> = emptyList()
    )

    /**
     * ModuleRepository.UpdateModules can replace the PidTor controller after
     * the pre-start compatibility patch. Reapply it to the synchronized source.
     */
    fun applyPidTorAfterModuleSync(serverDirectory: File): PidTorReport {
        val roots = listOf(
            File(serverDirectory, "module"),
            File(serverDirectory, "mods")
        ).filter { it.isDirectory }

        val controllers = roots.flatMap { root ->
            root.walkTopDown()
                .maxDepth(5)
                .filter { file ->
                    file.isFile &&
                        file.name == "Controller.cs" &&
                        file.parentFile?.name?.equals("PidTor", ignoreCase = true) == true
                }
                .toList()
        }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        var updated = 0
        var alreadyPatched = 0
        val errors = mutableListOf<String>()
        controllers.forEach { controller ->
            try {
                val original = controller.readText(Charsets.UTF_8)
                val patched = patchPidTorController(original)
                if (patched == original) {
                    alreadyPatched += 1
                } else {
                    writeAtomically(controller, patched)
                    updated += 1
                }
            } catch (error: Exception) {
                val reason = error.message?.replace(Regex("\\s+"), " ")?.take(200)
                    ?: error.javaClass.simpleName
                errors += "${controller.relativeTo(serverDirectory).invariantSeparatorsPath}: $reason"
            }
        }

        return PidTorReport(
            filesFound = controllers.size,
            updatedFiles = updated,
            alreadyPatchedFiles = alreadyPatched,
            patchErrors = errors
        )
    }

    private fun patchPidTorRedApi(source: String): String {
        if (source.contains("""init.redapi = "https://jac.black";""")) return source

        val matches = PIDTOR_REDAPI_URI_PATTERN.findAll(source).toList()
        require(matches.size == 1) {
            "Не найден единственный адрес JacRed в исходнике PidTor."
        }
        val indent = matches.single().groups["indent"]?.value.orEmpty()
        val insertion = buildString {
            append(indent).append("if (string.IsNullOrWhiteSpace(init.redapi) ||\n")
            append(indent).append("    string.Equals(init.redapi.TrimEnd('/'), \"http://jac.red\", StringComparison.OrdinalIgnoreCase))\n")
            append(indent).append("    init.redapi = \"https://jac.black\";\n")
        }
        return source.replaceRange(matches.single().range.first, matches.single().range.first, insertion)
    }

    internal fun patchPidTorController(source: String): String {
        var result = source
        result = patchPidTorRedApi(result)
        result = replaceExact(
            result,
            PIDTOR_ADD_PUBLIC_OLD,
            PIDTOR_ADD_PUBLIC_NEW,
            "TorrServer public add timeout",
            1
        )
        result = replaceRegexExact(
            result,
            PIDTOR_ADD_AUTH_OLD,
            PIDTOR_ADD_AUTH_NEW,
            "TorrServer authenticated add timeout",
            1
        )
        result = replaceExact(result, PIDTOR_SEARCH_OLD, PIDTOR_SEARCH_NEW, "JacRed search timeout", 1)
        result = replaceExact(result, PIDTOR_TRACKER_OLD, PIDTOR_TRACKER_NEW, "PidTor null tracker guard", 1)
        result = replaceExact(result, PIDTOR_SKIP_TRACKER_OLD, PIDTOR_SKIP_TRACKER_NEW, "PidTor case-insensitive tracker check", 1)
        result = replaceExact(result, PIDTOR_INFO_SIZE_OLD, PIDTOR_INFO_SIZE_NEW, "PidTor nullable info size guard", 1)
        result = replaceExact(result, PIDTOR_INFO_VOICES_OLD, PIDTOR_INFO_VOICES_NEW, "PidTor nullable info voices guard", 1)
        result = replaceExact(result, PIDTOR_LOSTFILM_OLD, PIDTOR_LOSTFILM_NEW, "PidTor LostFilm tracker guard", 1)
        result = replaceExact(result, PIDTOR_TOLOKA_OLD, PIDTOR_TOLOKA_NEW, "PidTor Toloka tracker guard", 1)
        result = replaceExact(result, PIDTOR_RESULTS_OLD, PIDTOR_RESULTS_NEW, "PidTor filter diagnostics", 1)
        result = replaceExact(
            result,
            PIDTOR_EMPTY_RESULTS_OLD,
            PIDTOR_EMPTY_RESULTS_NEW,
            "JacRed failed-response cache handling",
            1
        )
        result = replaceExact(result, PIDTOR_STAT_OLD, PIDTOR_STAT_NEW, "TorrServer stat timeout", 1)
        result = replaceExact(result, PIDTOR_HLS_OLD, PIDTOR_HLS_NEW, "HLS manifest timeout", 2)
        return result
    }

    internal fun patchTorrServerController(source: String): String =
        replaceExact(
            source,
            TORRSERVER_TIMEOUT_OLD,
            TORRSERVER_TIMEOUT_NEW,
            "TorrServer HTTP header timeout",
            1
        )

    /**
     * The old bundled settings shipped with an 83% read-ahead value. Move only
     * that exact stock default to the current 95% default. Keep PreloadCache,
     * ResponsiveMode, cache size and every other user setting unchanged.
     */
    internal fun patchTorrServerSettingsJson(source: String): String {
        val config = runCatching { JSONObject(source) }.getOrNull() ?: return source
        val bitTorr = config.optJSONObject("BitTorr") ?: return source
        if (bitTorr.optInt("ReaderReadAHead", -1) != 83) return source
        bitTorr.put("ReaderReadAHead", 95)
        return config.toString(2)
    }

    private fun replaceRegexExact(
        source: String,
        original: Regex,
        patched: Regex,
        label: String,
        expectedCount: Int
    ): String {
        val oldMatches = original.findAll(source).toList()
        val newMatches = patched.findAll(source).toList()
        require(oldMatches.size <= expectedCount && newMatches.size <= expectedCount) {
            "Изменилось количество точек патча: $label."
        }
        require(oldMatches.size + newMatches.size == expectedCount) {
            "Не найдены все ожидаемые точки патча: $label (ожидалось $expectedCount)."
        }
        return if (oldMatches.isEmpty()) source else original.replace(source) { match ->
            "timeoutSeconds: 30," + match.groupValues[1]
        }
    }

    private fun replaceExact(
        source: String,
        original: String,
        patched: String,
        label: String,
        expectedCount: Int
    ): String {
        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        val patchedCount = source.windowed(patched.length, step = 1).count { it == patched }

        require(!(originalCount > 0 && patchedCount > 0)) {
            "Исходник содержит старый и новый вариант одновременно: $label."
        }
        require(originalCount in 0..expectedCount && patchedCount in 0..expectedCount) {
            "Изменилось количество точек патча: $label."
        }
        require(originalCount + patchedCount == expectedCount) {
            "Не найдены все ожидаемые точки патча: $label (ожидалось $expectedCount)."
        }
        return if (originalCount == 0) source else source.replace(original, patched)
    }

    private fun writeAtomically(target: File, content: String) {
        val temporary = File(target.parentFile, target.name + ".lampa-tmp")
        try {
            temporary.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(target)) {
                    throw IOException("Не удалось атомарно обновить ${target.name}")
                }
            }
        } finally {
            temporary.delete()
        }
    }
}
