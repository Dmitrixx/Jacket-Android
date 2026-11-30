package app.jacket.mobile.lampac

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPlaybackProgressTest {
    private fun session(startIndex: Int = 0): String =
        JSONObject()
            .put("currentIndex", startIndex)
            .put(
                "items",
                JSONArray()
                    .put(JSONObject().put("url", "http://127.0.0.1:19001/episode-1"))
                    .put(JSONObject().put("url", "http://127.0.0.1:19001/episode-2"))
                    .put(JSONObject().put("url", "http://127.0.0.1:19001/episode-3"))
            )
            .toString()

    @Test
    fun resumePositionUsesExactSavedTimeAndKeepsA15SecondEndBuffer() {
        val timeline = JSONObject()
            .put("time", 600.0)
            .put("duration", 2_400.0)
            .put("percent", 25.0)

        assertEquals(600_000L, ExternalPlaybackProgress.resumePositionMillis(timeline))
    }

    @Test
    fun resumePositionFallsBackToSavedPercentWhenExactTimeIsMissing() {
        val timeline = JSONObject()
            .put("duration", 3_600.0)
            .put("percent", 25.0)

        assertEquals(900_000L, ExternalPlaybackProgress.resumePositionMillis(timeline))
    }

    @Test
    fun completedTimelineDoesNotResumeFromTheLastFewSeconds() {
        val timeline = JSONObject()
            .put("time", 2_350.0)
            .put("duration", 2_400.0)
            .put("percent", 98.0)

        assertEquals(0L, ExternalPlaybackProgress.resumePositionMillis(timeline))
    }

    @Test
    fun emptyTimelineDoesNotInventAResumePosition() {
        assertEquals(0L, ExternalPlaybackProgress.resumePositionMillis(JSONObject()))
    }

    @Test
    fun mxPlayerUserStopSavesPositionForReturnedEpisode() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "com.mxtech.intent.result.VIEW",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-2",
                positionMillis = 420_000L,
                durationMillis = 2_400_000L,
                endBy = "user"
            )
        )!!

        assertEquals(1, report.getInt("index"))
        assertEquals(18, report.getInt("percent"))
        assertEquals(420.0, report.getDouble("time"), 0.01)
        assertEquals(2_400.0, report.getDouble("duration"), 0.01)
        assertEquals(listOf(0), report.getJSONArray("completedIndices").toInts())
        assertEquals(listOf(0, 1), report.getJSONArray("openedIndices").toInts())
    }

    @Test
    fun vimuCompletionMarksCurrentAndPreviousPlaylistEpisodesComplete() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "net.gtvbox.videoplayer.result",
                resultCode = 1,
                returnedUrl = "http://127.0.0.1:19001/episode-3",
                positionMillis = 0L,
                durationMillis = 0L,
                endBy = null
            )
        )!!

        assertEquals(2, report.getInt("index"))
        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
        assertEquals(listOf(0, 1), report.getJSONArray("completedIndices").toInts())
        assertEquals(listOf(0, 1, 2), report.getJSONArray("openedIndices").toInts())
    }

    @Test
    fun mxPlayerPlaybackCompletionUsesEndByContract() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "com.mxtech.intent.result.VIEW",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 0L,
                durationMillis = 0L,
                endBy = "playback_completion"
            )
        )!!

        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
        assertEquals(listOf(0), report.getJSONArray("openedIndices").toInts())
    }

    @Test
    fun nearEndPositionIsStoredAsCompleted() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "com.mxtech.intent.result.VIEW",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 2_350_000L,
                durationMillis = 2_400_000L,
                endBy = "user"
            )
        )!!

        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
        assertEquals(2_400.0, report.getDouble("time"), 0.01)
    }

    @Test
    fun vlcResultSavesPlaybackPositionFromExtraFields() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "org.videolan.vlc.player.result",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 510_000L,
                durationMillis = 3_000_000L,
                endBy = null
            )
        )!!

        assertEquals(17, report.getInt("percent"))
        assertEquals(510.0, report.getDouble("time"), 0.01)
        assertFalse(report.getBoolean("ended"))
    }

    @Test
    fun vlcResultWithoutDurationUsesItsSupportedCompletionFallback() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "org.videolan.vlc.player.result",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 510_000L,
                durationMillis = 0L,
                endBy = null
            )
        )!!

        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
    }

    @Test
    fun mpvCompletionWithoutPositionIsRecognized() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "is.xyz.mpv.MPVActivity.result",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 0L,
                durationMillis = 0L,
                endBy = null
            )
        )!!

        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
    }

    @Test
    fun uplayerCompletionFlagMarksEpisodeComplete() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(),
            result = ExternalPlaybackResultInput(
                action = "com.uapplication.uplayer.result",
                resultCode = -1,
                returnedUrl = "http://127.0.0.1:19001/episode-1",
                positionMillis = 1_000L,
                durationMillis = 1_000L,
                endBy = null,
                isEnded = true
            )
        )!!

        assertEquals(100, report.getInt("percent"))
        assertTrue(report.getBoolean("ended"))
    }

    @Test
    fun cancelledOrUnsupportedPlayerWithoutProgressDoesNotOverwriteTimeline() {
        assertNull(
            ExternalPlaybackProgress.buildReport(
                sessionJson = session(),
                result = ExternalPlaybackResultInput(
                    action = null,
                    resultCode = 0,
                    returnedUrl = null,
                    positionMillis = 0L,
                    durationMillis = 0L,
                    endBy = null
                )
            )
        )
    }

    @Test
    fun playerWithoutReturnedUrlFallsBackToTheEpisodeInitiallyLaunched() {
        val report = ExternalPlaybackProgress.buildReport(
            sessionJson = session(startIndex = 1),
            result = ExternalPlaybackResultInput(
                action = "net.gtvbox.vimuhd.result",
                resultCode = 2,
                returnedUrl = null,
                positionMillis = 300_000L,
                durationMillis = 1_800_000L,
                endBy = null
            )
        )!!

        assertEquals(1, report.getInt("index"))
        assertEquals(17, report.getInt("percent"))
        assertEquals(listOf(1), report.getJSONArray("openedIndices").toInts())
    }

    private fun JSONArray.toInts(): List<Int> =
        (0 until length()).map { getInt(it) }
}
