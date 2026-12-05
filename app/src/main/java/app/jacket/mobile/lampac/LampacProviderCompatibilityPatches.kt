package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Compatibility fixes for the dynamically compiled Aladin module bundled with Lampac.
 *
 * Aladin's HLS links can contain long Accepts-Controls values; forceMd5 keeps
 * those values server-side. The upstream player markup also changes attribute
 * order and JS string quoting, so its viewporti/fileList extraction must be
 * tolerant of both supported HTML/JS forms.
 */
internal object LampacProviderCompatibilityPatches {
    private const val ORIGINAL_CALL =
        "HostStreamProxy(file, headers: streamHeaders, force_streamproxy: true)"
    private const val PATCHED_CALL =
        "HostStreamProxy(file, headers: streamHeaders, force_streamproxy: true, forceMd5: true)"

    private const val ORIGINAL_VIEWPORT = """        var vpMatch = System.Text.RegularExpressions.Regex.Match(html, @"name=[""']viewporti[""']\s+content=[""']([^""']+)[""']");
        if (!vpMatch.Success)
            return null;
        string viewporti = vpMatch.Groups[1].Value;"""

    private const val PATCHED_VIEWPORT = """        string viewporti = null;
        foreach (System.Text.RegularExpressions.Match metaTag in System.Text.RegularExpressions.Regex.Matches(
            html,
            @"<meta\b[^>]*>",
            System.Text.RegularExpressions.RegexOptions.IgnoreCase |
                System.Text.RegularExpressions.RegexOptions.Singleline))
        {
            string metaText = metaTag.Value;
            var metaName = System.Text.RegularExpressions.Regex.Match(
                metaText, @"\bname\s*=\s*[""']viewporti[""']",
                System.Text.RegularExpressions.RegexOptions.IgnoreCase);
            var metaContent = System.Text.RegularExpressions.Regex.Match(
                metaText, @"\bcontent\s*=\s*[""']([^""']+)[""']",
                System.Text.RegularExpressions.RegexOptions.IgnoreCase);
            if (metaName.Success && metaContent.Success)
            {
                viewporti = System.Net.WebUtility.HtmlDecode(metaContent.Groups[1].Value);
                break;
            }
        }
        if (string.IsNullOrWhiteSpace(viewporti))
            return null;"""

    private const val ORIGINAL_FILE_LIST = """        var flMatch = System.Text.RegularExpressions.Regex.Match(html, @"fileList\s*=\s*JSON\.parse\('([^']+)'\);");
        if (!flMatch.Success)
            flMatch = System.Text.RegularExpressions.Regex.Match(html, @"fileList\s*=\s*JSON\.parse\(""([^""]+)""\);");
        if (!flMatch.Success)
            return null;"""

    private const val PATCHED_FILE_LIST = """        var flMatch = System.Text.RegularExpressions.Regex.Match(
            html,
            @"(?:window\.)?fileList\s*=\s*JSON\.parse\(\s*(?<quote>['""])(?<json>(?:\\.|(?!\k<quote>).)*)\k<quote>\s*\)\s*;?",
            System.Text.RegularExpressions.RegexOptions.Singleline);
        if (!flMatch.Success)
            return null;"""

    private const val ORIGINAL_RAW_JSON = """            string rawJson = flMatch.Groups[1].Value;"""
    private const val PATCHED_RAW_JSON =
        """            string rawJson = System.Text.RegularExpressions.Regex.Unescape(flMatch.Groups["json"].Value);"""

    data class Report(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int
    )

    fun apply(serverDirectory: File): Report {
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
                        file.parentFile?.name?.equals("Aladin", ignoreCase = true) == true
                }
                .toList()
        }.distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        var updated = 0
        var alreadyPatched = 0

        controllers.forEach { controller ->
            val original = controller.readText(Charsets.UTF_8)
            val patched = patchAladinControllerSource(original)
            if (patched == original) {
                alreadyPatched += 1
            } else {
                writeAtomically(controller, patched)
                updated += 1
            }
        }

        return Report(
            filesFound = controllers.size,
            updatedFiles = updated,
            alreadyPatchedFiles = alreadyPatched
        )
    }

    internal fun patchAladinControllerSource(source: String): String {
        var patched = source
        patched = replaceBlock(patched, ORIGINAL_CALL, PATCHED_CALL, "HostStreamProxy")
        patched = replaceBlock(patched, ORIGINAL_VIEWPORT, PATCHED_VIEWPORT, "viewporti parser")
        patched = replaceBlock(patched, ORIGINAL_FILE_LIST, PATCHED_FILE_LIST, "fileList parser")
        patched = replaceBlock(patched, ORIGINAL_RAW_JSON, PATCHED_RAW_JSON, "fileList JSON decode")
        return patched
    }

    private fun replaceBlock(source: String, original: String, patched: String, label: String): String {
        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        val patchedCount = source.windowed(patched.length, step = 1).count { it == patched }

        require(!(originalCount > 0 && patchedCount > 0)) {
            "Исходник Aladin содержит одновременно старый и исправленный блок: $label."
        }
        require(originalCount <= 1 && patchedCount <= 1) {
            "В исходнике Aladin изменилось количество блоков: $label."
        }
        if (patchedCount == 1) return source

        require(originalCount == 1) {
            "Не найден ожидаемый блок исходника Aladin: $label."
        }
        return source.replace(original, patched)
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
                    throw IOException("Не удалось атомарно обновить исходник Aladin")
                }
            }
        } finally {
            temporary.delete()
        }
    }
}
