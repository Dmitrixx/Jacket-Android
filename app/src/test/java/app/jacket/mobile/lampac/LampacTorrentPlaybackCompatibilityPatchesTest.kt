package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacTorrentPlaybackCompatibilityPatchesTest {
    private fun pidTorSource(): String = listOf(
        """var root = await Http.Get<RootObject>(uri, timeoutSeconds: 8, textJson: true);""",
        """string hash = await Http.Post($"{ts.host}/torrents", payload, timeoutSeconds: 15, headers: ts.header);""",
        """var stat = await Http.Get<Stat>($"{ts.host}/stream", timeoutSeconds: 20, headers: ts.header);""",
        """timeoutSeconds: 15,""",
        """timeoutSeconds: 15,""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds""",
        """hls_manifest_timeout: (int)TimeSpan.FromSeconds(60).TotalMilliseconds"""
    ).joinToString("\n")

    private fun torrServerSource(): String =
        """Timeout = TimeSpan.FromSeconds(30)"""

    @Test
    fun extendsPidTorSearchStreamAndManifestWaitWindows() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchPidTorController(pidTorSource())

        assertTrue(patched.contains("timeoutSeconds: 15, textJson: true"))
        assertEquals(2, Regex("timeoutSeconds: 30,").findAll(patched).count())
        assertTrue(patched.contains("timeoutSeconds: 45, headers: ts.header"))
        assertEquals(
            2,
            Regex("TimeSpan\\\\.FromSeconds\\\\(120\\\\)\\\\.TotalMilliseconds").findAll(patched).count()
        )
    }

    @Test
    fun torrServerResponseHeaderTimeoutIsExtended() {
        val patched = LampacTorrentPlaybackCompatibilityPatches.patchTorrServerController(torrServerSource())
        assertEquals("Timeout = TimeSpan.FromSeconds(120)", patched)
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
            assertTrue(pidTor.parentFile!!.mkdirs())
            assertTrue(torrServer.parentFile!!.mkdirs())
            pidTor.writeText(pidTorSource(), Charsets.UTF_8)
            torrServer.writeText(torrServerSource(), Charsets.UTF_8)

            val first = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(1, first.pidTorFilesFound)
            assertEquals(1, first.pidTorFilesUpdated)
            assertEquals(1, first.torrServerFilesFound)
            assertEquals(1, first.torrServerFilesUpdated)

            val second = LampacTorrentPlaybackCompatibilityPatches.apply(server)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.pidTorFilesAlreadyPatched)
            assertEquals(1, second.torrServerFilesAlreadyPatched)
        } finally {
            server.deleteRecursively()
        }
    }
}
