package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacGStreamerPluginCompatibilityPatchesTest {
    private val fixture = """
        function createPlaylist(data, audioIndex) {
                    var item = Object.assign({}, p);
                    delete item.torrent_hash;
                    var src = (p.url + '').replace(/&(preload|stat|m3u)/g, '&play');
                    item.url = account('/gst/start.m3u8?linkencode=' + encodeURIComponent(src));
            audioIndex: index || 0
        }

        function resolveMediaUrl(data) {
            return data.url;
        }

        function handlePlayerStart(e) {
                    var src = e.data.url.replace(/&(preload|stat|m3u)/g, '&play');
                    delete e.data.torrent_hash;
                    if (!items.length || items.length == 1) {
                        Lampa.Noty.show('Не удалось запустить транскодинг');
                        e.data.url = json.hls;
                    }
                    Lampa.Noty.show('Не удалось запустить транскодинг');
        }
    """.trimIndent()

    @Test
    fun preservesTorrentMetadataAndRoutesAudioChoiceToPlayerPanel() {
        val patched = LampacGStreamerPluginCompatibilityPatches.patchGStreamerPluginSource(fixture)

        assertFalse(patched.contains("delete item.torrent_hash"))
        assertFalse(patched.contains("delete e.data.torrent_hash"))
        assertTrue(patched.contains("item.lampac_gst_file_index"))
        assertTrue(patched.contains("e.data.lampac_gst_file_index"))
        assertTrue(patched.contains("e.data.lampac_gst_probe = json.probe || null"))
        assertTrue(patched.contains("item.lampac_gst_probe_url"))
        assertTrue(patched.contains("audioIndex: typeof track.index === 'number'"))
        assertTrue(patched.contains("if (json.hls)"))
        assertTrue(patched.contains("showTranscodeError(json)"))
        assertTrue(patched.contains("showTranscodeError(error)"))
        assertFalse(patched.contains("if (!items.length || items.length == 1)"))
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
            assertTrue(plugin.readText().contains("e.data.lampac_gst_probe = json.probe || null"))

            val second = LampacGStreamerPluginCompatibilityPatches.apply(server)
            assertEquals(1, second.filesFound)
            assertEquals(0, second.updatedFiles)
            assertEquals(1, second.alreadyPatchedFiles)
        } finally {
            server.deleteRecursively()
        }
    }
}
