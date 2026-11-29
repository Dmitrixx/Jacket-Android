package app.jacket.mobile.lampac

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI

/**
 * Authentication and per-tracker routing settings for an upstream JacRed indexer.
 * Secrets remain in the app-private init.conf and are never logged.
 */
data class LampacTrackerAuth(
    val id: String,
    val enabled: Boolean,
    val username: String,
    val password: String,
    val host: String = "",
    val useProxy: Boolean = false,
    val useProxyStream: Boolean = false,
    val globalNameProxy: String = "",
    val availableProxyNames: List<String> = emptyList()
)

/**
 * JacRed's tracker catalog mirrors the current upstream JacConf defaults.
 *
 * The application keeps Megapeer enabled by default for compatibility with
 * the existing Android profile. Existing explicit host/enable values always
 * win, so a server update cannot overwrite user choices or custom mirrors.
 */
object LampacTrackerConfig {
    private data class TrackerDefinition(
        val id: String,
        val host: String,
        val enabledByDefault: Boolean = true
    )

    private val definitions = listOf(
        TrackerDefinition("Rutor", "https://rutor.info"),
        TrackerDefinition("Megapeer", "https://megapeer.vip", enabledByDefault = true),
        TrackerDefinition("TorrentBy", "https://torrent.by"),
        TrackerDefinition("Kinozal", "https://kinozal.tv"),
        TrackerDefinition("NNMClub", "https://nnmclub.to"),
        TrackerDefinition("Bitru", "https://bitru.org"),
        TrackerDefinition("Toloka", "https://toloka.to"),
        TrackerDefinition("Rutracker", "https://rutracker.org"),
        TrackerDefinition("BigFanGroup", "https://bigfangroup.org"),
        TrackerDefinition("Selezen", "https://open.selezen.org"),
        TrackerDefinition("Lostfilm", "https://www.lostfilm.tv"),
        TrackerDefinition("Anilibria", "https://www.anilibria.tv"),
        TrackerDefinition("Animelayer", "http://animelayer.ru"),
        TrackerDefinition("Anifilm", "https://anifilm.pro")
    )

    val TRACKER_IDS: List<String> = definitions.map { it.id }

    fun read(content: String): List<LampacTrackerAuth> {
        val root = parseConfig(content)
        val jackett = root.optJSONObject("JacRed")?.optJSONObject("Jackett")
        val proxyNames = root.optJSONArray("globalproxy")
            ?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it)?.optString("name")?.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
            }
            .orEmpty()

        return definitions.map { definition ->
            val tracker = jackett?.optJSONObject(definition.id)
            val login = tracker?.optJSONObject("login")
            val selectedProxy = tracker?.optString("globalnameproxy").orEmpty().trim()
            val availableNames = if (selectedProxy.isNotBlank() && selectedProxy !in proxyNames) {
                proxyNames + selectedProxy
            } else {
                proxyNames
            }

            LampacTrackerAuth(
                id = definition.id,
                enabled = tracker?.optBoolean("enable", definition.enabledByDefault)
                    ?: definition.enabledByDefault,
                username = login?.optString("u").orEmpty(),
                password = login?.optString("p").orEmpty(),
                host = tracker?.optString("host").orEmpty().ifBlank { definition.host },
                useProxy = tracker?.optBoolean("useproxy", false) ?: false,
                useProxyStream = tracker?.optBoolean("useproxystream", false) ?: false,
                globalNameProxy = selectedProxy,
                availableProxyNames = availableNames
            )
        }
    }

    /**
     * Creates the canonical JacRed Jackett section for a fresh Android config.
     * All upstream tracker endpoints are present, including currently disabled
     * ones, so the native settings screen never creates host-less entries.
     */
    internal fun defaultJackettConfig(): JSONObject = JSONObject()
        .put("search_lang", "query")
        .put("timeoutSeconds", 8)
        .also { ensureDefaults(it) }

    /**
     * Adds missing upstream tracker defaults without overwriting existing data.
     * Returns true only when the supplied JSON object was changed.
     */
    internal fun ensureDefaults(jackett: JSONObject): Boolean {
        var changed = false
        definitions.forEach { definition ->
            val tracker = jackett.optJSONObject(definition.id) ?: JSONObject().also {
                jackett.put(definition.id, it)
                changed = true
            }
            if (tracker.optString("host").isBlank()) {
                tracker.put("host", definition.host)
                changed = true
            }
            if (!tracker.has("enable")) {
                tracker.put("enable", definition.enabledByDefault)
                changed = true
            }
        }
        return changed
    }

    /** Updates auth and proxy flags while preserving every other tracker property. */
    fun update(content: String, settings: List<LampacTrackerAuth>): String {
        val root = parseConfig(content)
        val jacRed = root.optJSONObject("JacRed") ?: JSONObject().also { root.put("JacRed", it) }
        if (!jacRed.has("typesearch")) jacRed.put("typesearch", "jackett")
        if (!jacRed.has("disableJackett")) jacRed.put("disableJackett", false)
        val jackett = jacRed.optJSONObject("Jackett")
            ?: JSONObject().also { jacRed.put("Jackett", it) }

        ensureDefaults(jackett)

        val proxyNames = root.optJSONArray("globalproxy")
            ?.let { array ->
                (0 until array.length())
                    .mapNotNull { array.optJSONObject(it)?.optString("name")?.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()
            }
            .orEmpty()
        val seen = HashSet<String>()

        settings.forEach { item ->
            val definition = definitions.firstOrNull { it.id == item.id }
                ?: throw IllegalArgumentException("Неизвестный торрент-трекер: ${item.id}")
            require(seen.add(item.id)) { "Повторяется настройка трекера: ${item.id}" }

            val tracker = jackett.optJSONObject(item.id) ?: JSONObject().also {
                jackett.put(item.id, it)
            }
            val host = item.host.trim().ifBlank { definition.host }
            validateTrackerHost(host, item.id)
            tracker.put("host", host)
            tracker.put("enable", item.enabled)

            val login = tracker.optJSONObject("login") ?: JSONObject()
            val username = item.username.trim()
            if (username.isBlank()) login.remove("u") else login.put("u", username)
            if (item.password.isBlank()) login.remove("p") else login.put("p", item.password)
            if (login.length() == 0) tracker.remove("login") else tracker.put("login", login)

            tracker.put("useproxy", item.useProxy)
            tracker.put("useproxystream", item.useProxyStream)
            val globalName = item.globalNameProxy.trim()
            require(globalName.isBlank() || globalName in proxyNames) {
                "Профиль прокси «$globalName» для ${item.id} не найден в globalproxy"
            }
            if (globalName.isBlank()) tracker.remove("globalnameproxy")
            else tracker.put("globalnameproxy", globalName)
        }

        val updated = root.toString(2)
        require(updated.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_BYTES) {
            "Обновлённый init.conf превышает лимит 2 МиБ"
        }
        return updated
    }

    private fun validateTrackerHost(host: String, trackerId: String) {
        val uri = runCatching { URI(host) }.getOrNull()
        require(
            uri != null &&
                uri.scheme?.lowercase() in setOf("http", "https") &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        ) {
            "Для $trackerId укажите корректный HTTP/HTTPS адрес без логина и пароля"
        }
    }

    private fun parseConfig(content: String): JSONObject {
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= MAX_CONFIG_BYTES) {
            "init.conf пуст или превышает лимит 2 МиБ"
        }
        return try {
            JSONObject(content)
        } catch (error: Exception) {
            throw IOException("Не удалось прочитать JSON init.conf Lampac", error)
        }
    }

    private const val MAX_CONFIG_BYTES = 2 * 1024 * 1024
}
