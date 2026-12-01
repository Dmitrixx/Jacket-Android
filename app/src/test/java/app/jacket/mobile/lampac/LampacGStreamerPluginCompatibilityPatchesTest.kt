package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacGStreamerPluginCompatibilityPatchesTest {
    private val fixture = """
|    function createPlaylist(data, audioIndex) {
|                var item = Object.assign({}, p);
|                delete item.torrent_hash;
|                var src = (p.url + '').replace(/&(preload|stat|m3u)/g, '&play');
|                item.url = account('/gst/start.m3u8?linkencode=' + encodeURIComponent(src));
|            audioIndex: index || 0
|    }
|
|    function handlePlayerStart(e) {
|        if (isMkvSource(e.data)) {
|            e.abort();
|            setTimeout(() => {
|                Lampa.Player.close();
|                Lampa.Loading.start(function () { }, 'Получение списка аудиодорожек...');
|                var src = e.data.url.replace(/&(preload|stat|m3u)/g, '&play');
|                    delete e.data.torrent_hash;
|                Lampa.Select.show({ items: [] });
|            }, 10);
|        }
|    }
|
|    function handlePlayerDestroy() {
|    }
|""".trimMargin()

    @Test
    fun startsVideoBeforeRequestingAudioTracks() {
        val patched = LampacGStreamerPluginCompatibilityPatches.patchGStreamerPluginSource(fixture)

        assertFalse(patched.contains("delete item.torrent_hash;"))
        assertFalse(patched.contains("delete e.data.torrent_hash;"))
        assertTrue(patched.contains("item.torrent_hash = item.torrent_hash || data.torrent_hash;"))
        assertTrue(patched.contains("item.lampac_gst_file_index"))
        assertTrue(patched.contains("item.lampac_gst_probe_url"))
        assertTrue(patched.contains("e.data.lampac_gst_file_index = fileIndex"))
        assertTrue(patched.contains("e.data.lampac_gst_probe_url = account("))
        assertTrue(patched.contains("gst/start.m3u8?linkencode="))
        assertTrue(patched.contains("Lampa.Player.play(e.data);"))
        assertTrue(patched.contains("hls_manifest_timeout = 90000"))
        assertTrue(patched.contains("Lampa Android: open the player before querying audio tracks."))
        assertTrue(patched.contains("function handlePlayerDestroy()"))

        assertFalse(patched.contains("Получение списка аудиодорожек"))
        assertFalse(patched.contains("Lampa.Loading.start"))
        assertFalse(patched.contains("Lampa.Select.show"))
        assertFalse(patched.contains("/gst/add?"))
    }

    @Test
    fun patchIsIdempotent() {
        val patched = LampacGStreamerPluginCompatibilityPatches.patchGStreamerPluginSource(fixture)
        assertEquals(
            patched,
            LampacGStreamerPluginCompatibilityPatches.patchGStreamerPluginSource(patched)
        )
    }

    @Test
    fun patchesOnlyTheInstalledGStreamerPluginFile() {
        val server = Files.createTempDirectory("lampac-gst-plugin").toFile()
        try {
            val plugin = File(server, "module/GStreamer/plugins/gst.js")
            assertTrue(plugin.parentFile!!.mkdirs())
            plugin.writeText(fixture, Charsets.UTF_8)

            val first = LampacGStreamerPluginCompatibilityPatches.apply(server)
            assertEquals(1, first.filesFound)
            assertEquals(1, first.updatedFiles)
            assertEquals(0, first.alreadyPatchedFiles)
            assertTrue(plugin.readText().contains("Lampa.Player.play(e.data);"))
            assertFalse(plugin.readText().contains("Получение списка аудиодорожек"))

            val second = LampacGStreamerPluginCompatibilityPatches.apply(server)
            assertEquals(1, second.filesFound)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.alreadyPatchedFiles)
        } finally {
            server.deleteRecursively()
        }
    }
}
