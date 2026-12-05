package app.jacket.mobile.lampac

import android.content.res.AssetManager
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Bridges the upstream Potok ES-module extension to Lampa's classic plugin loader.
 * The upstream Potok backend remains unchanged; only a classic Lampa client
 * adapter is copied into its existing static-resource route.
 */
internal object LampacPotokCompatibilityPatches {
    private const val ORIGINAL_NAKED_GUN_FILES = """
        "media.js",
        "state.js",
        "stream-source.js",
        "ui.js"
"""
    private const val PATCHED_NAKED_GUN_FILES = """
        "media.js",
        "state.js",
        "stream-source.js",
        "ui.js",
        "lampa-client.js"
"""

    data class Report(
        val moduleFound: Boolean,
        val controllerUpdated: Boolean,
        val controllerAlreadyPatched: Boolean,
        val clientAssetUpdated: Boolean,
        val clientAssetAlreadyCurrent: Boolean
    ) {
        val ready: Boolean
            get() = moduleFound &&
                (controllerUpdated || controllerAlreadyPatched) &&
                (clientAssetUpdated || clientAssetAlreadyCurrent)
    }

    fun apply(serverDirectory: File, assets: AssetManager): Report {
        val moduleDirectory = File(serverDirectory, "module/Potok")
        if (!moduleDirectory.isDirectory) {
            return Report(
                moduleFound = false,
                controllerUpdated = false,
                controllerAlreadyPatched = false,
                clientAssetUpdated = false,
                clientAssetAlreadyCurrent = false
            )
        }

        val controller = File(moduleDirectory, "Controller.cs")
        if (!controller.isFile) {
            throw IOException("Не найден Controller.cs модуля Potok")
        }

        val originalController = controller.readText(Charsets.UTF_8)
        val patchedController = patchControllerSource(originalController)
        val controllerUpdated = patchedController != originalController
        if (controllerUpdated) writeAtomically(controller, patchedController)

        val targetDirectory = File(moduleDirectory, "the-naked-gun")
        if (!targetDirectory.exists() && !targetDirectory.mkdirs()) {
            throw IOException("Не удалось создать каталог клиента Potok")
        }
        require(targetDirectory.canonicalFile.toPath().startsWith(moduleDirectory.canonicalFile.toPath())) {
            "Путь клиента Potok выходит за пределы модуля"
        }

        val targetAsset = File(targetDirectory, "lampa-client.js")
        val bytes = assets.open("potok-lampa.js").use { input ->
            input.readBytes()
        }
        val currentBytes = if (targetAsset.isFile) targetAsset.readBytes() else null
        val assetUpdated = !bytes.contentEquals(currentBytes)
        if (assetUpdated) writeBytesAtomically(targetAsset, bytes)

        return Report(
            moduleFound = true,
            controllerUpdated = controllerUpdated,
            controllerAlreadyPatched = !controllerUpdated,
            clientAssetUpdated = assetUpdated,
            clientAssetAlreadyCurrent = !assetUpdated
        )
    }

    internal fun patchControllerSource(source: String): String {
        val oldCount = source.windowed(ORIGINAL_NAKED_GUN_FILES.length, step = 1)
            .count { it == ORIGINAL_NAKED_GUN_FILES }
        val newCount = source.windowed(PATCHED_NAKED_GUN_FILES.length, step = 1)
            .count { it == PATCHED_NAKED_GUN_FILES }

        require(!(oldCount > 0 && newCount > 0)) {
            "Controller.cs Potok содержит одновременно старый и исправленный список ресурсов."
        }
        require(oldCount <= 1 && newCount <= 1) {
            "В Controller.cs Potok изменилось количество списков ресурсов."
        }
        if (newCount == 1) return source
        require(oldCount == 1) {
            "Не найден ожидаемый список ресурсов The Naked Gun в Controller.cs Potok."
        }
        return source.replace(ORIGINAL_NAKED_GUN_FILES, PATCHED_NAKED_GUN_FILES)
    }

    private fun writeAtomically(target: File, content: String) {
        writeBytesAtomically(target, content.toByteArray(Charsets.UTF_8))
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val temporary = Files.createTempFile(target.parentFile.toPath(), ".potok-", ".tmp")
        try {
            Files.write(temporary, bytes)
            try {
                Files.move(
                    temporary,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
