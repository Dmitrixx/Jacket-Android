package app.jacket.mobile.lampac

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/** Data returned by Android's Activity Result contract after an external player closes. */
internal data class ExternalPlaybackResultInput(
    val action: String?,
    val resultCode: Int,
    val returnedUrl: String?,
    val positionMillis: Long,
    val durationMillis: Long,
    val endBy: String?,
    val isEnded: Boolean = false
)

/**
 * Converts the result contracts used by MX Player and ViMu into a small report
 * that the still-live Lampa WebView can apply to its own Timeline store.
 */
internal object ExternalPlaybackProgress {
    private const val MX_RESULT_ACTION = "com.mxtech.intent.result.VIEW"
    private const val VLC_RESULT_ACTION = "org.videolan.vlc.player.result"
    private const val DDD_RESULT_ACTION = "top.rootu.dddplayer.intent.result.VIEW"
    private const val UPLAYER_RESULT_ACTION = "com.uapplication.uplayer.result"
    private val UPLAYER_RESULT_ACTIONS = setOf(
        UPLAYER_RESULT_ACTION,
        "com.uapplication.uplayer.beta.result"
    )
    private val MPV_RESULT_ACTIONS = setOf(
        "is.xyz.mpv.MPVActivity.result",
        "is.xyz.mpv.nightly.MPVActivity.result",
        "is.xyz.mpv.debug.MPVActivity.result",
        "live.mehiz.mpvkt.MPVActivity.result"
    )
    private val VIMU_RESULT_ACTIONS = setOf(
        "net.gtvbox.videoplayer.result",
        "net.gtvbox.vimuhd.result"
    )

    private const val RESULT_OK = -1
    private const val RESULT_CANCELED = 0
    private const val RESULT_FIRST_USER = 1
    private const val RESULT_VIMU_ENDED = 2
    private const val RESULT_VIMU_START = 3

    /** Resolve the saved Lampa resume point into Android Intent milliseconds. */
    fun resumePositionMillis(timeline: JSONObject?): Long {
        if (timeline == null) return 0L

        val timeSeconds = timeline.optDouble("time", 0.0)
            .takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val durationSeconds = timeline.optDouble("duration", 0.0)
            .takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val savedPercent = timeline.optDouble("percent", -1.0)
            .takeIf { it.isFinite() && it >= 0.0 } ?: -1.0
        val positionSeconds = when {
            timeSeconds > 0.0 -> timeSeconds
            savedPercent > 0.0 && durationSeconds > 0.0 -> durationSeconds * savedPercent / 100.0
            else -> 0.0
        }
        if (positionSeconds <= 10.0) return 0L

        val effectivePercent = when {
            savedPercent >= 0.0 -> savedPercent
            durationSeconds > 0.0 -> positionSeconds * 100.0 / durationSeconds
            else -> 0.0
        }
        // Match Lampa's native resume policy: completed/near-completed episodes
        // start from the beginning instead of reopening the final seconds.
        if (effectivePercent >= 90.0) return 0L

        val safePosition = if (durationSeconds > 0.0) {
            minOf(positionSeconds, (durationSeconds - 15.0).coerceAtLeast(0.0))
        } else {
            positionSeconds
        }
        return (safePosition * 1000.0).toLong().coerceAtLeast(0L)
    }

    /**
     * Session JSON shape:
     * { "currentIndex": 0, "items": [{"url": "..."}] }
     *
     * Report JSON contains the selected item, progress in seconds, and indices
     * that should be marked as opened/completed after playlist auto-next.
     */
    fun buildReport(
        sessionJson: String,
        result: ExternalPlaybackResultInput
    ): JSONObject? {
        val session = runCatching { JSONObject(sessionJson) }.getOrNull() ?: return null
        val items = session.optJSONArray("items") ?: JSONArray()
        if (items.length() == 0) return null

        val startIndex = session.optInt("currentIndex", 0).coerceIn(0, items.length() - 1)
        val endBy = result.endBy.orEmpty()
        val vimuResult = result.action in VIMU_RESULT_ACTIONS
        val mxResult = result.action == MX_RESULT_ACTION
        val vlcResult = result.action == VLC_RESULT_ACTION
        val dddResult = result.action == DDD_RESULT_ACTION
        val uplayerResult = result.action in UPLAYER_RESULT_ACTIONS
        val mpvResult = result.action in MPV_RESULT_ACTIONS

        val noDurationButPosition = result.positionMillis > 0L && result.durationMillis <= 0L
        val completion = endBy == "playback_completion" ||
            result.resultCode == RESULT_FIRST_USER ||
            uplayerResult && result.resultCode == RESULT_OK && result.isEnded ||
            dddResult && result.resultCode == RESULT_OK &&
                result.positionMillis == 0L && result.durationMillis == 0L ||
            mpvResult && result.resultCode == RESULT_OK &&
                result.positionMillis == 0L && result.durationMillis == 0L ||
            vlcResult && result.resultCode == RESULT_OK && noDurationButPosition

        val hasPosition = result.positionMillis > 0L && result.durationMillis > 0L
        val validPartialResult = when {
            mxResult -> result.resultCode == RESULT_OK && endBy == "user" && hasPosition
            vimuResult -> result.resultCode in setOf(
                RESULT_CANCELED,
                RESULT_VIMU_ENDED,
                RESULT_VIMU_START
            ) && hasPosition
            vlcResult -> result.resultCode == RESULT_OK && (hasPosition || noDurationButPosition)
            dddResult -> result.resultCode == RESULT_OK && hasPosition
            uplayerResult -> result.resultCode == RESULT_OK && hasPosition
            mpvResult -> result.resultCode == RESULT_OK && result.durationMillis > 0L
            else -> result.resultCode in setOf(
                RESULT_OK,
                RESULT_CANCELED,
                RESULT_VIMU_ENDED,
                RESULT_VIMU_START
            ) && hasPosition
        }
        if (!completion && !validPartialResult) return null

        val returnedUrl = result.returnedUrl.orEmpty()
        val returnedIndex = if (returnedUrl.isBlank()) {
            -1
        } else {
            (0 until items.length()).firstOrNull { index ->
                items.optJSONObject(index)?.optString("url") == returnedUrl
            } ?: -1
        }
        val currentIndex = (if (returnedIndex >= 0) returnedIndex else startIndex)
            .coerceIn(0, items.length() - 1)

        val reachedEndCredits = noDurationButPosition && vlcResult ||
            hasPosition &&
            result.positionMillis.toDouble() / result.durationMillis.toDouble() >= 0.96
        val ended = completion || reachedEndCredits
        val durationSeconds = result.durationMillis.coerceAtLeast(0L) / 1000.0
        val positionSeconds = when {
            ended && result.durationMillis > 0L -> durationSeconds
            else -> result.positionMillis.coerceAtLeast(0L) / 1000.0
        }
        val percent = when {
            ended -> 100
            hasPosition -> (result.positionMillis.toDouble() * 100.0 /
                result.durationMillis.toDouble()).roundToInt().coerceIn(0, 99)
            else -> 0
        }

        val completedIndices = if (currentIndex > startIndex) {
            (startIndex until currentIndex).toList()
        } else {
            emptyList()
        }
        val openedIndices = buildList {
            addAll(completedIndices)
            if ((hasPosition || ended) && currentIndex !in this) add(currentIndex)
        }

        return JSONObject()
            .put("index", currentIndex)
            .put("startIndex", startIndex)
            .put("percent", percent)
            .put("time", positionSeconds)
            .put("duration", durationSeconds)
            .put("ended", ended)
            .put("openedIndices", JSONArray(openedIndices))
            .put("completedIndices", JSONArray(completedIndices))
    }
}
