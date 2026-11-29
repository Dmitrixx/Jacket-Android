package app.jacket.mobile.lampac

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LampacTrackerConfigTest {
    private val initial = """
        {
          "listen": { "ip": "127.0.0.1", "port": 9118 },
          "Filmix": { "enable": true, "host": "https://fxapp.biz" },
          "JacRed": {
            "typesearch": "jackett",
            "disableJackett": false,
            "Jackett": {
              "Rutracker": {
                "host": "https://rutracker.org", "enable": true,
                "cookie": "keep-this-cookie", "priority": "torrent",
                "login": { "u": "old-user", "p": "old-pass" }
              },
              "Toloka": { "host": "https://toloka.to", "enable": false },
              "Rutor": { "host": "https://rutor.info", "enable": true }
            }
          }
        }
    """.trimIndent()

    @Test
    fun readsFullUpstreamTrackerCatalogWithHostsAndDefaults() {
        val settings = LampacTrackerConfig.read(initial).associateBy { it.id }
        assertEquals(14, settings.size)
        assertEquals("old-user", settings.getValue("Rutracker").username)
        assertEquals("old-pass", settings.getValue("Rutracker").password)
        assertFalse(settings.getValue("Toloka").enabled)
        assertTrue(settings.getValue("Kinozal").enabled)
        assertEquals("https://kinozal.tv", settings.getValue("Kinozal").host)
        assertEquals("https://torrent.by", settings.getValue("TorrentBy").host)
        assertEquals("https://open.selezen.org", settings.getValue("Selezen").host)
        assertEquals("", settings.getValue("Kinozal").username)
        assertFalse(settings.getValue("Kinozal").useProxy)
    }

    @Test
    fun updatesCredentialsAndPreservesOtherJacredAndLampacValues() {
        val settings = LampacTrackerConfig.read(initial).map { tracker ->
            when (tracker.id) {
                "Rutracker" -> tracker.copy(username = "new-user", password = "new-pass")
                "Toloka" -> tracker.copy(enabled = true, username = "toloka-user")
                else -> tracker
            }
        }
        val updated = JSONObject(LampacTrackerConfig.update(initial, settings))
        val jackett = updated.getJSONObject("JacRed").getJSONObject("Jackett")
        val rutracker = jackett.getJSONObject("Rutracker")
        val toloka = jackett.getJSONObject("Toloka")
        assertEquals("https://rutracker.org", rutracker.getString("host"))
        assertEquals("keep-this-cookie", rutracker.getString("cookie"))
        assertEquals("torrent", rutracker.getString("priority"))
        assertEquals("new-user", rutracker.getJSONObject("login").getString("u"))
        assertEquals("new-pass", rutracker.getJSONObject("login").getString("p"))
        assertTrue(toloka.getBoolean("enable"))
        assertEquals("toloka-user", toloka.getJSONObject("login").getString("u"))
        assertTrue(jackett.getJSONObject("Rutor").getBoolean("enable"))
        assertEquals("https://kinozal.tv", jackett.getJSONObject("Kinozal").getString("host"))
        assertEquals(9118, updated.getJSONObject("listen").getInt("port"))
        assertEquals("https://fxapp.biz", updated.getJSONObject("Filmix").getString("host"))
    }

    @Test
    fun assignsGlobalProxyToIndividualTrackerAndKeepsOriginalMetadata() {
        val source = JSONObject(initial)
            .put(
                "globalproxy",
                JSONArray().put(
                    JSONObject()
                        .put("name", "EU-stream")
                        .put("pattern", ".*")
                        .put("list", JSONArray().put("http://127.0.0.1:8080"))
                )
            )
            .toString()
        val settings = LampacTrackerConfig.read(source).map { tracker ->
            if (tracker.id == "Rutracker") tracker.copy(
                useProxy = true,
                useProxyStream = true,
                globalNameProxy = "EU-stream"
            ) else tracker
        }

        val rutracker = JSONObject(LampacTrackerConfig.update(source, settings))
            .getJSONObject("JacRed").getJSONObject("Jackett").getJSONObject("Rutracker")
        assertTrue(rutracker.getBoolean("useproxy"))
        assertTrue(rutracker.getBoolean("useproxystream"))
        assertEquals("EU-stream", rutracker.getString("globalnameproxy"))
        assertEquals("keep-this-cookie", rutracker.getString("cookie"))
    }

    @Test
    fun refusesUnknownProxyAndInvalidTrackerHost() {
        val source = JSONObject(initial)
            .put("globalproxy", JSONArray())
            .toString()
        val proxySettings = LampacTrackerConfig.read(source).map { tracker ->
            if (tracker.id == "Rutracker") tracker.copy(globalNameProxy = "missing") else tracker
        }
        assertTrue(runCatching { LampacTrackerConfig.update(source, proxySettings) }
            .exceptionOrNull() is IllegalArgumentException)

        val invalidHost = LampacTrackerConfig.read(source).map { tracker ->
            if (tracker.id == "Rutracker") tracker.copy(host = "file:///etc/passwd") else tracker
        }
        assertTrue(runCatching { LampacTrackerConfig.update(source, invalidHost) }
            .exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun blankCredentialsAreRemovedWithoutRemovingTrackerOrCookie() {
        val settings = LampacTrackerConfig.read(initial).map { tracker ->
            if (tracker.id == "Rutracker") tracker.copy(username = "", password = "") else tracker
        }
        val rutracker = JSONObject(LampacTrackerConfig.update(initial, settings))
            .getJSONObject("JacRed").getJSONObject("Jackett").getJSONObject("Rutracker")
        assertFalse(rutracker.has("login"))
        assertEquals("keep-this-cookie", rutracker.getString("cookie"))
    }

    @Test
    fun rejectsUnknownTrackerIds() {
        val error = runCatching {
            LampacTrackerConfig.update(initial, listOf(LampacTrackerAuth("Unknown", true, "user", "pass")))
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun ensureDefaultsFillsOnlyMissingTrackerSettings() {
        val jackett = JSONObject()
            .put("Rutracker", JSONObject().put("host", "https://custom.example").put("enable", false))
        val changed = LampacTrackerConfig.ensureDefaults(jackett)
        assertTrue(changed)
        assertEquals("https://custom.example", jackett.getJSONObject("Rutracker").getString("host"))
        assertFalse(jackett.getJSONObject("Rutracker").getBoolean("enable"))
        assertEquals("https://rutor.info", jackett.getJSONObject("Rutor").getString("host"))
        assertTrue(jackett.getJSONObject("Rutor").getBoolean("enable"))
    }
}
