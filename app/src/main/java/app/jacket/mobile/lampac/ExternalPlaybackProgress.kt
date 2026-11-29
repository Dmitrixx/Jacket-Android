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
    val endBy: String?
)

/**
 * Converts the result contracts used by MX Player and ViMu into a small report
 * that the still-live Lampa WebView can apply to its own Timeline store.
 */
internal object ExternalPlaybackProgress {
    private const val MX_RESULT_ACTION = "com.mxtech.intent.result.VIEW"
    private val VIMU_RESULT_ACTIONS = setOf(
        "net.gtvbox.videoplayer.result",
        "net.gtvbox.vimuhd.result"
    )

    private const val RESULT_OK = -1
    private const val RESULT_CANCELED = 0
    private const val RESULT_FIRST_USER = 1
    private const val RESULT_VIMU_ENDED = 2
    private const val RESULT_VIMU_START = 3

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

        val completion = endBy == "playback_completion" ||
            vimuResult && result.resultCode == RESULT_FIRST_USER ||
            !mxResult && !vimuResult && result.resultCode == RESULT_FIRST_USER

        val hasPosition = result.positionMillis > 0L && result.durationMillis > 0L
        val validPartialResult = when {
            mxResult -> result.resultCode == RESULT_OK && endBy == "user" && hasPosition
            vimuResult -> result.resultCode in setOf(
                RESULT_CANCELED,
                RESULT_VIMU_ENDED,
                RESULT_VIMU_START
            ) && hasPosition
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

        val reachedEndCredits = hasPosition &&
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
            .put("percent", percent)
            .put("time", positionSeconds)
            .put("duration", durationSeconds)
            .put("ended", ended)
            .put("openedIndices", JSONArray(openedIndices))
            .put("completedIndices", JSONArray(completedIndices))
    }
}
