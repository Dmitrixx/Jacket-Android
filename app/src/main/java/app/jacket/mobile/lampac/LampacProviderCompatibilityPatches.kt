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
        {
            Serilog.Log.Warning("Aladin: viewporti metadata was not found in player HTML.");
            return null;
        }"""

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
        {
            Serilog.Log.Warning("Aladin: fileList JSON was not found in player HTML.");
            return null;
        }"""

    private const val ORIGINAL_RAW_JSON = """            string rawJson = flMatch.Groups[1].Value;"""
    private const val PATCHED_RAW_JSON =
        """            string rawJson = System.Text.RegularExpressions.Regex.Unescape(flMatch.Groups["json"].Value);"""
    private const val ORIGINAL_DIRECT_ROOT = """                var root = await httpHydra.Get<DirectRoot>(uri.ToString(), safety: true);
                if (root?.data?.file?.hlsSource != null && root.data.file.hlsSource.Count > 0)
                    data = root.data;"""
    private const val PATCHED_DIRECT_ROOT = """                var root = await httpHydra.Get<DirectRoot>(uri.ToString(), safety: true);
                if (root?.data?.file?.hlsSource != null && root.data.file.hlsSource.Count > 0)
                    data = root.data;
                else
                    Serilog.Log.Warning("Aladin: direct API returned no HLS sources; trying BNSI fallback.");"""

    private const val ORIGINAL_TOKEN_CHECK = """        if (string.IsNullOrEmpty(token))
            return null;"""
    private const val PATCHED_TOKEN_CHECK = """        if (string.IsNullOrEmpty(token))
        {
            Serilog.Log.Warning("Aladin: BNSI fallback skipped because no module token is configured.");
            return null;
        }"""

    private const val ORIGINAL_HTML_CHECK = """        if (string.IsNullOrEmpty(html))
            return null;"""
    private const val PATCHED_HTML_CHECK = """        if (string.IsNullOrEmpty(html))
        {
            Serilog.Log.Warning("Aladin: BNSI player page returned no HTML.");
            return null;
        }"""

    private const val ORIGINAL_ACT_ID_CHECK = """        if (string.IsNullOrEmpty(actId))
            return null;"""
    private const val PATCHED_ACT_ID_CHECK = """        if (string.IsNullOrEmpty(actId))
        {
            Serilog.Log.Warning("Aladin: fileList did not contain an active movie/episode id for the selected translation.");
            return null;
        }"""

    private const val ORIGINAL_FILE_LIST_CATCH = """        catch { }"""
    private const val PATCHED_FILE_LIST_CATCH = """        catch (System.Exception error)
        {
            Serilog.Log.Warning(error, "Aladin: fileList JSON could not be parsed.");
        }"""

    private const val ORIGINAL_BNSI_EMPTY = """        if (bnsiResp?.hlsSource == null || bnsiResp.hlsSource.Count == 0)
            return null;"""
    private const val PATCHED_BNSI_EMPTY = """        if (bnsiResp?.hlsSource == null || bnsiResp.hlsSource.Count == 0)
        {
            Serilog.Log.Warning("Aladin: BNSI endpoint returned no HLS sources after the Borth retry.");
            return null;
        }"""

    private const val ORIGINAL_NO_HLS = """            if (data?.file?.hlsSource == null || data.file.hlsSource.Count == 0)
                return cacheEntry.Fail("data", refresh_proxy: true);"""
    private const val PATCHED_NO_HLS = """            if (data?.file?.hlsSource == null || data.file.hlsSource.Count == 0)
            {
                Serilog.Log.Warning("Aladin: both direct API and BNSI fallback returned no HLS sources.");
                return cacheEntry.Fail("data", refresh_proxy: true);
            }"""

    data class Report(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int,
        val patchErrors: List<String> = emptyList()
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
        val patchErrors = mutableListOf<String>()

        controllers.forEach { controller ->
            try {
                val original = controller.readText(Charsets.UTF_8)
                val patched = patchAladinControllerSource(original)
                if (patched == original) {
                    alreadyPatched += 1
                } else {
                    writeAtomically(controller, patched)
                    updated += 1
                }
            } catch (error: Exception) {
                // A newer upstream Aladin source must never prevent the entire
                // Lampac server from starting. Record the incompatibility and
                // continue; the stock provider remains available for diagnosis.
                val reason = error.message
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(240)
                    ?: error.javaClass.simpleName
                patchErrors += "${controller.parentFile?.name ?: "Aladin"}: $reason"
            }
        }

        return Report(
            filesFound = controllers.size,
            updatedFiles = updated,
            alreadyPatchedFiles = alreadyPatched,
            patchErrors = patchErrors
        )
    }

    internal fun patchAladinControllerSource(source: String): String {
        // ModuleRepository extracts ZIP archives supplied by external module
        // repositories. Preserve their original line-ending style, but normalize
        // before matching so CRLF source does not look like an upstream code change.
        val lineEnding = when {
            "\\r\\n" in source -> "\\r\\n"
            '\\r' in source -> "\\r"
            else -> "\\n"
        }
        var patched = source.replace("\\r\\n", "\\n").replace('\\r', '\\n')
        patched = replaceBlock(patched, ORIGINAL_CALL, PATCHED_CALL, "HostStreamProxy")
        patched = replaceViewportBlock(patched)
        patched = replaceFileListBlock(patched)
        patched = replaceBlock(patched, ORIGINAL_RAW_JSON, PATCHED_RAW_JSON, "fileList JSON decode")
        patched = replaceOptionalBlock(patched, ORIGINAL_DIRECT_ROOT, PATCHED_DIRECT_ROOT)
        patched = replaceOptionalBlock(patched, ORIGINAL_TOKEN_CHECK, PATCHED_TOKEN_CHECK)
        patched = replaceOptionalBlock(patched, ORIGINAL_HTML_CHECK, PATCHED_HTML_CHECK)
        patched = replaceOptionalBlock(patched, ORIGINAL_ACT_ID_CHECK, PATCHED_ACT_ID_CHECK)
        patched = replaceOptionalBlock(patched, ORIGINAL_FILE_LIST_CATCH, PATCHED_FILE_LIST_CATCH)
        patched = replaceOptionalBlock(patched, ORIGINAL_BNSI_EMPTY, PATCHED_BNSI_EMPTY)
        patched = replaceOptionalBlock(patched, ORIGINAL_NO_HLS, PATCHED_NO_HLS)
        return if (lineEnding == "\\n") patched else patched.replace("\\n", lineEnding)
    }

    private fun replaceViewportBlock(source: String): String =
        replaceRequiredBlock(
            source,
            ORIGINAL_VIEWPORT,
            PATCHED_VIEWPORT,
            "viewporti parser",
            Regex(
                """(?m)^(?<indent>[ \\t]*)var\\s+vpMatch\\s*=[^;]*;\\s*if\\s*\\(\\s*!vpMatch\\.Success\\s*\\)\\s*(?:\\{\\s*return\\s+null\\s*;\\s*\\}|return\\s+null\\s*;)\\s*string\\s+viewporti\\s*=\\s*vpMatch\\.Groups\\[\\s*1\\s*]\\.Value\\s*;"""
            )
        )

    private fun replaceFileListBlock(source: String): String =
        replaceRequiredBlock(
            source,
            ORIGINAL_FILE_LIST,
            PATCHED_FILE_LIST,
            "fileList parser",
            Regex(
                """(?m)^(?<indent>[ \\t]*)var\\s+flMatch\\s*=[^;]*;\\s*if\\s*\\(\\s*!flMatch\\.Success\\s*\\)\\s*flMatch\\s*=[^;]*;\\s*if\\s*\\(\\s*!flMatch\\.Success\\s*\\)\\s*return\\s+null\\s*;"""
            )
        )

    private fun replaceRequiredBlock(
        source: String,
        original: String,
        patched: String,
        label: String,
        fallbackPattern: Regex
    ): String {
        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        val patchedCount = source.windowed(patched.length, step = 1).count { it == patched }
        require(!(originalCount > 0 && patchedCount > 0)) {
            "Исходник Aladin содержит одновременно старый и исправленный блок: $label."
        }
        require(originalCount <= 1 && patchedCount <= 1) {
            "В исходнике Aladin изменилось количество блоков: $label."
        }
        if (patchedCount == 1) return source
        if (originalCount == 1) return source.replace(original, patched)

        val matches = fallbackPattern.findAll(source).toList()
        require(matches.size == 1) {
            "Не найден единственный совместимый блок исходника Aladin: $label (найдено: ${matches.size})."
        }
        val match = matches.single()
        val indent = match.groups["indent"]?.value.orEmpty()
        val replacement = patched.lineSequence().joinToString("\\n") { line ->
            if (line.isEmpty()) line else indent + line.trimStart()
        }
        return source.replaceRange(match.range, replacement)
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

    private fun replaceOptionalBlock(source: String, original: String, patched: String): String {
        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        val patchedCount = source.windowed(patched.length, step = 1).count { it == patched }

        require(!(originalCount > 0 && patchedCount > 0)) {
            "Исходник Aladin содержит одновременно старый и диагностический блок."
        }
        require(originalCount <= 1 && patchedCount <= 1) {
            "В исходнике Aladin изменилось количество диагностических блоков."
        }
        if (patchedCount == 1 || originalCount == 0) return source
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
