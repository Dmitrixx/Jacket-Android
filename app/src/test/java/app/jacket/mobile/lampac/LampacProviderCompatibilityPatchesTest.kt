package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacProviderCompatibilityPatchesTest {
    private val oldCall =
        "HostStreamProxy(file, headers: streamHeaders, force_streamproxy: true)"
    private val newCall =
        "HostStreamProxy(file, headers: streamHeaders, force_streamproxy: true, forceMd5: true)"

    private val oldViewport = """        var vpMatch = System.Text.RegularExpressions.Regex.Match(html, @"name=[""']viewporti[""']\s+content=[""']([^""']+)[""']");
        if (!vpMatch.Success)
            return null;
        string viewporti = vpMatch.Groups[1].Value;"""

    private val oldFileList = """        var flMatch = System.Text.RegularExpressions.Regex.Match(html, @"fileList\s*=\s*JSON\.parse\('([^']+)'\);");
        if (!flMatch.Success)
            flMatch = System.Text.RegularExpressions.Regex.Match(html, @"fileList\s*=\s*JSON\.parse\(""([^""]+)""\);");
        if (!flMatch.Success)
            return null;"""

    private val oldRawJson = """            string rawJson = flMatch.Groups[1].Value;"""

    private fun source(call: String): String = listOf(
        "namespace Aladin;",
        "class AladinController {",
        oldViewport,
        oldFileList,
        "        try",
        "        {",
        oldRawJson,
        "        }",
        "                var root = await httpHydra.Get<DirectRoot>(uri.ToString(), safety: true);",
        "                if (root?.data?.file?.hlsSource != null && root.data.file.hlsSource.Count > 0)",
        "                    data = root.data;",
        "        void Build() { $call; }",
        "    }",
        "}"
    ).joinToString("\n")

    @Test
    fun replacesRealAladinHtmlParsingRegionAsOneScope() {
        val realisticSource = listOf(
            "namespace Aladin;",
            "class AladinController {",
            "    async Task ResolveBnsiStream() {",
            "        string playerUrl = \"https://example.invalid/\";",
            "        var playerHeaders = new System.Collections.Generic.List<string>();",
            "        string html = await httpHydra.Get(playerUrl, safety: true, addheaders: playerHeaders);",
            oldViewport,
            oldFileList,
            "        string actId = null;",
            "        try",
            "        {",
            oldRawJson,
            "        }",
            "    }",
            "    void Build() { $oldCall; }",
            "}"
        ).joinToString("\\n")

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(realisticSource)
        val declarationCount = Regex("""(?m)^\\s*var\\s+flMatch\\s*=""").findAll(patched).count()
        val usePosition = patched.indexOf("flMatch.Groups[\"json\"]")
        val declarationPosition = patched.indexOf("var flMatch =")

        assertTrue(patched.contains("// Jacket Android: viewporti and fileList parser are replaced as one scope"))
        assertEquals(1, declarationCount)
        assertTrue(declarationPosition >= 0)
        assertTrue(usePosition > declarationPosition)
        assertFalse(patched.contains("var vpMatch"))
        assertFalse(patched.contains("fileList\\\\s*=\\\\s*JSON\\\\.parse\\\\('"))
        assertEquals(
            patched,
            LampacProviderCompatibilityPatches.patchAladinControllerSource(patched)
        )
    }

    @Test
    fun changesAladinToCompactProxyKeysAndFlexiblePlayerMarkupParsing() {
        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(source(oldCall))

        assertTrue(patched.contains(newCall))
        assertFalse(patched.contains(oldCall))
        assertTrue(patched.contains("RegexOptions.IgnoreCase"))
        assertTrue(patched.contains("WebUtility.HtmlDecode"))
        assertTrue(patched.contains("(?<json>"))
        assertTrue(patched.contains("Groups[\"json\"]"))
        assertTrue(patched.contains("Regex.Unescape"))
        assertTrue(patched.contains("Aladin: direct API returned no HLS sources; trying BNSI fallback."))
        assertFalse(patched.contains("""name=[""']viewporti"""))
        assertFalse(patched.contains("fileList\\s*=\\s*JSON\\.parse\\('"))
    }

    @Test
    fun patchesAladinControllerWithWindowsLineEndings() {
        val windowsSource = source(oldCall).replace("\n", "\r\n")

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(windowsSource)

        assertTrue(patched.contains(newCall))
        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("\r\n"))
        assertFalse(Regex("(?<!\\r)\\n").containsMatchIn(patched))
    }

    @Test
    fun patchesViewportBlockWithDifferentWhitespaceAndBraces() {
        val formattedViewport = """        var vpMatch =
            System.Text.RegularExpressions.Regex.Match(
                html,
                @"name=[""']viewporti[""']\s+content=[""']([^""']+)[""']");
        if (!vpMatch.Success)
        {
            return null;
        }
        string viewporti = vpMatch.Groups[1].Value;"""
        val formattedSource = source(oldCall).replace(oldViewport, formattedViewport)

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(formattedSource)

        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("RegexOptions.IgnoreCase"))
        assertFalse(patched.contains("var vpMatch ="))
    }

    @Test
    fun patchesAladinParserBlocksWithDiagnosticBracesAndWhitespaceChanges() {
        val formattedViewport = """        var vpMatch =
            System.Text.RegularExpressions.Regex.Match(
                html,
                @"name=[""']viewporti[""']\s+content=[""']([^""']+)[""']");
        if (!vpMatch.Success)
        {
            Serilog.Log.Warning("viewporti was not found");
            return null;
        }
        string viewporti = vpMatch.Groups[1].Value;"""
        val formattedFileList = """        var flMatch =
            System.Text.RegularExpressions.Regex.Match(
                html,
                @"fileList\s*=\s*JSON\.parse\\('([^']+)'\\);");
        if (!flMatch.Success)
        {
            flMatch = System.Text.RegularExpressions.Regex.Match(
                html,
                @"fileList\s*=\s*JSON\.parse\\(""([^""]+)""\\);");
        }
        if (!flMatch.Success)
        {
            Serilog.Log.Warning("fileList was not found");
            return null;
        }"""
        val formattedSource = source(oldCall)
            .replace(oldViewport, formattedViewport)
            .replace(oldFileList, formattedFileList)

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(formattedSource)

        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("(?<json>"))
        assertFalse(patched.contains("var vpMatch ="))
        assertTrue(patched.contains("(?<quote>"))
    }

    @Test
    fun patchesAladinParserWhenUpstreamRenamesLocalMatchVariables() {
        val renamedViewport = oldViewport.replace("vpMatch", "viewportMatch")
        val renamedFileList = oldFileList.replace("flMatch", "listMatch")
        val renamedSource = source(oldCall)
            .replace(oldViewport, renamedViewport)
            .replace(oldFileList, renamedFileList)

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(renamedSource)

        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("(?<quote>"))
        assertFalse(patched.contains("var viewportMatch"))
        assertFalse(patched.contains("var listMatch"))
    }

    @Test
    fun patchesAladinViewportWhenUpstreamUsesTypedMatchVariable() {
        val typedViewport = """        System.Text.RegularExpressions.Match playerViewport =
            System.Text.RegularExpressions.Regex.Match(
                html,
                @"name=[""']viewporti[""']\s+content=[""']([^""']+)[""']");
        if (!playerViewport.Success)
        {
            Serilog.Log.Warning("viewporti missing");
            return null;
        }
        string viewporti = playerViewport.Groups[1].Value;"""
        val typedSource = source(oldCall).replace(oldViewport, typedViewport)

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(typedSource)

        assertTrue(patched.contains("viewporti = null"))
        assertFalse(patched.contains("playerViewport"))
    }

    @Test
    fun patchesViewportRegionWhenMirrorReformatsTheLocalMatchParser() {
        val alternateViewport = """
        if (string.IsNullOrEmpty(html))
            return null;
        var marker = html.IndexOf("viewporti", System.StringComparison.OrdinalIgnoreCase);
        string viewporti = marker >= 0 ? html.Substring(marker) : null;
""".trimIndent()
        val alternateSource = source(oldCall)
            .replace("class AladinController {\n", "class AladinController {\n$alternateViewport\n")
            .replace(oldViewport, "")

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(alternateSource)

        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("RegexOptions.IgnoreCase"))
        assertFalse(patched.contains("html.IndexOf(\"viewporti\""))
    }

    @Test
    fun patchesViewportParserUsingStableHtmlFetchBoundary() {
        val alternateViewport = """
            string html = await httpHydra.Get(playerUrl, safety: true, addheaders: playerHeaders);
            if (html == null) return null;
            var changedMatch = html.IndexOf("viewporti", System.StringComparison.OrdinalIgnoreCase);
            string viewporti = changedMatch >= 0 ? html.Substring(changedMatch) : null;
        """.trimIndent()
        val alternateSource = source(oldCall)
            .replace(oldViewport, alternateViewport)
            .replace(
                "class AladinController {",
                "class AladinController {\n        string playerUrl = \"https://example.invalid\";\n        var playerHeaders = new System.Collections.Generic.List<string>();"
            )

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(alternateSource)

        assertTrue(patched.contains("viewporti = null"))
        assertTrue(patched.contains("RegexOptions.IgnoreCase"))
        assertFalse(patched.contains("changedMatch"))
        assertTrue(patched.contains("var flMatch"))
        assertEquals(1, Regex("""\bstring\s+viewporti\s*=""").findAll(patched).count())
    }

    @Test
    fun replacesWholeViewportRegionWhenMirrorChangesFetchAndParserLayout() {
        val alternateViewport = """
            string html = await playerClient.Get(playerUrl, headers: playerHeaders);
            if (html == null)
                return null;
            var metaOffset = html.IndexOf("viewporti", System.StringComparison.OrdinalIgnoreCase);
            string viewporti = metaOffset < 0 ? null : html.Substring(metaOffset);
        """.trimIndent()
        val alternateSource = source(oldCall)
            .replace(oldViewport, alternateViewport)
            .replace("httpHydra.Get(playerUrl", "playerClient.Get(playerUrl")

        val patched = LampacProviderCompatibilityPatches.patchAladinControllerSource(alternateSource)

        assertTrue(patched.contains("viewporti = null"))
        assertFalse(patched.contains("metaOffset"))
        assertTrue(patched.contains("playerClient.Get(playerUrl"))
        assertEquals(1, Regex("""\bstring\s+viewporti\s*=""").findAll(patched).count())
    }

    @Test
    fun patchIsIdempotent() {
        val once = LampacProviderCompatibilityPatches.patchAladinControllerSource(source(oldCall))
        assertEquals(
            once,
            LampacProviderCompatibilityPatches.patchAladinControllerSource(once)
        )
    }

    @Test
    fun incompatibleUpstreamAladinSourceDoesNotAbortLampacPreparation() {
        val server = Files.createTempDirectory("lampac-aladin-unknown-source").toFile()
        try {
            val controller = File(server, "module/OnlineRUS/Aladin/Controller.cs")
            assertTrue(controller.parentFile!!.mkdirs())
            controller.writeText(
                "namespace Aladin; class AladinController { /* newer upstream source */ }",
                Charsets.UTF_8
            )

            val report = LampacProviderCompatibilityPatches.apply(server)

            assertEquals(1, report.filesFound)
            assertEquals(0, report.updatedFiles)
            assertEquals(0, report.alreadyPatchedFiles)
            assertTrue(report.patchErrors.isNotEmpty())
            assertTrue(report.patchErrors.any { it.contains("viewporti parser") })
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun patchesDynamicAladinSourceInExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-aladin-patch").toFile()
        try {
            val controller = File(server, "module/OnlineRUS/Aladin/Controller.cs")
            assertTrue(controller.parentFile!!.mkdirs())
            controller.writeText(source(oldCall), Charsets.UTF_8)

            val first = LampacProviderCompatibilityPatches.apply(server)
            assertEquals(1, first.filesFound)
            assertEquals(1, first.updatedFiles)
            assertEquals(0, first.alreadyPatchedFiles)
            assertTrue(controller.readText().contains(newCall))
            assertTrue(controller.readText().contains("Groups[\"json\"]"))

            val second = LampacProviderCompatibilityPatches.apply(server)
            assertEquals(1, second.filesFound)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.alreadyPatchedFiles)
        } finally {
            server.deleteRecursively()
        }
    }
}
