package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Repairs TorrServer's architecture selection inside the full Lampac runtime.
 *
 * PRoot runs a Debian userspace matching the Android app ABI, but uname reports
 * the host kernel architecture. On an ARM32 Android build with an ARM64 kernel,
 * the upstream module can therefore download an ARM64 TorrServer executable
 * into a 32-bit ARM userspace. The child process then fails to start, which
 * can make the TorrServer route return HTTP 500. RuntimeInformation.ProcessArchitecture reports the actual
 * .NET process/userspace architecture and is the correct source for this choice.
 */
internal object LampacTorrServerCompatibilityPatches {
    private const val ORIGINAL_ARCH_DETECTION =
        """string arch = uname.Contains("x86_64") ? "amd64" : (uname.Contains("i386") || uname.Contains("i686")) ? "386" : uname.Contains("aarch64") ? "arm64" : uname.Contains("armv7") ? "arm7" : uname.Contains("armv6") ? "arm5" : "amd64";"""

    private const val PATCHED_ARCH_DETECTION = """string arch = System.Runtime.InteropServices.RuntimeInformation.ProcessArchitecture switch
{
    System.Runtime.InteropServices.Architecture.X64 => "amd64",
    System.Runtime.InteropServices.Architecture.X86 => "386",
    System.Runtime.InteropServices.Architecture.Arm64 => "arm64",
    System.Runtime.InteropServices.Architecture.Arm => uname.Contains("armv6") ? "arm5" : "arm7",
    _ => "amd64"
};"""
    private const val ORIGINAL_INSTALL_START = """            async Task install()
            {
                try
                {
                    if (conf.releases == "latest")"""
    private const val PATCHED_INSTALL_START = """            async Task install()
            {
                try
                {
                    string assetMarkerPath = Path.Combine(homedir, ".lampa-torrserver-asset");
                    string desiredAssetMarker = conf.releases + "|" + downloadUrl;
                    string installedAssetMarker = File.Exists(assetMarkerPath) ? File.ReadAllText(assetMarkerPath) : null;
                    if (File.Exists(tspath) &&
                        !string.Equals(installedAssetMarker, desiredAssetMarker, StringComparison.Ordinal))
                    {
                        File.Delete(tspath);
                    }

                    if (conf.releases == "latest")"""

    private const val ORIGINAL_WINDOWS_DOWNLOAD = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (!success)
                                File.Delete(tspath);"""
    private const val PATCHED_WINDOWS_DOWNLOAD = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (success)
                                File.WriteAllText(assetMarkerPath, desiredAssetMarker);
                            else
                                File.Delete(tspath);"""

    private const val ORIGINAL_LINUX_DOWNLOAD = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (success)
                                Bash.Comand($"chmod +x {tspath}");
                            else
                                Bash.Comand($"rm -f {tspath}");"""
    private const val PATCHED_LINUX_DOWNLOAD = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (success)
                            {
                                Bash.Comand($"chmod +x {tspath}");
                                File.WriteAllText(assetMarkerPath, desiredAssetMarker);
                                Log.Information("TorrServer binary downloaded: {Asset}", Path.GetFileName(downloadUrl));
                            }
                            else
                            {
                                Log.Error("TorrServer binary download failed: {Asset}", Path.GetFileName(downloadUrl));
                                Bash.Comand($"rm -f {tspath}");
                            }"""

    private const val ORIGINAL_STDERR_HANDLER =
        """                    tsprocess.ErrorDataReceived += (sender, args) => { };"""
    private const val PATCHED_STDERR_HANDLER = """                    tsprocess.ErrorDataReceived += (sender, args) =>
                    {
                        if (!string.IsNullOrWhiteSpace(args.Data))
                            Log.Error("TorrServer stderr: {Message}", args.Data);
                    };"""

    private const val ORIGINAL_WAIT_BLOCK = """                    await tsprocess.WaitForExitAsync();
                }
                catch (Exception ex)"""
    private const val PATCHED_WAIT_BLOCK = """                    await tsprocess.WaitForExitAsync();
                    Log.Warning("TorrServer process exited with code {ExitCode}", tsprocess.ExitCode);
                }
                catch (Exception ex)"""


    data class Report(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int,
        val unrecognizedFiles: Int,
        val incompatibleBinaryRemoved: Boolean
    )

    fun apply(serverDirectory: File, architecture: LampacRuntimeArchitecture): Report {
        val roots = listOf(
            File(serverDirectory, "module"),
            File(serverDirectory, "mods")
        ).filter { it.isDirectory }

        val sources = roots.flatMap { root ->
            root.walkTopDown()
                .maxDepth(5)
                .filter { file ->
                    file.isFile &&
                        file.name == "ModInit.cs" &&
                        file.parentFile?.name?.equals("TorrServer", ignoreCase = true) == true
                }
                .toList()
        }.distinctBy {
            runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)
        }

        var updated = 0
        var alreadyPatched = 0
        var unrecognized = 0

        sources.forEach { sourceFile ->
            val original = sourceFile.readText(Charsets.UTF_8)
            val patched = runCatching { patchTorrServerArchitectureSource(original) }.getOrNull()
            when {
                patched == null -> unrecognized += 1
                patched == original -> alreadyPatched += 1
                else -> {
                    writeAtomically(sourceFile, patched)
                    updated += 1
                }
            }
        }

        // A previous app version may already have cached the wrong-ABI binary.
        // Remove only a binary whose ELF class/machine does not match the PRoot
        // userspace; TorrServer will download the correct release on next start.
        val patchReady = sources.isNotEmpty() &&
            unrecognized == 0 &&
            updated + alreadyPatched == sources.size
        val removed = patchReady && removeIncompatibleBinary(serverDirectory, architecture)

        return Report(
            filesFound = sources.size,
            updatedFiles = updated,
            alreadyPatchedFiles = alreadyPatched,
            unrecognizedFiles = unrecognized,
            incompatibleBinaryRemoved = removed
        )
    }

    internal fun patchTorrServerArchitectureSource(source: String): String {
        val lineEnding = when {
            "\r\n" in source -> "\r\n"
            '\r' in source -> "\r"
            else -> "\n"
        }
        var patched = source.replace("\r\n", "\n").replace('\r', '\n')
        patched = replaceRequired(
            patched,
            ORIGINAL_ARCH_DETECTION,
            PATCHED_ARCH_DETECTION,
            "выбор архитектуры"
        )
        patched = replaceRequired(
            patched,
            ORIGINAL_INSTALL_START,
            PATCHED_INSTALL_START,
            "маркер версии и GStreamer-бинарника"
        )
        patched = replaceRequired(
            patched,
            ORIGINAL_WINDOWS_DOWNLOAD,
            PATCHED_WINDOWS_DOWNLOAD,
            "маркер загрузки Windows"
        )
        patched = replaceRequired(
            patched,
            ORIGINAL_LINUX_DOWNLOAD,
            PATCHED_LINUX_DOWNLOAD,
            "маркер загрузки Linux"
        )
        patched = replaceRequired(
            patched,
            ORIGINAL_STDERR_HANDLER,
            PATCHED_STDERR_HANDLER,
            "журнал ошибок TorrServer"
        )
        patched = replaceRequired(
            patched,
            ORIGINAL_WAIT_BLOCK,
            PATCHED_WAIT_BLOCK,
            "код завершения TorrServer"
        )
        return if (lineEnding == "\n") patched else patched.replace("\n", lineEnding)
    }

    private fun replaceRequired(source: String, original: String, patched: String, label: String): String {
        // Some patched blocks deliberately extend the original prefix (for
        // example, install() now starts by validating the cached asset marker).
        // Check for the full replacement first and count stale copies only
        // outside it; otherwise an idempotent second pass sees a false conflict.
        val patchedIndex = source.indexOf(patched)
        require(patchedIndex == source.lastIndexOf(patched)) {
            "В исходнике TorrServer несколько исправленных блоков: $label."
        }
        if (patchedIndex >= 0) {
            val remainder = source.removeRange(patchedIndex, patchedIndex + patched.length)
            require(!remainder.contains(original)) {
                "В исходнике TorrServer остался старый блок рядом с исправленным: $label."
            }
            return source
        }

        val originalCount = source.windowed(original.length, step = 1).count { it == original }
        require(originalCount == 1) {
            "Не найден единственный ожидаемый блок TorrServer: $label (найдено: $originalCount)."
        }
        return source.replace(original, patched)
    }

    private fun removeIncompatibleBinary(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture
    ): Boolean {
        val binary = File(serverDirectory, "data/ts/TorrServer-linux")
        if (!binary.exists()) return false
        if (hasExpectedElfArchitecture(binary, architecture)) return false
        if (!binary.delete()) {
            throw IOException("Не удалось удалить несовместимый бинарник TorrServer")
        }
        return true
    }

    private fun hasExpectedElfArchitecture(
        file: File,
        architecture: LampacRuntimeArchitecture
    ): Boolean {
        val header = ByteArray(20)
        file.inputStream().use { input ->
            var offset = 0
            while (offset < header.size) {
                val count = input.read(header, offset, header.size - offset)
                if (count <= 0) return false
                offset += count
            }
        }

        if (header[0] != 0x7f.toByte() ||
            header[1] != 'E'.code.toByte() ||
            header[2] != 'L'.code.toByte() ||
            header[3] != 'F'.code.toByte() ||
            (header[5].toInt() and 0xff) != 1
        ) {
            return false
        }

        val elfClass = header[4].toInt() and 0xff
        val machine = (header[18].toInt() and 0xff) or
            ((header[19].toInt() and 0xff) shl 8)

        return when (architecture) {
            LampacRuntimeArchitecture.ARM32 -> elfClass == 1 && machine == ELF_MACHINE_ARM
            LampacRuntimeArchitecture.ARM64 -> elfClass == 2 && machine == ELF_MACHINE_AARCH64
        }
    }

    private fun writeAtomically(target: File, content: String) {
        val temporary = File(target.parentFile, target.name + ".lampa-tmp")
        try {
            temporary.writeText(content, Charsets.UTF_8)
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(target)) {
                    throw IOException("Не удалось атомарно обновить ModInit.cs TorrServer")
                }
            }
        } finally {
            temporary.delete()
        }
    }

    private const val ELF_MACHINE_ARM = 40
    private const val ELF_MACHINE_AARCH64 = 183
}
