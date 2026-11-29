package app.jacket.mobile.lampac

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

data class LampacConfigSnapshot(
    val content: String,
    val sha256: String,
    val sizeBytes: Int
)

data class LampacConfigBackup(
    val fileName: String,
    val createdAtMillis: Long,
    val sizeBytes: Long,
    val sha256: String
)

class LampacConfigConflictException : IOException(
    "Конфигурация Lampac изменилась после открытия редактора. Обновите данные перед сохранением."
)

/**
 * Transactional access to the app-private Lampac init.conf.
 *
 * Every native settings write is revision-checked, backed up before mutation,
 * normalized through the Android runtime policy, and committed with an
 * fsync + atomic rename. Unknown upstream keys are never discarded.
 */
class LampacConfigRepository(
    private val serverDirectory: File,
    private val backupDirectory: File
) {
    private val configFile = File(serverDirectory, CONFIG_FILE_NAME)

    fun read(): LampacConfigSnapshot = synchronized(lockFor(configFile)) {
        readCurrent()
    }

    fun save(
        content: String,
        expectedSha256: String? = null
    ): LampacConfigSnapshot = synchronized(lockFor(configFile)) {
        val current = readCurrent()
        checkRevision(current, expectedSha256)

        val normalized = normalize(content)
        if (normalized != current.content) {
            createBackup(current.content)
            writeAtomically(normalized)
        }

        readCurrent()
    }

    fun listBackups(): List<LampacConfigBackup> = synchronized(lockFor(configFile)) {
        if (!backupDirectory.exists()) return@synchronized emptyList()
        requireSafeBackupDirectory()

        backupDirectory.listFiles()
            ?.asSequence()
            ?.filter { file ->
                file.name.matches(BACKUP_NAME_PATTERN) &&
                    Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    file.length() in 1..LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES.toLong()
            }
            ?.mapNotNull { file ->
                runCatching {
                    val content = file.readText(Charsets.UTF_8)
                    validateJson(content)
                    LampacConfigBackup(
                        fileName = file.name,
                        createdAtMillis = file.lastModified(),
                        sizeBytes = file.length(),
                        sha256 = sha256(content)
                    )
                }.getOrNull()
            }
            ?.sortedByDescending { it.createdAtMillis }
            ?.toList()
            .orEmpty()
    }

    fun restore(
        fileName: String,
        expectedCurrentSha256: String? = null
    ): LampacConfigSnapshot = synchronized(lockFor(configFile)) {
        require(fileName.matches(BACKUP_NAME_PATTERN)) {
            "Недопустимое имя резервной копии"
        }
        requireSafeBackupDirectory()

        val backup = File(backupDirectory, fileName)
        require(
            Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                backup.canonicalFile.parentFile == backupDirectory.canonicalFile
        ) {
            "Резервная копия не найдена или недоступна"
        }
        require(backup.length() in 1..LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES.toLong()) {
            "Размер резервной копии недопустим"
        }

        val current = readCurrent()
        checkRevision(current, expectedCurrentSha256)
        val restored = normalize(backup.readText(Charsets.UTF_8))

        if (restored != current.content) {
            createBackup(current.content)
            writeAtomically(restored)
        }
        readCurrent()
    }

    fun deleteBackup(fileName: String) = synchronized(lockFor(configFile)) {
        require(fileName.matches(BACKUP_NAME_PATTERN)) {
            "Недопустимое имя резервной копии"
        }
        requireSafeBackupDirectory()
        val backup = File(backupDirectory, fileName)
        if (!backup.exists()) return@synchronized
        require(
            Files.isRegularFile(backup.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                backup.canonicalFile.parentFile == backupDirectory.canonicalFile
        ) {
            "Нельзя удалить файл за пределами хранилища резервных копий"
        }
        if (!Files.deleteIfExists(backup.toPath())) {
            throw IOException("Не удалось удалить резервную копию")
        }
    }

    private fun readCurrent(): LampacConfigSnapshot {
        require(serverDirectory.isDirectory) { "Каталог Lampac не установлен" }
        require(Files.isRegularFile(configFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Файл init.conf Lampac отсутствует или недоступен"
        }
        require(configFile.canonicalFile.parentFile == serverDirectory.canonicalFile) {
            "Путь init.conf выходит за пределы каталога Lampac"
        }
        val size = configFile.length()
        require(size in 1..LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES.toLong()) {
            "init.conf пуст или превышает лимит 2 МиБ"
        }
        val content = configFile.readText(Charsets.UTF_8)
        validateJson(content)
        return LampacConfigSnapshot(
            content = content,
            sha256 = sha256(content),
            sizeBytes = content.toByteArray(Charsets.UTF_8).size
        )
    }

    private fun normalize(content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        require(bytes.isNotEmpty() && bytes.size <= LampacEmbeddedConfig.MAX_INIT_CONFIG_BYTES) {
            "Файл init.conf должен быть непустым и не превышать 2 МиБ"
        }
        validateJson(content)
        return LampacEmbeddedConfig.prepareImportedConfig(content)
    }

    private fun validateJson(content: String) {
        try {
            JSONObject(content)
        } catch (error: Exception) {
            throw IOException("Файл init.conf не является корректным JSON", error)
        }
    }

    private fun checkRevision(
        current: LampacConfigSnapshot,
        expectedSha256: String?
    ) {
        if (expectedSha256 != null && !current.sha256.equals(expectedSha256, ignoreCase = true)) {
            throw LampacConfigConflictException()
        }
    }

    private fun createBackup(content: String) {
        if (!backupDirectory.exists() && !backupDirectory.mkdirs()) {
            throw IOException("Не удалось создать каталог резервных копий Lampac")
        }
        requireSafeBackupDirectory()

        val random = ByteArray(4).also(secureRandom::nextBytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val name = "init-${System.currentTimeMillis()}-$random.json"
        val target = File(backupDirectory, name)
        val temporary = File(backupDirectory, ".$name.tmp")

        try {
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveAtomically(temporary, target)
        } catch (error: Exception) {
            temporary.delete()
            throw IOException("Не удалось создать резервную копию init.conf", error)
        }

        pruneBackups()
    }

    private fun writeAtomically(content: String) {
        val temporary = File(serverDirectory, ".$CONFIG_FILE_NAME.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            moveAtomically(temporary, configFile)
        } catch (error: Exception) {
            temporary.delete()
            throw IOException("Не удалось атомарно сохранить init.conf Lampac", error)
        }
    }

    private fun pruneBackups() {
        val valid = backupDirectory.listFiles()
            ?.filter { it.name.matches(BACKUP_NAME_PATTERN) && it.isFile && !Files.isSymbolicLink(it.toPath()) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        valid.drop(MAX_BACKUPS).forEach { it.delete() }
    }

    private fun requireSafeBackupDirectory() {
        if (Files.isSymbolicLink(backupDirectory.toPath())) {
            throw IOException("Каталог резервных копий не может быть символической ссылкой")
        }
        if (!backupDirectory.exists() && !backupDirectory.mkdirs()) {
            throw IOException("Не удалось создать каталог резервных копий Lampac")
        }
        require(backupDirectory.isDirectory) { "Хранилище резервных копий недоступно" }
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256(content: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun lockFor(file: File): Any =
        locks.getOrPut(runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)) { Any() }

    companion object {
        const val CONFIG_FILE_NAME = "init.conf"
        const val MAX_BACKUPS = 20

        private val secureRandom = SecureRandom()
        private val locks = ConcurrentHashMap<String, Any>()
        private val BACKUP_NAME_PATTERN = Regex("""^init-\d{13}-[0-9a-f]{8}\.json$""")
    }
}
