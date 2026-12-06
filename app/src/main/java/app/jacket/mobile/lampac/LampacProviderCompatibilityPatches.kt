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
    private const val ALADIN_PARSER_MARKER =
        "// Jacket Android: viewporti and fileList parser are replaced as one scope"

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
                val result = patchAladinControllerSourceDetailed(original)
                result.errors.forEach { error ->
                    patchErrors += "${controller.relativeTo(serverDirectory).invariantSeparatorsPath}: $error"
                }
                if (result.content == original) {
                    if (result.errors.isEmpty()) alreadyPatched += 1
                } else {
                    writeAtomically(controller, result.content)
                    updated += 1
                }
            } catch (error: Exception) {
                // File access failures must never prevent the entire Lampac
                // server from starting.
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
        val result = patchAladinControllerSourceDetailed(source)
        require(result.errors.isEmpty()) {
            result.errors.joinToString("; ")
        }
        return result.content
    }

    private data class SourcePatchResult(
        val content: String,
        val errors: List<String>
    )

    private fun patchAladinControllerSourceDetailed(source: String): SourcePatchResult {
        // ModuleRepository extracts ZIP archives supplied by external module
        // repositories. Preserve their original line-ending style, but normalize
        // before matching so CRLF source does not look like an upstream code change.
        val lineEnding = when {
            "\r\n" in source -> "\r\n"
            '\r' in source -> "\r"
            else -> "\n"
        }
        var patched = source.replace("\r\n", "\n").replace('\r', '\n')
        val errors = mutableListOf<String>()

        fun attempt(label: String, action: (String) -> String) {
            try {
                patched = action(patched)
            } catch (error: Exception) {
                val reason = error.message
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(200)
                    ?: error.javaClass.simpleName
                errors += "$label: $reason"
            }
        }

        // Apply each compatibility fix independently. A formatting change in one
        // parser must not prevent the compact stream-proxy fix or the other parser
        // from being applied to the same module source.
        attempt("HostStreamProxy") {
            replaceBlock(it, ORIGINAL_CALL, PATCHED_CALL, "HostStreamProxy")
        }
        attempt("viewporti/fileList parser") {
            replaceCombinedAladinParser(it) ?: replaceViewportBlock(it)
        }
        attempt("fileList parser") {
            if (it.contains(ALADIN_PARSER_MARKER)) it else replaceFileListBlock(it)
        }
        attempt("fileList JSON decode") {
            replaceBlock(it, ORIGINAL_RAW_JSON, PATCHED_RAW_JSON, "fileList JSON decode")
        }
        attempt("direct API diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_DIRECT_ROOT, PATCHED_DIRECT_ROOT)
        }
        attempt("BNSI token diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_TOKEN_CHECK, PATCHED_TOKEN_CHECK)
        }
        attempt("BNSI page diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_HTML_CHECK, PATCHED_HTML_CHECK)
        }
        attempt("BNSI file id diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_ACT_ID_CHECK, PATCHED_ACT_ID_CHECK)
        }
        attempt("BNSI JSON diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_FILE_LIST_CATCH, PATCHED_FILE_LIST_CATCH)
        }
        attempt("BNSI HLS diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_BNSI_EMPTY, PATCHED_BNSI_EMPTY)
        }
        attempt("Aladin final HLS diagnostics") {
            replaceOptionalBlock(it, ORIGINAL_NO_HLS, PATCHED_NO_HLS)
        }

        val restored = if (lineEnding == "\n") patched else patched.replace("\n", lineEnding)
        return SourcePatchResult(restored, errors)
    }

    /**
     * Replaces the complete HTML parsing region in one operation. The earlier
     * independent replacements could leave a partially matched declaration in
     * some mirrored Controller.cs versions: later code still referenced flMatch,
     * although its declaration had been removed by the viewport fallback.
     *
     * The HTML fetch and actId declaration are stable boundaries in
     * ResolveBnsiStream. Rebuilding the whole region guarantees viewporti and
     * flMatch are declared together in the same method scope.
     */
    private fun replaceCombinedAladinParser(source: String): String? {
        if (source.contains(ALADIN_PARSER_MARKER)) {
            require(source.indexOf(ALADIN_PARSER_MARKER) == source.lastIndexOf(ALADIN_PARSER_MARKER)) {
                "В исходнике Aladin несколько объединённых HTML-парсеров."
            }
            require(Regex("""(?m)^\\s*var\\s+flMatch\\s*=""").findAll(source).count() == 1) {
                "В исправленном исходнике Aladin отсутствует единственное объявление flMatch."
            }
            return source
        }

        val fetchPattern = Regex(
            """(?ms)^(?<indent>[ \\t]*)(?:var|string)\\s+(?<htmlVar>[A-Za-z_]\\w*)\\s*=\\s*await\\s+[^;]*?\\bGet\\s*(?:<[^;]+?>)?\\s*\\([^;]*?;"""
        )
        val fetches = fetchPattern.findAll(source).toList()
        val candidate = fetches.lastOrNull { fetch ->
            val afterFetch = fetch.range.last + 1
            val viewportAt = source.indexOf("viewporti", afterFetch)
            val fileListAt = source.indexOf("fileList", afterFetch)
            val actIdAt = Regex("""(?m)^[ \\t]*(?:string|var)\\s+actId\\s*=\\s*null\\s*;""")
                .find(source, afterFetch)?.range?.first ?: -1
            viewportAt >= afterFetch && fileListAt > viewportAt && actIdAt > fileListAt
        } ?: return null

        val afterFetch = candidate.range.last + 1
        val actIdMatch = Regex(
            """(?m)^[ \\t]*(?:string|var)\\s+actId\\s*=\\s*null\\s*;"""
        ).find(source, afterFetch) ?: return null
        val oldRegion = source.substring(afterFetch, actIdMatch.range.first)
        if (!oldRegion.contains("viewporti", ignoreCase = true) ||
            !oldRegion.contains("fileList", ignoreCase = true)
        ) return null

        val indent = candidate.groups["indent"]?.value.orEmpty()
        val htmlVar = candidate.groups["htmlVar"]?.value ?: "html"
        val viewportParser = Regex("""\\bhtml\\b""").replace(PATCHED_VIEWPORT, htmlVar)
        val fileListParser = Regex("""\\bhtml\\b""").replace(PATCHED_FILE_LIST, htmlVar)
        val parser = buildString {
            append(indent).append("if (string.IsNullOrEmpty(").append(htmlVar).append("))\\n")
            append(indent).append("    return null;\\n")
            append(indent).append(ALADIN_PARSER_MARKER).append('\\n')
            listOf(viewportParser, fileListParser).forEachIndexed { index, block ->
                if (index > 0) append('\\n')
                block.lineSequence().forEach { line ->
                    if (line.isNotEmpty()) append(indent).append(line.trimStart())
                    append('\\n')
                }
            }
        }
        return source.replaceRange(afterFetch, actIdMatch.range.first, "\\n" + parser + "\\n")
    }

    private fun replaceViewportBlock(source: String): String {
        val originalCount = source.windowed(ORIGINAL_VIEWPORT.length, step = 1).count { it == ORIGINAL_VIEWPORT }
        val patchedCount = source.windowed(PATCHED_VIEWPORT.length, step = 1).count { it == PATCHED_VIEWPORT }
        require(!(originalCount > 0 && patchedCount > 0)) {
            "Исходник Aladin содержит одновременно старый и исправленный блок: viewporti parser."
        }
        require(originalCount <= 1 && patchedCount <= 1) {
            "В исходнике Aladin изменилось количество блоков: viewporti parser."
        }
        if (patchedCount == 1) return source
        if (originalCount == 1) return source.replace(ORIGINAL_VIEWPORT, PATCHED_VIEWPORT)

        // Module mirrors may rename the HTTP client, URL variable, Match local,
        // or guard syntax. Find the HTML fetch statement and replace the entire
        // viewport extraction region up to the fileList parser.
        val fetchPattern = Regex(
            """(?ms)^(?<indent>[ \t]*)(?:var|string)\s+(?<htmlVar>[A-Za-z_]\w*)\s*=\s*await\s+[^;]*?\bGet\s*(?:<[^;]+?>)?\s*\([^;]*?;"""
        )
        val fetches = fetchPattern.findAll(source).toList()
        val candidate = fetches.lastOrNull { fetch ->
            val afterFetch = fetch.range.last + 1
            val viewportAt = source.indexOf("viewporti", afterFetch)
            val fileListAt = source.indexOf("fileList", afterFetch)
            viewportAt >= afterFetch && fileListAt > viewportAt
        }

        if (candidate != null) {
            val afterFetch = candidate.range.last + 1
            val viewportAt = source.indexOf("viewporti", afterFetch)
            val fileListAt = source.indexOf("fileList", viewportAt)
            val fileListLineStart = source.lastIndexOf('\n', fileListAt)
                .let { if (it < 0) 0 else it + 1 }
            val oldRegion = source.substring(afterFetch, fileListLineStart)

            if (fileListLineStart > afterFetch && oldRegion.contains("viewporti", ignoreCase = true)) {
                val indent = candidate.groups["indent"]?.value.orEmpty()
                val htmlVar = candidate.groups["htmlVar"]?.value ?: "html"
                val parser = buildString {
                    append(indent).append("if (string.IsNullOrEmpty(").append(htmlVar).append("))\n")
                    append(indent).append("    return null;\n")
                    PATCHED_VIEWPORT.lineSequence().forEach { line ->
                        if (line.isNotEmpty()) {
                            val adapted = Regex("""\bhtml\b""").replace(line.trimStart(), htmlVar)
                            append(indent).append(adapted)
                        }
                        append('\n')
                    }
                }

                // Remove the original declaration too. Keeping it after the
                // replacement would redeclare viewporti and break C# compilation.
                return source.replaceRange(afterFetch, fileListLineStart, "\n" + parser + "\n")
            }
        }

        // Some mirrors split the HTML fetch from the parser and only preserve
        // the null/empty HTML guard. In that form replace everything between the
        // guard and the fileList assignment so no stale local Match parser survives.
        val htmlGuardPattern = Regex(
            """(?m)^(?<indent>[ \t]*)if\s*\(\s*string\.IsNullOrEmpty\(html\)\s*\)\s*(?:\{\s*return\s+null\s*;\s*\}|return\s+null\s*;)"""
        )
        val guards = htmlGuardPattern.findAll(source).toList()
        if (guards.size == 1) {
            val guard = guards.single()
            val afterGuard = guard.range.last + 1
            val fileListAt = source.indexOf("fileList", afterGuard)
            if (fileListAt > afterGuard) {
                val fileListLineStart = source.lastIndexOf('\n', fileListAt)
                    .let { if (it < 0) 0 else it + 1 }
                val oldRegion = source.substring(afterGuard, fileListLineStart)
                if (oldRegion.contains("viewporti", ignoreCase = true)) {
                    val indent = guard.groups["indent"]?.value.orEmpty()
                    val replacement = PATCHED_VIEWPORT.lineSequence().joinToString("\n") { line ->
                        if (line.isEmpty()) line else indent + line.trimStart()
                    }
                    return source.replaceRange(afterGuard, fileListLineStart, "\n" + replacement + "\n")
                }
            }
        }

        // Conservative fallback for modules that predeclare the HTML string but
        // retain the classic Match.Success / Groups[1] parser shape.
        val fallbackPattern = Regex(
            """(?ms)^(?<indent>[ \t]*)(?:var|[\w.<>]+)\s+(?<matchVar>\w+)\s*=[\s\S]*?\bviewporti\b[\s\S]*?^[ \t]*(?:string|var)\s+viewporti\s*=\s*\k<matchVar>\s*\.\s*Groups\[\s*1\s*]\s*\.\s*Value\s*;"""
        )
        return replaceRequiredBlock(
            source,
            ORIGINAL_VIEWPORT,
            PATCHED_VIEWPORT,
            "viewporti parser",
            fallbackPattern
        )
    }

    private fun replaceFileListBlock(source: String): String =
        replaceRequiredBlock(
            source,
            ORIGINAL_FILE_LIST,
            PATCHED_FILE_LIST,
            "fileList parser",
            Regex(
                """(?ms)^(?<indent>[ \t]*)(?:var|[\w.<>]+)\s+(?<matchVar>\w+)\s*=[\s\S]*?\bfileList\b[\s\S]*?if\s*\(\s*!\k<matchVar>\s*\.\s*Success\s*\)\s*(?:\{[\s\S]*?\breturn\s+null\s*;[\s\S]*?\}|return\s+null\s*;)"""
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
            "Не найден единственный совместимый блок исходника Aladin: $label."
        }
        val match = matches.single()
        val indent = match.groups["indent"]?.value.orEmpty()
        val replacement = patched.lineSequence().joinToString("\n") { line ->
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
        // Diagnostic replacements intentionally wrap the original statement.
        // Search for the complete patched block first, then check for a second
        // stale copy outside it. Counting raw substrings would falsely report
        // both versions because the old statement is contained inside the new one.
        val patchedIndex = source.indexOf(patched)
        require(patchedIndex == source.lastIndexOf(patched)) {
            "В исходнике Aladin несколько диагностических блоков."
        }
        if (patchedIndex >= 0) {
            val withoutPatchedBlock = source.removeRange(patchedIndex, patchedIndex + patched.length)
            require(!withoutPatchedBlock.contains(original)) {
                "В исходнике Aladin остался старый диагностический блок рядом с исправленным."
            }
            return source
        }

        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        require(originalCount <= 1) {
            "В исходнике Aladin несколько старых диагностических блоков."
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
                    throw IOException("Не удалось атомарно обновить исходник Aladin")
                }
            }
        } finally {
            temporary.delete()
        }
    }
}
