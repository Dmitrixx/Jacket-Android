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
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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
     * Reapply only the PidTor controller patch after Lampac has synchronized
     * its remote module repository. That update can replace the controller
     * patched before Core starts, restoring the short upstream JacRed timeout.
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
                val reason = error.message
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(200)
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

        val uriPrefix = Regex("""(?m)^(?<indent>[ \\t]*)string uri = """)
        val matches = uriPrefix.findAll(source).filter { match ->
            source.startsWith('
        var result = source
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
        result = patchPidTorRedApi(result)
        result = replaceExact(result, PIDTOR_SEARCH_OLD, PIDTOR_SEARCH_NEW, "JacRed search timeout", 1)
        result = replaceExact(
            result,
            PIDTOR_EMPTY_RESULTS_OLD,
            PIDTOR_EMPTY_RESULTS_NEW,
            "JacRed failed-response cache handling",
            1
        )
        result = replaceExact(result, PIDTOR_STAT_OLD, PIDTOR_STAT_NEW, "TorrServer stat timeout", 1)
        result = replaceExact(result, PIDTOR_HLS_OLD, PIDTOR_HLS_NEW, "HLS manifest timeout", 2)
        result = replaceExact(result, PIDTOR_RESULTS_OLD, PIDTOR_RESULTS_NEW, "PidTor filter diagnostics", 1)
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
}{init.redapi}/api/v2.0/indexers/all/results?title=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{HttpUtility.UrlEncode(title)}&title_original=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{HttpUtility.UrlEncode(original_title)}&year=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{year}&is_serial=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{(original_language == "ja" ? 5 : (serial + 1))}&apikey=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{init.apikey}";

            var root = await Http.Get<RootObject>(uri, timeoutSeconds: 8, textJson: true);"""
    private const val PIDTOR_QUERY_NEW = """            var redapiHosts = new List<string>();
            string configuredRedApi = init.redapi?.Trim().TrimEnd('/');
            if (!string.IsNullOrEmpty(configuredRedApi) &&
                !string.Equals(configuredRedApi, "http://jac.red", StringComparison.OrdinalIgnoreCase))
                redapiHosts.Add(configuredRedApi);

            if (!redapiHosts.Any(api => string.Equals(api, "https://jac.black", StringComparison.OrdinalIgnoreCase)))
                redapiHosts.Add("https://jac.black");

            if (!string.IsNullOrEmpty(configuredRedApi) &&
                !redapiHosts.Any(api => string.Equals(api, configuredRedApi, StringComparison.OrdinalIgnoreCase)))
                redapiHosts.Add(configuredRedApi);

            RootObject root = null;
            foreach (string redapi in redapiHosts)
            {
                string uri = redapi + "/api/v2.0/indexers/all/results?title=" +
                    HttpUtility.UrlEncode(title) + "&title_original=" +
                    HttpUtility.UrlEncode(original_title) + "&year=" + year +
                    "&is_serial=" + (original_language == "ja" ? 5 : (serial + 1)) +
                    "&apikey=" + init.apikey;

                try
                {
                    var candidate = await Http.Get<RootObject>(uri, timeoutSeconds: 15, textJson: true);
                    if (candidate?.Results != null)
                    {
                        root = candidate;
                        if (candidate.Results.Length > 0)
                            break;
                    }
                }
                catch (Exception error)
                {
                    Serilog.Log.Warning(error, "PidTor: JacRed request failed at {RedApi}; trying the next endpoint.", redapi);
                }
            }"""

    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
 + "{init.redapi}/api/v2.0/indexers/all/results?title=", match.range.last + 1)
        }.toList()
        require(matches.size == 1) {
            "Не найден единственный стандартный адрес JacRed в исходнике PidTor."
        }

        val indent = matches.single().groups["indent"]?.value.orEmpty()
        val insertion = buildString {
            append(indent).append("if (string.IsNullOrWhiteSpace(init.redapi) ||\\n")
            append(indent).append("    string.Equals(init.redapi.TrimEnd('/'), \\"http://jac.red\\", StringComparison.OrdinalIgnoreCase))\\n")
            append(indent).append("    init.redapi = \\"https://jac.black\\";\\n")
        }
        return source.replaceRange(matches.single().range.first, matches.single().range.first, insertion)
    }

    internal fun patchPidTorController(source: String): String {
        var result = source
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
        result = patchPidTorRedApi(result)
        result = replaceExact(result, PIDTOR_SEARCH_OLD, PIDTOR_SEARCH_NEW, "JacRed search timeout", 1)
        result = replaceExact(
            result,
            PIDTOR_EMPTY_RESULTS_OLD,
            PIDTOR_EMPTY_RESULTS_NEW,
            "JacRed failed-response cache handling",
            1
        )
        result = replaceExact(result, PIDTOR_STAT_OLD, PIDTOR_STAT_NEW, "TorrServer stat timeout", 1)
        result = replaceExact(result, PIDTOR_HLS_OLD, PIDTOR_HLS_NEW, "HLS manifest timeout", 2)
        result = replaceExact(result, PIDTOR_RESULTS_OLD, PIDTOR_RESULTS_NEW, "PidTor filter diagnostics", 1)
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
}{init.redapi}/api/v2.0/indexers/all/results?title=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{HttpUtility.UrlEncode(title)}&title_original=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{HttpUtility.UrlEncode(original_title)}&year=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{year}&is_serial=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{(original_language == "ja" ? 5 : (serial + 1))}&apikey=${'
    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
}{init.apikey}";

            var root = await Http.Get<RootObject>(uri, timeoutSeconds: 8, textJson: true);"""
    private const val PIDTOR_QUERY_NEW = """            var redapiHosts = new List<string>();
            string configuredRedApi = init.redapi?.Trim().TrimEnd('/');
            if (!string.IsNullOrEmpty(configuredRedApi) &&
                !string.Equals(configuredRedApi, "http://jac.red", StringComparison.OrdinalIgnoreCase))
                redapiHosts.Add(configuredRedApi);

            if (!redapiHosts.Any(api => string.Equals(api, "https://jac.black", StringComparison.OrdinalIgnoreCase)))
                redapiHosts.Add("https://jac.black");

            if (!string.IsNullOrEmpty(configuredRedApi) &&
                !redapiHosts.Any(api => string.Equals(api, configuredRedApi, StringComparison.OrdinalIgnoreCase)))
                redapiHosts.Add(configuredRedApi);

            RootObject root = null;
            foreach (string redapi in redapiHosts)
            {
                string uri = redapi + "/api/v2.0/indexers/all/results?title=" +
                    HttpUtility.UrlEncode(title) + "&title_original=" +
                    HttpUtility.UrlEncode(original_title) + "&year=" + year +
                    "&is_serial=" + (original_language == "ja" ? 5 : (serial + 1)) +
                    "&apikey=" + init.apikey;

                try
                {
                    var candidate = await Http.Get<RootObject>(uri, timeoutSeconds: 15, textJson: true);
                    if (candidate?.Results != null)
                    {
                        root = candidate;
                        if (candidate.Results.Length > 0)
                            break;
                    }
                }
                catch (Exception error)
                {
                    Serilog.Log.Warning(error, "PidTor: JacRed request failed at {RedApi}; trying the next endpoint.", redapi);
                }
            }"""

    // A failed upstream request may deserialize as null. Do not cache that as a
    // successful empty search for 40 minutes; only a valid Results: [] is empty.
    private const val PIDTOR_EMPTY_RESULTS_OLD = """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());"""
    private const val PIDTOR_EMPTY_RESULTS_NEW = """            if (root == null)
            {
                Serilog.Log.Warning("PidTor: JacRed returned no valid response; not caching it as an empty search.");
                return e.Fail("jacred:response");
            }
            if (root.Results == null)
            {
                Serilog.Log.Warning("PidTor: JacRed response has no Results array; not caching it as an empty search.");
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

    internal fun patchPidTorController(source: String): String {
        var result = source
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
