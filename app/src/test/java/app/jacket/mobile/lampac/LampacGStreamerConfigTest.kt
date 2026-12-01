package app.jacket.mobile.lampac

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LampacGStreamerConfigTest {
    @Test
    fun readsUpstreamDefaultsAndAndroidEnableFlag() {
        val settings = LampacGStreamerConfig.read("""{"listen":{"port":9118}}""")
        assertTrue(settings.enable)
        assertTrue(settings.subtitles)
        assertTrue(settings.useGpu)
        assertTrue(settings.hardwareAcceleration)
        assertTrue(settings.transcodeAvi)
        assertFalse(settings.hdrToSdr)
        assertEquals(6, settings.segmentSeconds)
        assertEquals(1, settings.segmentPast)
        assertEquals(10, settings.segmentBuffer)
        assertEquals(256, settings.aacBitrate)
        assertEquals(14_000, settings.videoBitrate)
    }

    @Test
    fun writesCuratedSettingsAndPreservesAdvancedOptionsAndOtherSections() {
        val initial = """
            {
              "listen": { "ip": "127.0.0.1", "port": 9118 },
              "globalproxy": [{ "name": "EU", "pattern": ".*", "list": ["http://127.0.0.1:8080"] }],
              "gst": {
                "enable": true,
                "PATH": "/custom/gstreamer",
                "trusted_origins": ["http://192.0.2.10:8090"],
                "allowed_uids": ["tv"],
                "conf_uids": { "tv": { "transcodeH265": false, "video_bitrate": 4000 } }
              }
            }
        """.trimIndent()
        val settings = LampacGStreamerConfig.read(initial).copy(
            transcodeH265 = true,
            transcodeAv1 = true,
            videoBitrate = 8_000,
            hdrToSdr = true,
            segmentBuffer = 12
        )

        val saved = JSONObject(LampacGStreamerConfig.update(initial, settings))
        val gst = saved.getJSONObject("gst")
        assertTrue(gst.getBoolean("transcodeH265"))
        assertTrue(gst.getBoolean("transcodeAVI"))
        assertTrue(gst.getBoolean("transcodeAV1"))
        assertTrue(gst.getBoolean("hdr_to_sdr"))
        assertEquals(8_000, gst.getInt("video_bitrate"))
        assertEquals(12, gst.getInt("segment_buffer"))
        assertEquals("/custom/gstreamer", gst.getString("PATH"))
        assertEquals("http://192.0.2.10:8090", gst.getJSONArray("trusted_origins").getString(0))
        assertEquals("tv", gst.getJSONArray("allowed_uids").getString(0))
        assertFalse(gst.getJSONObject("conf_uids").getJSONObject("tv").getBoolean("transcodeH265"))
        assertEquals(9118, saved.getJSONObject("listen").getInt("port"))
        assertEquals("EU", saved.getJSONArray("globalproxy").getJSONObject(0).getString("name"))
    }

    @Test
    fun preservesExplicitDisabledAndCustomValues() {
        val initial = """
            {"gst":{"enable":false,"subtitles":false,"transcodeAVI":false,"segment_seconds":9,"video_bitrate":7000}}
        """.trimIndent()
        val settings = LampacGStreamerConfig.read(initial)
        assertFalse(settings.enable)
        assertFalse(settings.subtitles)
        assertFalse(settings.transcodeAvi)
        assertEquals(9, settings.segmentSeconds)
        assertEquals(7_000, settings.videoBitrate)
    }

    @Test
    fun rejectsInvalidSegmentAndAudioRanges() {
        val initial = """{"gst":{"enable":true}}"""
        val tooSmallBuffer = LampacGStreamerConfig.read(initial).copy(segmentBuffer = 1)
        val tooManyChannels = LampacGStreamerConfig.read(initial).copy(aacChannels = 9)
        assertTrue(runCatching { LampacGStreamerConfig.update(initial, tooSmallBuffer) }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { LampacGStreamerConfig.update(initial, tooManyChannels) }
            .exceptionOrNull() is IllegalArgumentException)
    }
}
