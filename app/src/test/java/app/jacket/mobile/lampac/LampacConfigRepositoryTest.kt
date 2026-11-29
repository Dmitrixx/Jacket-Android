package app.jacket.mobile.lampac

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacConfigRepositoryTest {
    @Test
    fun saveCreatesPrivateBackupAndKeepsAndroidLoopbackListener() {
        withRepository { _, _, repository ->
            val initial = repository.read()
            val edited = JSONObject(initial.content)
                .put("Filmix", JSONObject().put("enable", false).put("token", "secret-token"))
                .toString(2)

            val saved = repository.save(edited, initial.sha256)

            assertNotEquals(initial.sha256, saved.sha256)
            assertEquals("127.0.0.1", JSONObject(saved.content).getJSONObject("listen").getString("ip"))
            assertEquals(9118, JSONObject(saved.content).getJSONObject("listen").getInt("port"))
            assertEquals("secret-token", JSONObject(saved.content).getJSONObject("Filmix").getString("token"))

            val backups = repository.listBackups()
            assertEquals(1, backups.size)
            assertEquals(initial.sha256, backups.single().sha256)
        }
    }

    @Test
    fun staleRevisionCannotOverwriteNewerSettings() {
        withRepository { _, _, repository ->
            val stale = repository.read()
            val newer = JSONObject(stale.content).put("online", JSONObject().put("name", "new-name"))
            repository.save(newer.toString(), stale.sha256)

            val error = runCatching {
                repository.save(
                    JSONObject(stale.content).put("online", JSONObject().put("name", "stale-name")).toString(),
                    stale.sha256
                )
            }.exceptionOrNull()

            assertTrue(error is LampacConfigConflictException)
            assertEquals(
                "new-name",
                JSONObject(repository.read().content).getJSONObject("online").getString("name")
            )
        }
    }

    @Test
    fun restoreBacksUpCurrentConfigurationBeforeReplacingIt() {
        withRepository { _, _, repository ->
            val first = repository.read()
            val configTwo = JSONObject(first.content).put("online", JSONObject().put("name", "second"))
            val second = repository.save(configTwo.toString(), first.sha256)
            val firstBackup = repository.listBackups().single()

            val configThree = JSONObject(second.content).put("online", JSONObject().put("name", "third"))
            repository.save(configThree.toString(), second.sha256)

            val restored = repository.restore(firstBackup.fileName, repository.read().sha256)
            assertEquals(
                JSONObject(first.content).getJSONObject("online").getString("name"),
                JSONObject(restored.content).getJSONObject("online").getString("name")
            )
            assertTrue(repository.listBackups().size >= 3)
        }
    }

    @Test
    fun rejectsInvalidJsonWithoutChangingCurrentConfigOrCreatingBackup() {
        withRepository { _, _, repository ->
            val initial = repository.read()
            val error = runCatching { repository.save("{not-json", initial.sha256) }.exceptionOrNull()

            assertTrue(error is java.io.IOException)
            assertEquals(initial.sha256, repository.read().sha256)
            assertTrue(repository.listBackups().isEmpty())
        }
    }

    @Test
    fun backupRestoreRejectsTraversalAndIgnoresMalformedBackupFiles() {
        withRepository { _, backupDir, repository ->
            val error = runCatching {
                repository.restore("../init.conf", repository.read().sha256)
            }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)

            assertTrue(backupDir.mkdirs() || backupDir.isDirectory)
            File(backupDir, "init-0000000000000-deadbeef.json").writeText("{broken")
            assertFalse(repository.listBackups().any { it.fileName.contains("deadbeef") })
        }
    }

    @Test
    fun globalProxyProfilesSurviveTransactionalConfigurationSave() {
        withRepository { _, _, repository ->
            val initial = repository.read()
            val profile = JSONObject()
                .put("name", "UK-RU")
                .put("pattern", "\\.example\\.com")
                .put("list", org.json.JSONArray(listOf("http://127.0.0.1:8080")))
                .put("useAuth", true)
                .put("username", "proxy-user")
                .put("password", "proxy-pass")
                .put("BypassOnLocal", true)
                .put("maxRequestError", 3)
            val updated = JSONObject(initial.content)
                .put("globalproxy", org.json.JSONArray().put(profile))

            val saved = repository.save(updated.toString(), initial.sha256)
            val restored = JSONObject(saved.content).getJSONArray("globalproxy").getJSONObject(0)

            assertEquals("UK-RU", restored.getString("name"))
            assertEquals("\\.example\\.com", restored.getString("pattern"))
            assertEquals("http://127.0.0.1:8080", restored.getJSONArray("list").getString(0))
            assertEquals("proxy-user", restored.getString("username"))
            assertEquals("proxy-pass", restored.getString("password"))
            assertTrue(restored.getBoolean("BypassOnLocal"))
            assertEquals(3, restored.getInt("maxRequestError"))
            assertEquals(1, repository.listBackups().size)
        }
    }

    private fun withRepository(block: (File, File, LampacConfigRepository) -> Unit) {
        val root = Files.createTempDirectory("lampac-config-repository").toFile()
        val server = File(root, "server").apply { mkdirs() }
        val backups = File(root, "private/backups")
        File(server, "init.conf").writeText(LampacEmbeddedConfig.buildJson())
        try {
            block(server, backups, LampacConfigRepository(server, backups))
        } finally {
            root.deleteRecursively()
        }
    }
}
