package app.jacket.mobile.lampac

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacTorrentPlaybackCompatibilityPatchesTest {
    private fun pidTorSource(): String = listOf(
        """            string uri = "${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("https://jac.black"))
        assertTrue(patched.contains("configuredRedApi"))
        assertTrue(patched.contains("trying the next endpoint"))
        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)

            // A module repository update can overwrite only PidTor after startup.
            val updatedSource = pidTorSource().replace(
                "timeoutSeconds: 8, textJson: true",
                "timeoutSeconds: 8, textJson: true"
            )
            pidTor.writeText(updatedSource, Charsets.UTF_8)
            val postSync = LampacTorrentPlaybackCompatibilityPatches.applyPidTorAfterModuleSync(server)
            assertEquals(1, postSync.filesFound)
            assertEquals(1, postSync.updatedFiles)
            assertTrue(pidTor.readText().contains("https://jac.black"))

            val postSyncAgain = LampacTorrentPlaybackCompatibilityPatches.applyPidTorAfterModuleSync(server)
            assertEquals(0, postSyncAgain.updatedFiles)
            assertEquals(1, postSyncAgain.alreadyPatchedFiles)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{init.redapi}/api/v2.0/indexers/all/results?title=${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{HttpUtility.UrlEncode(title)}&title_original=${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{HttpUtility.UrlEncode(original_title)}&year=${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{year}&is_serial=${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{(original_language == "ja" ? 5 : (serial + 1))}&apikey=${'
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
}{init.apikey}";""",
        """var root = await Http.Get<RootObject>(uri, timeoutSeconds: 8, textJson: true);""",
        """            if (root?.Results == null || root.Results.Length == 0)
                return e.Success(new List<Torrent>());""",
        """string hash = await Http.Post(torrentsUri, payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>(streamUri, timeoutSeconds: 20, headers: ts.header);""",
        """hash = await Http.Post(authTorrentsUri, payload, timeoutSeconds: 15,
            headers: HeadersModel.Init(authorization));""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertTrue(patched.contains("if (root == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:response\")"))
        assertTrue(patched.contains("if (root.Results == null)"))
        assertTrue(patched.contains("return e.Fail(\"jacred:results\")"))
        assertTrue(patched.contains("if (root.Results.Length == 0)"))
        assertTrue(patched.contains("return e.Success(new List<Torrent>())"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\.FromSeconds\\(120\\).TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
    }

    @Test
    fun onlyMigratesTheBundledReadAheadDefaultAndPreservesOtherTorrServerSettings() {
        val bundled = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false,"CacheSize":100663296}}"""
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(bundled)
        val bitTorr = JSONObject(patched).getJSONObject("BitTorr")

        assertEquals(95, bitTorr.getInt("ReaderReadAHead"))
        assertEquals(0, bitTorr.getInt("PreloadCache"))
        assertEquals(false, bitTorr.getBoolean("ResponsiveMode"))
        assertEquals(100663296L, bitTorr.getLong("CacheSize"))
        assertEquals(
            patched,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(patched)
        )

        val custom = """{"BitTorr":{"ReaderReadAHead":90,"PreloadCache":10}}"""
        assertEquals(custom, LampacTorrentPlaybackCompatibilityPatches.patchTorrServerSettingsJson(custom))
    }

    @Test
    fun patchingIsIdempotent() {
        val pidTorOnce = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())
        assertEquals(
            pidTorOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorOnce)
        )

        val torrServerOnce =
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals(
            torrServerOnce,
            LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerOnce)
        )
    }

    @Test
    fun patchesBothSourceFoldersInAnExistingLampacInstall() {
        val server = Files.createTempDirectory("lampac-stream-patches").toFile()
        try {
            val pidTor = File(server, "module/PidTor/Controller.cs")
            val torrServer = File(server, "module/TorrServer/Controller.cs")
            val bundledSettings = File(server, "module/TorrServer/settings.json")
            val dataSettings = File(server, "data/ts/settings.json")
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            assertTrue(dataSettings.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)
            val stockSettings = """{"BitTorr":{"ReaderReadAHead":83,"PreloadCache":0,"ResponsiveMode":false}}"""
            bundledSettings.writeText(stockSettings, Charsets.UTF_8)
            dataSettings.writeText(stockSettings, Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)
            assertEquals(2, first.settingsFilesFound)
            assertEquals(2, first.settingsFilesUpdated)
            assertEquals(95, JSONObject(bundledSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))
            assertEquals(95, JSONObject(dataSettings.readText()).getJSONObject("BitTorr").getInt("ReaderReadAHead"))

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
            assertEquals(2, second.settingsFilesUnchanged)
        } finally {
            server.deleteRecursively()
        }
    }
}
