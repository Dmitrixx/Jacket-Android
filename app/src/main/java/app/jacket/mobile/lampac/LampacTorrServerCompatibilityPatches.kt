package app.jacket.mobile.lampac

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.json.JSONObject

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
                    string installedAssetMarker = File.Exists(assetMarkerPath) ? File.ReadAllText(assetMarkerPath) : null;
                    string standardAssetUrl = downloadUrl.Replace("TorrServer-gst-linux-", "TorrServer-linux-", StringComparison.Ordinal);
                    string standardAssetName = Path.GetFileName(standardAssetUrl);
                    bool installedStandardFallback = !string.IsNullOrEmpty(installedAssetMarker) &&
                        installedAssetMarker.StartsWith(conf.releases + "|", StringComparison.OrdinalIgnoreCase) &&
                        installedAssetMarker.EndsWith(standardAssetName, StringComparison.Ordinal);
                    if (installedStandardFallback)
                        downloadUrl = standardAssetUrl;
                    string desiredAssetMarker = conf.releases + "|" + downloadUrl;
                    if (File.Exists(tspath) &&
                        !string.Equals(installedAssetMarker, desiredAssetMarker, StringComparison.Ordinal) &&
                        !installedStandardFallback)
                    {
                        File.Delete(tspath);
                    }

                    if (conf.releases == "latest")"""

    private const val ORIGINAL_SETTINGS_COPY = """        if (!File.Exists(tspath))
        {
            Directory.CreateDirectory(homedir);
            File.Copy($"{modpath}/settings.json", Path.Combine(homedir, "settings.json"), true);
        }"""
    private const val PATCHED_SETTINGS_COPY = """        if (!File.Exists(tspath))
        {
            Directory.CreateDirectory(homedir);
            string settingsPath = Path.Combine(homedir, "settings.json");
            if (!File.Exists(settingsPath))
                File.Copy($"{modpath}/settings.json", settingsPath, false);
        }"""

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

    // The upstream async startup worker calls FileInfo.Length() even when
    // downloading TorrServer failed twice and the binary is still absent.
    // An unhandled FileNotFoundException aborts the entire Core.dll process.
    private const val ORIGINAL_FILE_SIZE_CHECK = """                if (response != null && response.Content.Headers.ContentLength.HasValue && new FileInfo(tspath).Length != response.Content.Headers.ContentLength.Value)
                {
                    File.Delete(tspath);
                    await Task.Delay(10_000);
                    await install();
                }"""
    private const val PATCHED_FILE_SIZE_CHECK = """                if (!File.Exists(tspath))
                {
                    Log.Error("TorrServer binary is missing after download attempts: {Asset}", Path.GetFileName(downloadUrl));
                }
                else if (response != null && response.Content.Headers.ContentLength.HasValue && new FileInfo(tspath).Length != response.Content.Headers.ContentLength.Value)
                {
                    File.Delete(tspath);
                    await Task.Delay(10_000);
                    await install();
                }"""


    data class Report(
        val filesFound: Int,
        val updatedFiles: Int,
        val alreadyPatchedFiles: Int,
        val unrecognizedFiles: Int,
        val incompatibleBinaryRemoved: Boolean,
        val patchErrors: List<String> = emptyList()
    )

    /**
     * Old app builds may have cached a standard TorrServer binary before the
     * GStreamer build was selected. Remove unmarked binaries once per
     * release/ABI so the preferred GST asset can be downloaded. Keep a
     * same-release standard binary when its explicit asset marker shows that
     * it was deliberately installed as the fallback after a GST download failure.
     * settings.json and the torrent cache are never touched.
     */
    fun invalidateUnvalidatedGStreamerBinary(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture
    ): Boolean {
        val fingerprint = gStreamerFingerprint(serverDirectory, architecture) ?: return false
        val dataDirectory = File(serverDirectory, "data/ts")
        val marker = File(dataDirectory, GST_VALIDATION_MARKER)
        val validatedFingerprint = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
        if (validatedFingerprint == fingerprint) return false

        val binary = File(dataDirectory, "TorrServer-linux")
        if (!binary.isFile) return false

        val installedAssetMarker = runCatching {
            File(dataDirectory, TORRSERVER_ASSET_MARKER).readText(Charsets.UTF_8).trim()
        }.getOrNull()
        val installedMarkerRelease = installedAssetMarker?.substringBefore('|')
        val installedAssetName = installedAssetMarker?.substringAfter('|')?.substringAfterLast('/')
        val isCurrentReleaseStandardFallback =
            installedMarkerRelease.equals(fingerprint.substringBefore('|'), ignoreCase = true) &&
                installedAssetName == "TorrServer-linux-arm64"
        if (isCurrentReleaseStandardFallback) return false

        // Keep the user's TorrServer settings outside data/ts. The upstream
        // ModInit currently copies its template with overwrite=true whenever
        // the executable is absent, which happens during this one-time migration.
        val settings = File(dataDirectory, "settings.json")
        val settingsBackup = File(serverDirectory, GST_SETTINGS_BACKUP)
        val createdSettingsBackup = settings.isFile && !settingsBackup.exists()
        if (createdSettingsBackup) {
            settingsBackup.parentFile?.let { parent ->
                if (!parent.isDirectory && !parent.mkdirs()) {
                    throw IOException("Не удалось подготовить резервную копию настроек TorrServer")
                }
            }
            Files.copy(settings.toPath(), settingsBackup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        if (!binary.delete()) {
            if (createdSettingsBackup) settingsBackup.delete()
            throw IOException("Не удалось удалить старый TorrServer без подтверждённого GStreamer")
        }
        return true
    }

    /**
     * Restore the settings snapshot after the first Core startup. The module
     * repository may have refreshed ModInit.cs before this process could patch
     * it, so its old overwrite=true copy can run once before the patched restart.
     */
    fun restoreSettingsAfterBinaryMigration(serverDirectory: File): Boolean {
        val backup = File(serverDirectory, GST_SETTINGS_BACKUP)
        if (!backup.isFile) return false

        val target = File(serverDirectory, "data/ts/settings.json")
        if (target.isFile && runCatching {
                target.readBytes().contentEquals(backup.readBytes())
            }.getOrDefault(false)
        ) {
            if (!backup.delete()) {
                throw IOException("Не удалось удалить резервную копию настроек TorrServer")
            }
            return false
        }
        target.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Не удалось восстановить каталог настроек TorrServer")
            }
        }
        val temporary = File(target.parentFile, target.name + ".lampa-restore")
        try {
            Files.copy(backup.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING)
            try {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(target)) {
                    throw IOException("Не удалось атомарно восстановить настройки TorrServer")
                }
            }
            if (!backup.delete()) {
                throw IOException("Настройки TorrServer восстановлены, но резервная копия не удалена")
            }
        } finally {
            temporary.delete()
        }
        return true
    }

    /** Persist validation only after /ts/gst/echo returns HTTP 200. */
    fun markGStreamerBinaryValidated(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture
    ): Boolean {
        val fingerprint = gStreamerFingerprint(serverDirectory, architecture) ?: return false
        val dataDirectory = File(serverDirectory, "data/ts")
        if (!dataDirectory.isDirectory && !dataDirectory.mkdirs()) {
            throw IOException("Не удалось создать каталог проверки GStreamer TorrServer")
        }
        val marker = File(dataDirectory, GST_VALIDATION_MARKER)
        if (marker.isFile && runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull() == fingerprint) {
            return false
        }

        val temporary = File(dataDirectory, GST_VALIDATION_MARKER + ".tmp")
        try {
            temporary.writeText(fingerprint, Charsets.UTF_8)
            try {
                Files.move(
                    temporary.toPath(),
                    marker.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                if (!temporary.renameTo(marker)) {
                    throw IOException("Не удалось сохранить отметку проверки GStreamer TorrServer")
                }
            }
        } finally {
            temporary.delete()
        }
        return true
    }

    private fun gStreamerFingerprint(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture
    ): String? {
        // Official Linux GStreamer assets are available for ARM64, not ARM32.
        if (architecture != LampacRuntimeArchitecture.ARM64) return null
        val configFile = File(serverDirectory, "init.conf")
        if (!configFile.isFile) return null
        val release = runCatching {
            JSONObject(configFile.readText(Charsets.UTF_8))
                .optJSONObject("TorrServer")
                ?.optString("releases")
                ?.trim()
        }.getOrNull().orEmpty()
        if (release.isBlank()) return null

        val supportsGStreamer = release.equals("latest", ignoreCase = true) ||
            Regex("""(?i)^(?:MatriX\.)?(\d+)(?:\.(\d+))?$""")
                .matchEntire(release)
                ?.let { match ->
                    val major = match.groupValues[1].toIntOrNull() ?: return@let false
                    val minor = match.groupValues[2].toIntOrNull() ?: 0
                    major > 141 || (major == 141 && minor >= 10)
                } == true
        if (!supportsGStreamer) return null

        return release.lowercase() + "|" + architecture.name
    }

    private const val GST_VALIDATION_MARKER = ".lampa-torrserver-gst-validated"
    private const val TORRSERVER_ASSET_MARKER = ".lampa-torrserver-asset"
    private const val GST_SETTINGS_BACKUP = "data/.lampa-torrserver-settings-backup.json"

    fun apply(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture,
        sourceOverride: String? = null
    ): Report {
        if (sourceOverride != null) {
            return installBundledTorrServerSource(serverDirectory, architecture, sourceOverride)
        }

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
        val patchErrors = mutableListOf<String>()

        sources.forEach { sourceFile ->
            val originalResult = runCatching { sourceFile.readText(Charsets.UTF_8) }
            if (originalResult.isFailure) {
                unrecognized += 1
                patchErrors += "${sourceFile.name}: не удалось прочитать исходник (${originalResult.exceptionOrNull()?.javaClass?.simpleName ?: "ошибка"})."
                return@forEach
            }

            val original = originalResult.getOrThrow()
            val patchResult = runCatching { patchTorrServerArchitectureSource(original) }
            if (patchResult.isFailure) {
                unrecognized += 1
                val reason = patchResult.exceptionOrNull()?.message
                    ?.replace(Regex("\\s+"), " ")
                    ?.take(240)
                    ?: patchResult.exceptionOrNull()?.javaClass?.simpleName
                    ?: "неизвестная ошибка"
                patchErrors += "${sourceFile.relativeTo(serverDirectory).invariantSeparatorsPath}: $reason"
                return@forEach
            }

            val patched = patchResult.getOrThrow()
            if (patched == original) {
                alreadyPatched += 1
            } else {
                writeAtomically(sourceFile, patched)
                updated += 1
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
            incompatibleBinaryRemoved = removed,
            patchErrors = patchErrors
        )
    }

    /**
     * Installs the project-maintained TorrServer ModInit.cs source overlay.
     *
     * Lampac synchronizes module sources during Core startup, so the same
     * pinned, patched source is applied both before Core starts and after
     * ModuleRepository.UpdateModules has completed.
     */
    private fun installBundledTorrServerSource(
        serverDirectory: File,
        architecture: LampacRuntimeArchitecture,
        source: String
    ): Report {
        require(source.contains("RuntimeInformation.ProcessArchitecture")) {
            "Встроенный исходник TorrServer не содержит выбор ABI процесса .NET"
        }
        require(source.contains("TorrServer-android-arm7")) {
            "Встроенный исходник TorrServer не содержит нативную Android ARMv7-сборку"
        }
        require(source.contains("if (!success)")) {
            "Встроенный исходник TorrServer не содержит отдельную ветвь ошибки загрузки"
        }
        require(source.contains("TorrServer binary downloaded: {Asset}")) {
            "Встроенный исходник TorrServer не содержит диагностику загрузки"
        }

        val targets = mutableListOf(File(serverDirectory, "module/TorrServer/ModInit.cs"))
        val legacyTarget = File(serverDirectory, "mods/TorrServer/ModInit.cs")
        if (legacyTarget.parentFile?.isDirectory == true) {
            targets += legacyTarget
        }

        var updated = 0
        var alreadyPatched = 0
        targets.distinctBy { it.absolutePath }.forEach { target ->
            val parent = target.parentFile
                ?: throw IOException("Не удалось определить каталог исходника TorrServer")
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Не удалось создать каталог исходника TorrServer")
            }

            val current = if (target.isFile) target.readText(Charsets.UTF_8) else null
            if (current == source) {
                alreadyPatched++
            } else {
                writeAtomically(target, source)
                updated++
            }
        }

        val removed = removeIncompatibleBinary(serverDirectory, architecture)
        return Report(
            filesFound = targets.distinctBy { it.absolutePath }.size,
            updatedFiles = updated,
            alreadyPatchedFiles = alreadyPatched,
            unrecognizedFiles = 0,
            incompatibleBinaryRemoved = removed,
            patchErrors = emptyList()
        )
    }

    internal fun patchTorrServerArchitectureSource(source: String): String {
        val lineEnding = when {
            "\r\n" in source -> "\r\n"
            '\r' in source -> "\r"
            else -> "\n"
        }
        var patched = source.replace("\r\n", "\n").replace('\r', '\n')
        patched = replaceArchitectureDetection(patched)
        patched = replaceRequired(
            patched,
            ORIGINAL_SETTINGS_COPY,
            PATCHED_SETTINGS_COPY,
            "сохранение пользовательских настроек TorrServer"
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
        patched = replaceLinuxDownloadBlock(patched)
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
        patched = replaceRequired(
            patched,
            ORIGINAL_FILE_SIZE_CHECK,
            PATCHED_FILE_SIZE_CHECK,
            "проверка размера загруженного бинарника"
        )
        return if (lineEnding == "\n") patched else patched.replace("\n", lineEnding)
    }

    private fun replaceArchitectureDetection(source: String): String {
        val patchedCount = source.windowed(PATCHED_ARCH_DETECTION.length, step = 1)
            .count { it == PATCHED_ARCH_DETECTION }
        require(patchedCount <= 1) {
            "В исходнике TorrServer несколько исправленных блоков выбора архитектуры"
        }
        if (patchedCount == 1) return source

        val exactCount = source.windowed(ORIGINAL_ARCH_DETECTION.length, step = 1)
            .count { it == ORIGINAL_ARCH_DETECTION }
        if (exactCount == 1) {
            return replaceRequired(
                source,
                ORIGINAL_ARCH_DETECTION,
                PATCHED_ARCH_DETECTION,
                "выбор архитектуры"
            )
        }
        if (exactCount > 1) {
            throw IOException("В исходнике TorrServer несколько блоков выбора архитектуры")
        }

        // Community module repositories sometimes reformat the long uname
        // ternary or change the local variable name. Replace only the single
        // assignment that derives the architecture from uname; preserve its
        // indentation and keep the rest of ModInit.cs untouched.
        val pattern = Regex(
            """(?ms)^(?<indent>[ \t]*)string\s+arch\s*=\s*[^;]*uname[^;]*;"""
        )
        val matches = pattern.findAll(source).toList()
        require(matches.size == 1) {
            "Не найден единственный блок выбора архитектуры TorrServer"
        }
        val match = matches.single()
        val indent = match.groups["indent"]?.value.orEmpty()
        val replacement = PATCHED_ARCH_DETECTION.lineSequence().joinToString("\n") { line ->
            if (line.isEmpty()) line else indent + line.trimStart()
        }
        return source.replaceRange(match.range, replacement)
    }

    private fun replaceLinuxDownloadBlock(source: String): String {
        val linuxRegionStart = source.indexOf("string uname").takeIf { it >= 0 }
            ?: source.indexOf("uname -m")
        require(linuxRegionStart >= 0) {
            "Не найден участок выбора Linux-бинарника TorrServer"
        }
        val linuxRegion = source.substring(linuxRegionStart)
        val successMarker = "File.WriteAllText(assetMarkerPath, desiredAssetMarker);"
        val successLog = "TorrServer binary downloaded: {Asset}"
        val failureLog = "TorrServer binary download failed: {Asset}"
        val hasSuccessMarker = linuxRegion.contains(successMarker)
        val hasSuccessLog = linuxRegion.contains(successLog)
        val hasFailureLog = linuxRegion.contains(failureLog)
        // The patched Windows branch also writes the asset marker. Do not
        // mistake that marker for a partially patched Linux branch: the two
        // Linux-specific log statements are the reliable idempotence sentinels.
        if (hasSuccessMarker && hasSuccessLog && hasFailureLog) {
            // Repair installations patched by older APKs: they contain our
            // marker/log statements, but the old patcher left the if/else
            // single-line while expanding each branch to multiple statements.
            return ensureLinuxDownloadBranchBraces(source)
        }
        require(!hasSuccessLog && !hasFailureLog) {
            "В исходнике TorrServer обнаружен частично исправленный блок загрузки Linux"
        }

        // Repositories may rename the download result variable, change timeout
        // values, or wrap commands in braces. Match shell operations by intent.
        val chmodPattern = Regex(
            """(?m)^(?<indent>[ \t]*)[^\r\n]*Bash\.Comand[^\r\n]*chmod[^\r\n]*tspath[^\r\n]*;[ \t]*$"""
        )
        val chmodMatches = chmodPattern.findAll(linuxRegion).toList()
        require(chmodMatches.size == 1) {
            "Не найден единственный Linux chmod TorrServer (найдено: " + chmodMatches.size + ")"
        }
        val chmod = chmodMatches.single()
        val indent = chmod.groups["indent"]?.value.orEmpty()
        val successReplacement = listOf(
            chmod.value.trimEnd(),
            indent + "File.WriteAllText(assetMarkerPath, desiredAssetMarker);",
            indent + "Log.Information(\"TorrServer binary downloaded: {Asset}\", Path.GetFileName(downloadUrl));"
        ).joinToString("\n")
        var updatedRegion = linuxRegion.replaceRange(chmod.range, successReplacement)

        val removePattern = Regex(
            """(?m)^(?<indent>[ \t]*)[^\r\n]*Bash\.Comand[^\r\n]*rm[ \t]+-f[^\r\n]*tspath[^\r\n]*;[ \t]*$"""
        )
        val removeMatches = removePattern.findAll(updatedRegion).toList()
        require(removeMatches.size == 1) {
            "Не найден единственный Linux cleanup TorrServer (найдено: " + removeMatches.size + ")"
        }
        val remove = removeMatches.single()
        val removeIndent = remove.groups["indent"]?.value.orEmpty()
        val failureReplacement = listOf(
            removeIndent + "Log.Error(\"TorrServer binary download failed: {Asset}\", Path.GetFileName(downloadUrl));",
            remove.value.trimEnd()
        ).joinToString("\n")
        updatedRegion = updatedRegion.replaceRange(remove.range, failureReplacement)

        // If the preferred GStreamer release asset cannot be downloaded, try
        // the matching standard Linux binary. It retains torrent playback while
        // disabling only GStreamer-specific HLS/remux features.
        val downloadPattern = Regex(
            """(?m)^(?<indent>[ \t]*)(?:bool|var)\s+(?<result>\w+)\s*=\s*await\s+Http\.DownloadFile\(downloadUrl,\s*tspath,[^\r\n]*\);[ \t]*$"""
        )
        val downloadMatches = downloadPattern.findAll(updatedRegion).toList()
        // The shared install method contains both Windows and Linux downloads.
        // The Linux download is the closest call immediately preceding chmod.
        val download = downloadMatches
            .filter { it.range.last < chmod.range.first }
            .maxByOrNull { it.range.last }
            ?: throw IOException("Не найден вызов загрузки Linux TorrServer перед chmod")
        val downloadIndent = download.groups["indent"]?.value.orEmpty()
        val resultVariable = download.groups["result"]?.value
            ?: throw IOException("Не удалось определить переменную результата загрузки TorrServer")
        val fallbackLines = listOf(
            downloadIndent + "if (!$resultVariable && Path.GetFileName(downloadUrl).StartsWith(\"TorrServer-gst-linux-\", StringComparison.Ordinal))",
            downloadIndent + "{",
            downloadIndent + "    string standardDownloadUrl = downloadUrl.Replace(\"TorrServer-gst-linux-\", \"TorrServer-linux-\", StringComparison.Ordinal);",
            downloadIndent + "    Log.Warning(\"TorrServer GStreamer download failed; trying standard asset: {Asset}\", Path.GetFileName(standardDownloadUrl));",
            downloadIndent + "    Bash.Comand(\$\"rm -f {tspath}\");",
            downloadIndent + "    $resultVariable = await Http.DownloadFile(standardDownloadUrl, tspath, timeoutSeconds: 200);",
            downloadIndent + "    if ($resultVariable)",
            downloadIndent + "    {",
            downloadIndent + "        downloadUrl = standardDownloadUrl;",
            downloadIndent + "        desiredAssetMarker = conf.releases + \"|\" + downloadUrl;",
            downloadIndent + "    }",
            downloadIndent + "    else",
            downloadIndent + "    {",
            downloadIndent + "        Log.Error(\"TorrServer standard fallback download failed: {Asset}\", Path.GetFileName(standardDownloadUrl));",
            downloadIndent + "    }",
            downloadIndent + "}"
        ).joinToString("\n")
        updatedRegion = updatedRegion.replaceRange(
            download.range.last + 1,
            download.range.last + 1,
            "\n" + fallbackLines
        )

        return ensureLinuxDownloadBranchBraces(
            source.substring(0, linuxRegionStart) + updatedRegion
        )
    }

    /**
     * Makes the expanded success/failure branches compile even when the source
     * already contains the old marker/log statements from a previous app build.
     * Safe to call on already-braced sources; then it is a no-op.
     */
    internal fun ensureLinuxDownloadBranchBraces(source: String): String {
        val linuxRegionStart = source.indexOf("string uname").takeIf { it >= 0 }
            ?: source.indexOf("uname -m")
        if (linuxRegionStart < 0) return source

        val lineEnding = if ("\r\n" in source) "\r\n" else "\n"
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n').toMutableList()
        val regionStartLine = normalized.substring(0, linuxRegionStart).count { it == '\n' }
        val linuxLines = lines.drop(regionStartLine).toMutableList()

        fun isTorrServerCommand(line: String, command: String): Boolean {
            val value = line.trim()
            return value.contains("Bash.Comand") &&
                value.contains(command, ignoreCase = true) &&
                value.contains("tspath")
        }

        val chmodIndex = linuxLines.indexOfFirst { isTorrServerCommand(it, "chmod") }
        if (chmodIndex < 0) return source
        val ifLinePattern = Regex("""^([ \t]*)if[ \t]*\([ \t]*(\w+)[ \t]*\)[ \t]*$""")
        // Bind the condition to the chmod statement itself. The install
        // method has other unbraced if-statements and a nested GStreamer
        // fallback; selecting the nearest generic if can corrupt those blocks
        // on the second (idempotence) pass.
        fun nextNonBlankLine(from: Int): Int? =
            (from until linuxLines.size).firstOrNull { linuxLines[it].isNotBlank() }

        val ifIndex = (0 until chmodIndex).lastOrNull { index ->
            if (!ifLinePattern.matches(linuxLines[index].trimEnd('\r'))) return@lastOrNull false
            val first = nextNonBlankLine(index + 1) ?: return@lastOrNull false
            val command = if (linuxLines[first].trim() == "{") {
                nextNonBlankLine(first + 1)
            } else {
                first
            } ?: return@lastOrNull false
            isTorrServerCommand(linuxLines[command], "chmod")
        } ?: return source
        val conditionMatch = ifLinePattern.matchEntire(linuxLines[ifIndex].trimEnd('\r'))
            ?: return source
        val conditionVariable = conditionMatch.groups[2]?.value ?: return source
        var elseIndex = (chmodIndex + 1 until linuxLines.size)
            .firstOrNull { index ->
                linuxLines[index].trim() == "else" &&
                    linuxLines[index].takeWhile { it == ' ' || it == '\t' } == conditionMatch.groups[1]?.value.orEmpty()
            }
            ?: return source
        val ifIndent = conditionMatch.groups[1]?.value.orEmpty()

        // Wrap every statement in the success branch, not just chmod.
        if (ifIndex + 1 < linuxLines.size && linuxLines[ifIndex + 1].trim() != "{") {
            linuxLines.add(ifIndex + 1, ifIndent + "{")
            elseIndex += 1
            linuxLines.add(elseIndex, ifIndent + "}")
            elseIndex += 1
        }

        // The failure branch can also contain multiple statements; wrap it
        // separately and close it immediately after the TorrServer cleanup.
        if (elseIndex + 1 >= linuxLines.size || linuxLines[elseIndex + 1].trim() != "{") {
            val elseIndent = linuxLines[elseIndex].takeWhile { it == ' ' || it == '\t' }
            linuxLines.add(elseIndex + 1, elseIndent + "{")
            val removeIndex = (elseIndex + 2 until linuxLines.size)
                .firstOrNull { isTorrServerCommand(linuxLines[it], "rm -f") }
                ?: return source
            linuxLines.add(removeIndex + 1, elseIndent + "}")
        }

        // Avoid a dangling else token in community ModInit.cs variants. The
        // failure arm is equivalent as an independent test of the same bool.
        val elseIndent = linuxLines[elseIndex].takeWhile { it == ' ' || it == '\t' }
        linuxLines[elseIndex] = elseIndent + "if (!" + conditionVariable + ")"

        val repaired = (lines.take(regionStartLine) + linuxLines).joinToString("\n")
        return if (lineEnding == "\n") repaired else repaired.replace("\n", lineEnding)
    }

    private fun replaceRequired(source: String, original: String, patched: String, label: String): String {
        // Some patched blocks deliberately extend the original prefix.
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

        val exactCount = source.windowed(original.length, step = 1).count { it == original }
        if (exactCount == 1) return source.replace(original, patched)
        require(exactCount == 0) {
            "В исходнике TorrServer несколько ожидаемых блоков: $label (найдено: $exactCount)."
        }

        // Fall back to whitespace-insensitive matching for harmless formatting changes.
        val tokens = original.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val flexiblePattern = Regex(tokens.joinToString("""\s+""") { Regex.escape(it) })
        val matches = flexiblePattern.findAll(source).toList()
        require(matches.size == 1) {
            "Не найден единственный ожидаемый блок TorrServer: $label (найдено: " + matches.size + ")."
        }
        val match = matches.single()
        return source.replaceRange(match.range, patched)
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
            // Android ARM32 uses the Bionic dynamic linker. A Linux ARMHF ET_EXEC
            // binary has the same ELF class/machine but no Android PT_INTERP and
            // is the exact format that crashes this projector's PRoot loader.
            LampacRuntimeArchitecture.ARM32 ->
                elfClass == 1 && machine == ELF_MACHINE_ARM && hasAndroidArm32Interpreter(file)
            LampacRuntimeArchitecture.ARM64 -> elfClass == 2 && machine == ELF_MACHINE_AARCH64
        }
    }

    private fun hasAndroidArm32Interpreter(file: File): Boolean {
        return try {
            RandomAccessFile(file, "r").use { elf ->
                if (elf.length() < ELF32_HEADER_SIZE) {
                    false
                } else {
                    elf.seek(16)
                    val elfType = readUnsignedShortLe(elf)
                    elf.seek(28)
                    val programHeaderOffset = readUnsignedIntLe(elf)
                    elf.seek(42)
                    val programHeaderEntrySize = readUnsignedShortLe(elf)
                    val programHeaderCount = readUnsignedShortLe(elf)

                    if (elfType != ELF_TYPE_DYN ||
                        programHeaderEntrySize < ELF32_PROGRAM_HEADER_SIZE ||
                        programHeaderCount !in 1..ELF32_MAX_PROGRAM_HEADERS ||
                        programHeaderOffset > elf.length()
                    ) {
                        false
                    } else {
                        var foundAndroidInterpreter = false
                        var index = 0
                        while (index < programHeaderCount && !foundAndroidInterpreter) {
                            val entryOffset = programHeaderOffset +
                                index.toLong() * programHeaderEntrySize.toLong()
                            if (entryOffset > elf.length() - ELF32_PROGRAM_HEADER_SIZE) {
                                break
                            }
                            elf.seek(entryOffset)
                            val segmentType = readUnsignedIntLe(elf)
                            val interpreterOffset = readUnsignedIntLe(elf)
                            elf.seek(entryOffset + 16L)
                            val interpreterSize = readUnsignedIntLe(elf)

                            if (segmentType == ELF_PT_INTERP &&
                                interpreterSize in 1L..ELF32_MAX_INTERPRETER_BYTES &&
                                interpreterOffset <= elf.length() - interpreterSize
                            ) {
                                val bytes = ByteArray(interpreterSize.toInt())
                                elf.seek(interpreterOffset)
                                elf.readFully(bytes)
                                val interpreter = String(bytes, Charsets.US_ASCII).trimEnd('\u0000')
                                foundAndroidInterpreter = interpreter == ANDROID_ARM32_LINKER
                            }
                            index++
                        }
                        foundAndroidInterpreter
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readUnsignedShortLe(input: RandomAccessFile): Int {
        val low = input.readUnsignedByte()
        val high = input.readUnsignedByte()
        return low or (high shl 8)
    }

    private fun readUnsignedIntLe(input: RandomAccessFile): Long {
        val b0 = input.readUnsignedByte().toLong()
        val b1 = input.readUnsignedByte().toLong()
        val b2 = input.readUnsignedByte().toLong()
        val b3 = input.readUnsignedByte().toLong()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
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
    private const val ELF_TYPE_DYN = 3
    private const val ELF_PT_INTERP = 3L
    private const val ELF32_HEADER_SIZE = 52L
    private const val ELF32_PROGRAM_HEADER_SIZE = 32L
    private const val ELF32_MAX_PROGRAM_HEADERS = 512
    private const val ELF32_MAX_INTERPRETER_BYTES = 256L
    private const val ANDROID_ARM32_LINKER = "/system/bin/linker"
}
