package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Routes Lampac GStreamer playback straight into Lampa's player.
 *
 * The audio probe is requested by Lampa's GstAudio player integration only after
 * Player.start. The player panel, not a pre-play selection dialog, owns track choice.
 */
internal object LampacGStreamerPluginCompatibilityPatches {
    private const val PLAYLIST_DELETE = "                delete item.torrent_hash;"
    private const val CURRENT_DELETE = "                    delete e.data.torrent_hash;"
    private const val ORIGINAL_AUDIO_INDEX = "            audioIndex: index || 0"
    private const val PATCHED_AUDIO_INDEX =
        "            audioIndex: typeof track.index === 'number' ? track.index : (index || 0)"
    private const val PLAYLIST_SOURCE =
        "                var src = (p.url + '').replace(/&(preload|stat|m3u)/g, '&play');"
    private const val PLAYLIST_MARKER = "// Lampa Android: preserve per-episode audio probe metadata."
    private const val PLAYER_HANDLER_START = "function handlePlayerStart(e) {"
    private const val PLAYER_HANDLER_END = "function handlePlayerDestroy() {"
    private const val PLAYER_HANDLER_MARKER =
        "        // Lampa Android: open the player before querying audio tracks."

    data class Report(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int
    )

    fun apply(serverDirectory: File): Report {
        val plugin = listOf(
            File(serverDirectory, "module/GStreamer/plugins/gst.js"),
            File(serverDirectory, "mods/GStreamer/plugins/gst.js")
        ).firstOrNull { it.isFile } ?: return Report(0, 0, 0)

        val original = plugin.readText(Charsets.UTF_8)
        val patched = patchGStreamerPluginSource(original)
        if (patched == original) return Report(1, 0, 1)

        writeAtomically(plugin, patched)
        return Report(1, 1, 0)
    }

    internal fun patchGStreamerPluginSource(source: String): String {
        var patched = source

        patched = removeOrKeep(patched, PLAYLIST_DELETE, "playlist torrent hash")
        patched = removeOrKeep(patched, CURRENT_DELETE, "current torrent hash")

        patched = replaceOrKeep(
            patched,
            ORIGINAL_AUDIO_INDEX,
            PATCHED_AUDIO_INDEX,
            "audio track index"
        )

        val playlistMetadata = PLAYLIST_SOURCE + """
                $PLAYLIST_MARKER
                item.torrent_hash = item.torrent_hash || data.torrent_hash;
                var gstSourceIndex = /[?&]index=(\d+)/.exec(src);
                item.lampac_gst_file_index = gstSourceIndex
                    ? parseInt(gstSourceIndex[1], 10)
                    : (typeof item.id === 'number' ? item.id : -1);
                item.lampac_gst_probe = null;
                item.lampac_gst_probe_url = account('{localhost}/gst/probe?linkencode=' + encodeURIComponent(Lampa.Base64.encode(src)));
""".trimEnd()
        patched = insertAfterOrKeep(
            patched,
            PLAYLIST_SOURCE,
            playlistMetadata,
            PLAYLIST_MARKER,
            "playlist probe metadata"
        )

        patched = replacePlayerStartHandler(patched)

        return patched
    }

    private fun replacePlayerStartHandler(source: String): String {
        val start = source.indexOf(PLAYER_HANDLER_START)
        require(start >= 0) {
            "Не найден handlePlayerStart в Modules/GStreamer/plugins/gst.js"
        }
        val secondStart = source.indexOf(PLAYER_HANDLER_START, start + PLAYER_HANDLER_START.length)
        require(secondStart < 0) {
            "В Modules/GStreamer/plugins/gst.js найдено несколько handlePlayerStart"
        }
        val end = source.indexOf(PLAYER_HANDLER_END, start + PLAYER_HANDLER_START.length)
        require(end > start) {
            "Не найден handlePlayerDestroy после handlePlayerStart"
        }

        val current = source.substring(start, end)
        if (current.contains(PLAYER_HANDLER_MARKER)) return source

        val replacement = """
    function handlePlayerStart(e) {
        if (!isMkvSource(e.data)) return;

        var sourceUrl = String(e.data.url || '');
        if (!sourceUrl || sourceUrl.indexOf('/gst/') !== -1 || sourceUrl.indexOf('.m3u8') !== -1)
            return;

        e.abort();

        setTimeout(function () {
            Lampa.Player.close();

            var src = sourceUrl.replace(/&(preload|stat|m3u)/g, '&play');
            var gstSourceIndex = /[?&]index=(\d+)/.exec(src);
            var fileIndex = gstSourceIndex
                ? parseInt(gstSourceIndex[1], 10)
                : (typeof e.data.id === 'number' ? e.data.id : -1);
            var encodedSource = encodeURIComponent(Lampa.Base64.encode(src));

            // Lampa Android: open the player before querying audio tracks.
            e.data.url_orig = sourceUrl;
            e.data.lampac_gst_file_index = fileIndex;
            e.data.lampac_gst_probe = null;
            e.data.lampac_gst_probe_url = account('{localhost}/gst/probe?linkencode=' + encodedSource);
            e.data.url = account('{localhost}/gst/start.m3u8?linkencode=' + encodedSource) + '&audio=0';
            e.data.hls_type = 'hlsjs';
            e.data.hls_manifest_timeout = 90000;

            Lampa.Player.play(e.data);
            Lampa.Player.playlist(createPlaylist(e.data, 0));
        }, 10);
    }

""".trimIndent() + "\n\n"
        return source.substring(0, start) + replacement + source.substring(end)
    }

    private fun removeOrKeep(
        source: String,
        original: String,
        description: String
    ): String {
        val marker = when (original) {
            PLAYLIST_DELETE -> PLAYLIST_MARKER
            CURRENT_DELETE -> PLAYER_HANDLER_MARKER
            else -> error("Unknown GStreamer patch marker")
        }
        val count = source.countOccurrences(original)
        if (count == 0) {
            val previousCurrentMarker =
                "// Lampa Android: expose the probe to the in-player audio selector."
            require(source.contains(marker) ||
                (original == CURRENT_DELETE && source.contains(previousCurrentMarker))
            ) {
                "Не найден исходный блок $description в Modules/GStreamer/plugins/gst.js"
            }
            return source
        }
        require(count == 1) {
            "В Modules/GStreamer/plugins/gst.js найдено несколько блоков $description"
        }
        return source.replace(original, "")
    }

    private fun replaceOrKeep(
        source: String,
        original: String,
        replacement: String,
        description: String
    ): String {
        val originalCount = source.countOccurrences(original)
        val replacementCount = source.countOccurrences(replacement)
        require(!(originalCount > 0 && replacementCount > 0)) {
            "В Modules/GStreamer/plugins/gst.js одновременно присутствует старый и новый блок $description"
        }
        require(originalCount <= 1 && replacementCount <= 1) {
            "В Modules/GStreamer/plugins/gst.js изменилось количество блоков $description"
        }
        if (replacementCount == 1) return source
        require(originalCount == 1) {
            "Не найден ожидаемый блок $description в Modules/GStreamer/plugins/gst.js"
        }
        return source.replace(original, replacement)
    }

    private fun insertAfterOrKeep(
        source: String,
        anchor: String,
        replacement: String,
        marker: String,
        description: String
    ): String {
        if (source.contains(marker)) return source
        require(source.countOccurrences(anchor) == 1) {
            "Не найден ожидаемый блок $description в Modules/GStreamer/plugins/gst.js"
        }
        return source.replace(anchor, replacement)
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
                    throw IOException("Не удалось атомарно обновить GStreamer/plugins/gst.js")
                }
            }
        } finally {
            temporary.delete()
        }
    }

    private fun String.countOccurrences(value: String): Int =
        if (value.isEmpty()) 0 else windowed(value.length).count { it == value }
}
