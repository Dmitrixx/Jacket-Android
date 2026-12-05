package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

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

    private const val PIDTOR_ADD_OLD = "timeoutSeconds: 15,"
    private const val PIDTOR_ADD_NEW = "timeoutSeconds: 30,"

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
        val torrServerFilesAlreadyPatched: Int
    ) {
        val updatedFiles: Int get() = pidTorFilesUpdated + torrServerFilesUpdated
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

        return Report(
            pidTorFilesFound = pidTorFiles.size,
            pidTorFilesUpdated = pidTorUpdated,
            pidTorFilesAlreadyPatched = pidTorAlready,
            torrServerFilesFound = torrServerFiles.size,
            torrServerFilesUpdated = torrServerUpdated,
            torrServerFilesAlreadyPatched = torrServerAlready
        )
    }

    internal fun patchPidTorController(source: String): String {
        var result = source
        result = replaceExact(result, PIDTOR_SEARCH_OLD, PIDTOR_SEARCH_NEW, "JacRed search timeout", 1)
        result = replaceExact(result, PIDTOR_ADD_OLD, PIDTOR_ADD_NEW, "TorrServer add timeout", 2)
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

    private fun replaceExact(
        source: String,
        original: String,
        patched: String,
        label: String,
        expectedCount: Int
    ): String {
        val originalCount = source.windowed(original.length).count { it == original }
        val patchedCount = source.windowed(patched.length).count { it == patched }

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
                    throw IOException("Не удалось атомарно обновить \${target.name}")
                }
            }
        } finally {
            temporary.delete()
        }
    }
}
