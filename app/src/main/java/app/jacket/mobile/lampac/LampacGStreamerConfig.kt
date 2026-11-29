package app.jacket.mobile.lampac

import org.json.JSONObject
import java.io.IOException

/**
 * Curated, typed settings for Lampac's GStreamer module.
 *
 * Field defaults match the upstream Modules/GStreamer/Models/ModuleConf.cs.
 * Unknown GStreamer keys (UID policies, trusted origins, native paths, etc.)
 * are deliberately preserved when applying the native TV settings form.
 */
data class LampacGStreamerSettings(
    val enable: Boolean = true,
    val subtitles: Boolean = true,
    val useGpu: Boolean = true,
    val hardwareAcceleration: Boolean = true,
    val x264Ultrafast: Boolean = false,
    val hdrToSdr: Boolean = false,
    val transcodeH264: Boolean = false,
    val transcodeH265: Boolean = false,
    val transcodeAv1: Boolean = false,
    val transcodeVp9: Boolean = false,
    val transcodeVp8: Boolean = false,
    val transcodeAvi: Boolean = false,
    val segmentSeconds: Int = 6,
    val segmentPast: Int = 1,
    val segmentPastMb: Int = 0,
    val segmentBuffer: Int = 10,
    val segmentBufferMb: Int = 0,
    val aacBitrate: Int = 256,
    val aacSamplerate: Int = 0,
    val aacChannels: Int = 0,
    val videoBitrate: Int = 14_000,
    val maxTasks: Int = 0,
    val inactiveMinutes: Int = 10,
    val souphttpsrcMaxMb: Int = 0
)

object LampacGStreamerConfig {
    fun read(content: String): LampacGStreamerSettings {
        val root = parseRoot(content)
        val gst = root.optJSONObject("gst") ?: JSONObject()
        return LampacGStreamerSettings(
            enable = gst.optBoolean("enable", true),
            subtitles = gst.optBoolean("subtitles", true),
            useGpu = gst.optBoolean("useGpu", true),
            hardwareAcceleration = gst.optBoolean("hardwareAcceleration", true),
            x264Ultrafast = gst.optBoolean("x264Ultrafast", false),
            hdrToSdr = gst.optBoolean("hdr_to_sdr", false),
            transcodeH264 = gst.optBoolean("transcodeH264", false),
            transcodeH265 = gst.optBoolean("transcodeH265", false),
            transcodeAv1 = gst.optBoolean("transcodeAV1", false),
            transcodeVp9 = gst.optBoolean("transcodeVP9", false),
            transcodeVp8 = gst.optBoolean("transcodeVP8", false),
            transcodeAvi = gst.optBoolean("transcodeAVI", false),
            segmentSeconds = gst.optInt("segment_seconds", 6),
            segmentPast = gst.optInt("segment_past", 1),
            segmentPastMb = gst.optInt("segment_past_mb", 0),
            segmentBuffer = gst.optInt("segment_buffer", 10),
            segmentBufferMb = gst.optInt("segment_buffer_mb", 0),
            aacBitrate = gst.optInt("aac_bitrate", 256),
            aacSamplerate = gst.optInt("aac_samplerate", 0),
            aacChannels = gst.optInt("aac_channels", 0),
            videoBitrate = gst.optInt("video_bitrate", 14_000),
            maxTasks = gst.optInt("maxTasks", 0),
            inactiveMinutes = gst.optInt("inactiveMinutes", 10),
            souphttpsrcMaxMb = gst.optInt("souphttpsrc_max_mb", 0)
        )
    }

    fun update(content: String, settings: LampacGStreamerSettings): String {
        validate(settings)
        val root = parseRoot(content)
        val gst = root.optJSONObject("gst") ?: JSONObject().also { root.put("gst", it) }

        gst.put("enable", settings.enable)
            .put("subtitles", settings.subtitles)
            .put("useGpu", settings.useGpu)
            .put("hardwareAcceleration", settings.hardwareAcceleration)
            .put("x264Ultrafast", settings.x264Ultrafast)
            .put("hdr_to_sdr", settings.hdrToSdr)
            .put("transcodeH264", settings.transcodeH264)
            .put("transcodeH265", settings.transcodeH265)
            .put("transcodeAV1", settings.transcodeAv1)
            .put("transcodeVP9", settings.transcodeVp9)
            .put("transcodeVP8", settings.transcodeVp8)
            .put("transcodeAVI", settings.transcodeAvi)
            .put("segment_seconds", settings.segmentSeconds)
            .put("segment_past", settings.segmentPast)
            .put("segment_past_mb", settings.segmentPastMb)
            .put("segment_buffer", settings.segmentBuffer)
            .put("segment_buffer_mb", settings.segmentBufferMb)
            .put("aac_bitrate", settings.aacBitrate)
            .put("aac_samplerate", settings.aacSamplerate)
            .put("aac_channels", settings.aacChannels)
            .put("video_bitrate", settings.videoBitrate)
            .put("maxTasks", settings.maxTasks)
            .put("inactiveMinutes", settings.inactiveMinutes)
            .put("souphttpsrc_max_mb", settings.souphttpsrcMaxMb)

        val updated = root.toString(2)
        require(updated.toByteArray(Charsets.UTF_8).size <= LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES) {
            "Обновлённый init.conf превышает лимит 2 МиБ"
        }
        return updated
    }

    private fun validate(settings: LampacGStreamerSettings) {
        require(settings.segmentSeconds >= 1) {
            "Длительность HLS-сегмента должна быть не меньше 1 секунды"
        }
        require(settings.segmentPast >= 1) {
            "Количество сегментов позади позиции должно быть не меньше 1"
        }
        require(settings.segmentBuffer >= 2) {
            "Буфер предварительной загрузки должен содержать минимум 2 сегмента"
        }
        require(settings.segmentPastMb >= 0 && settings.segmentBufferMb >= 0) {
            "Размеры кеша не могут быть отрицательными; 0 означает без ограничения"
        }
        require(settings.aacBitrate > 0 && settings.videoBitrate > 0) {
            "Битрейт аудио и видео должен быть положительным"
        }
        require(settings.aacSamplerate >= 0) {
            "Частота дискретизации не может быть отрицательной; 0 означает авто"
        }
        require(settings.aacChannels in 0..8) {
            "Число каналов AAC должно быть от 0 до 8; 0 означает авто"
        }
        require(settings.maxTasks >= 0 && settings.inactiveMinutes >= 0) {
            "Лимиты задач и время простоя не могут быть отрицательными"
        }
        require(settings.souphttpsrcMaxMb >= 0) {
            "Ограничение скорости источника не может быть отрицательным"
        }
    }

    private fun parseRoot(content: String): JSONObject {
        require(content.toByteArray(Charsets.UTF_8).size <= LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES) {
            "init.conf превышает лимит 2 МиБ"
        }
        return try {
            JSONObject(content)
        } catch (error: Exception) {
            throw IOException("Файл init.conf не является корректным JSON", error)
        }
    }
}
