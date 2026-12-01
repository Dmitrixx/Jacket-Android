package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Keeps the metadata needed by Lampa's native in-player GStreamer audio selector.
 *
 * Lampac's stock GStreamer client used to remove torrent_hash and open a second
 * audio-selection modal before playback. The Android TV build uses Lampa's own
 * player panel instead: it needs the original torrent hash, file index and
 * probe result on the Player data object.
 */
internal object LampacGStreamerPluginCompatibilityPatches {
    private const val PLAYLIST_DELETE = "                delete item.torrent_hash;"
    private const val CURRENT_DELETE = "                    delete e.data.torrent_hash;"
    private const val ORIGINAL_AUDIO_INDEX = "            audioIndex: index || 0"
    private const val PATCHED_AUDIO_INDEX =
        "            audioIndex: typeof track.index === 'number' ? track.index : (index || 0)"
    private const val PLAYLIST_SOURCE =
        "                var src = (p.url + '').replace(/&(preload|stat|m3u)/g, '&play');"
    private const val CURRENT_SOURCE =
        "                var src = e.data.url.replace(/&(preload|stat|m3u)/g, '&play');"
    private const val PLAYLIST_MARKER = "// Lampa Android: preserve per-episode audio probe metadata."
    private const val CURRENT_MARKER = "// Lampa Android: expose the probe to the in-player audio selector."
    private const val ORIGINAL_MODAL_CONDITION =
        "                    if (!items.length || items.length == 1) {"
    private const val PATCHED_MODAL_CONDITION =
        "                    if (json.hls) {"
    private const val ERROR_HELPER_ANCHOR = "    function resolveMediaUrl(data) {"
    private const val ERROR_HELPER_MARKER = "// Lampa Android: include the server reason in transcode errors."
    private const val ORIGINAL_BAD_RESPONSE_TOAST =
        "                        Lampa.Noty.show('Не удалось запустить транскодинг');"
    private const val PATCHED_BAD_RESPONSE_TOAST = "                        showTranscodeError(json);"
    private const val ORIGINAL_REQUEST_ERROR_TOAST =
        "                    Lampa.Noty.show('Не удалось запустить транскодинг');"
    private const val PATCHED_REQUEST_ERROR_TOAST = "                    showTranscodeError(error);"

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

        patched = removeOrKeep(patched, PLAYLIST_DELETE, PLAYLIST_MARKER, "playlist torrent hash")
        patched = removeOrKeep(patched, CURRENT_DELETE, CURRENT_MARKER, "current torrent hash")

        patched = replaceOrKeep(
            patched,
            ORIGINAL_AUDIO_INDEX,
            PATCHED_AUDIO_INDEX,
            "audio track index"
        )

        val playlistMetadata = PLAYLIST_SOURCE + """
                $PLAYLIST_MARKER
                var gstSourceIndex = /[?&]index=(\d+)/.exec(src);
                item.lampac_gst_file_index = gstSourceIndex ? parseInt(gstSourceIndex[1], 10) : -1;
                item.lampac_gst_probe_url = account('{localhost}/gst/probe?linkencode=' + encodeURIComponent(Lampa.Base64.encode(src)));
""".trimEnd()
        patched = insertAfterOrKeep(
            patched,
            PLAYLIST_SOURCE,
            playlistMetadata,
            PLAYLIST_MARKER,
            "playlist probe metadata"
        )

        val currentMetadata = CURRENT_SOURCE + """
                $CURRENT_MARKER
                var gstSourceIndex = /[?&]index=(\d+)/.exec(src);
                e.data.lampac_gst_file_index = gstSourceIndex ? parseInt(gstSourceIndex[1], 10) : -1;
                e.data.lampac_gst_probe = json.probe || null;
                e.data.lampac_gst_probe_url = account('{localhost}/gst/probe?linkencode=' + encodeURIComponent(Lampa.Base64.encode(src)));
""".trimEnd()
        patched = insertAfterOrKeep(
            patched,
            CURRENT_SOURCE,
            currentMetadata,
            CURRENT_MARKER,
            "current probe metadata"
        )

        patched = replaceOrKeep(
            patched,
            ORIGINAL_MODAL_CONDITION,
            PATCHED_MODAL_CONDITION,
            "pre-play audio modal"
        )

        if (!patched.contains(ERROR_HELPER_MARKER)) {
            require(patched.countOccurrences(ERROR_HELPER_ANCHOR) == 1) {
                "Не найден блок resolveMediaUrl в GStreamer/plugins/gst.js"
            }
            val helper = """
                $ERROR_HELPER_MARKER
                function showTranscodeError(error) {
                    var detail = typeof error === 'string'
                        ? error
                        : error && (error.responseText || error.message || error.statusText || error.error);
                    if (detail && typeof detail === 'string')
                        detail = detail.replace(/\s+/g, ' ').slice(0, 220);
                    console.error('[Lampac GStreamer] транскодирование не запущено', error);
                    Lampa.Noty.show('Не удалось запустить транскодинг' + (detail ? ': ' + detail : ''));
                }

            """.trimIndent() + "\n" + ERROR_HELPER_ANCHOR
            patched = patched.replace(ERROR_HELPER_ANCHOR, helper)
        }

        patched = replaceOrKeep(
            patched,
            ORIGINAL_BAD_RESPONSE_TOAST,
            PATCHED_BAD_RESPONSE_TOAST,
            "transcode response error detail"
        )
        patched = replaceOrKeep(
            patched,
            ORIGINAL_REQUEST_ERROR_TOAST,
            PATCHED_REQUEST_ERROR_TOAST,
            "transcode HTTP error detail"
        )

        return patched
    }

    private fun removeOrKeep(
        source: String,
        original: String,
        marker: String,
        description: String
    ): String {
        val count = source.countOccurrences(original)
        if (count == 0) {
            require(source.contains(marker)) {
                "Не найден исходный блок $description в Modules/GStreamer/plugins/gst.js"
            }
            return source
        }
        require(count == 1) {
            "В Modules/GStreamer/plugins/gst.js найдено несколько блоков $description"
        }
        require(!source.contains(marker)) {
            "В Modules/GStreamer/plugins/gst.js одновременно присутствуют старый и новый блок $description"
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
