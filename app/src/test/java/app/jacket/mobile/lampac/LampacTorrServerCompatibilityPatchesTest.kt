package app.jacket.mobile.lampac

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LampacTorrServerCompatibilityPatchesTest {
    private val originalArchDetection =
        """string arch = uname.Contains("x86_64") ? "amd64" : (uname.Contains("i386") || uname.Contains("i686")) ? "386" : uname.Contains("aarch64") ? "arm64" : uname.Contains("armv7") ? "arm7" : uname.Contains("armv6") ? "arm5" : "amd64";"""
    private val originalSettingsCopy = """        if (!File.Exists(tspath))
        {
            Directory.CreateDirectory(homedir);
            File.Copy($"{modpath}/settings.json", Path.Combine(homedir, "settings.json"), true);
        }"""

    private val originalInstallStart = """            async Task install()
            {
                try
                {
                    if (conf.releases == "latest")"""

    private val originalWindowsDownload = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (!success)
                                File.Delete(tspath);"""

    private val originalLinuxDownload = """                            bool downloaded = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 240);
                            if (downloaded)
                                Bash.Comand($"chmod +x {tspath}");
                            else
                                Bash.Comand($"rm -f {tspath}");"""

    private val originalStderrHandler =
        """                    tsprocess.ErrorDataReceived += (sender, args) => { };"""
    private val originalWaitBlock = """                    await tsprocess.WaitForExitAsync();
                }
                catch (Exception ex)"""

    private val originalFileSizeCheck = """                if (response != null && response.Content.Headers.ContentLength.HasValue && new FileInfo(tspath).Length != response.Content.Headers.ContentLength.Value)
                {
                    File.Delete(tspath);
                    await Task.Delay(10_000);
                    await install();
                }"""

    private fun fullSource(): String = listOf(
        "string uname = await Bash.ComandAsync(\"uname -m\");",
        originalArchDetection,
        originalSettingsCopy,
        originalInstallStart,
        originalWindowsDownload,
        originalLinuxDownload,
        originalStderrHandler,
        originalWaitBlock,
        originalFileSizeCheck
    ).joinToString("\n")


    @Test
    fun installsBundledTorrServerSourceBeforeCoreCompilationAndReappliesItAfterModuleSync() {
        val server = Files.createTempDirectory("lampac-torrserver-source-overlay").toFile()
        try {
            val sourceOverride = """
                using System;
                class ModInit
                {
                    string arch = RuntimeInformation.ProcessArchitecture.ToString();
                    string asset = RuntimeInformation.ProcessArchitecture == Architecture.Arm
                        ? "TorrServer-android-arm7"
                        : "TorrServer-linux-arm64";
                    void Download(bool success)
                    {
                        if (success)
                        {
                            Log.Information("TorrServer binary downloaded: {Asset}");
                        }
                        if (!success)
                        {
                            Log.Error("TorrServer binary download failed: {Asset}");
                        }
                    }
                }
            """.trimIndent()
            val moduleFile = File(server, "module/TorrServer/ModInit.cs")
            assertTrue(moduleFile.parentFile!!.mkdirs())
            moduleFile.writeText("old upstream source", Charsets.UTF_8)

            val first = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM64,
                sourceOverride
            )

            assertEquals(1, first.filesFound)
            assertEquals(1, first.updatedFiles)
            assertEquals(0, first.unrecognizedFiles)
            assertTrue(sourceOverride.contains("TorrServer-android-arm7"))
            assertEquals(sourceOverride, moduleFile.readText(Charsets.UTF_8))

            // Simulate ModuleRepository.UpdateModules replacing the patched file.
            moduleFile.writeText("new upstream module source", Charsets.UTF_8)
            val afterSync = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM64,
                sourceOverride
            )
            assertEquals(1, afterSync.updatedFiles)
            assertEquals(sourceOverride, moduleFile.readText(Charsets.UTF_8))

            val idempotent = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM64,
                sourceOverride
            )
            assertEquals(1, idempotent.alreadyPatchedFiles)
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun selectsBinaryUsingDotnetProcessArchitectureNotKernelUname() {
        val source = fullSource()

        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(source)

        assertTrue(patched.contains("RuntimeInformation.ProcessArchitecture"))
        assertTrue(patched.contains("Architecture.Arm64 => \"arm64\""))
        assertTrue(patched.contains("Architecture.Arm => uname.Contains(\"armv6\") ? \"arm5\" : \"arm7\""))
        assertFalse(patched.contains(originalArchDetection))
    }

    @Test
    fun patchesMultilineArchitectureDetectionFromKernelUname() {
        val formattedArch = """string arch =
            uname.Contains("x86_64") ? "amd64" : (uname.Contains("i386") || uname.Contains("i686")) ? "386" : uname.Contains("aarch64") ? "arm64" : uname.Contains("armv7") ? "arm7" : uname.Contains("armv6") ? "arm5" : "amd64";"""
        val source = fullSource().replace(originalArchDetection, formattedArch)

        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(source)

        assertTrue(patched.contains("RuntimeInformation.ProcessArchitecture"))
        assertFalse(patched.contains(formattedArch))
    }

    @Test
    fun preservesUserTorrServerSettingsWhenCachedBinaryIsMissing() {
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(fullSource())

        assertFalse(patched.contains(originalSettingsCopy))
        assertTrue(patched.contains("string settingsPath = Path.Combine(homedir, \"settings.json\");"))
        assertTrue(patched.contains("if (!File.Exists(settingsPath))"))
        assertTrue(patched.contains("File.Copy(\$\"{modpath}/settings.json\", settingsPath, false);"))
    }

    @Test
    fun tracksConfiguredReleaseAndGStreamerAssetForCachedBinary() {
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(fullSource())

        assertTrue(patched.contains(".lampa-torrserver-asset"))
        assertTrue(patched.contains("desiredAssetMarker = conf.releases + \"|\" + downloadUrl"))
        assertTrue(patched.contains("!string.Equals(installedAssetMarker, desiredAssetMarker, StringComparison.Ordinal)"))
        assertTrue(patched.contains("standardAssetUrl = downloadUrl.Replace(\"TorrServer-gst-linux-\", \"TorrServer-linux-\", StringComparison.Ordinal)"))
        assertTrue(patched.contains("downloadUrl = standardAssetUrl;"))
        assertTrue(patched.contains("desiredAssetMarker = conf.releases + \"|\" + downloadUrl;"))
        assertFalse(patched.contains("TorrServer-linux-\" + arch"))
        assertTrue(patched.contains("File.WriteAllText(assetMarkerPath, desiredAssetMarker);"))
        assertTrue(patched.contains("TorrServer binary downloaded: {Asset}"))
        assertTrue(patched.contains("TorrServer binary download failed: {Asset}"))
        assertTrue(patched.contains("TorrServer GStreamer download failed; trying standard asset: {Asset}"))
        assertTrue(patched.contains("TorrServer standard fallback download failed: {Asset}"))
        assertTrue(patched.contains("downloadUrl = standardDownloadUrl;"))
        assertFalse(patched.contains(originalInstallStart))
        assertFalse(patched.contains(originalLinuxDownload))
    }

    @Test
    fun wrapsExpandedLinuxDownloadSuccessAndFailureStatementsInBraces() {
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(fullSource())

        val lines = patched.lines().map { it.trim() }
        val successIf = lines.indexOf("if (downloaded)")
        assertTrue("Linux download success condition must be present", successIf >= 0)
        assertEquals("{", lines[successIf + 1])
        // The Windows branch contains the same marker and log text. Search
        // from the Linux condition so these assertions inspect the Linux branch.
        val chmod = (successIf + 1 until lines.size).firstOrNull {
            lines[it].contains("Bash.Comand") && lines[it].contains("chmod")
        } ?: -1
        val marker = (chmod + 1 until lines.size).firstOrNull {
            lines[it] == "File.WriteAllText(assetMarkerPath, desiredAssetMarker);"
        } ?: -1
        val successLog = (marker + 1 until lines.size).firstOrNull {
            lines[it].contains("TorrServer binary downloaded: {Asset}")
        } ?: -1
        val failureIf = (successLog + 1 until lines.size).firstOrNull { lines[it] == "if (!downloaded)" } ?: -1
        assertTrue("chmod, marker and success log must remain inside the success branch",
            chmod > successIf && marker > chmod && successLog > marker && failureIf > successLog)
        assertEquals("}", lines[failureIf - 1])
        assertEquals("{", lines[failureIf + 1])
        val failureLog = (failureIf + 1 until lines.size).firstOrNull {
            lines[it].contains("TorrServer binary download failed: {Asset}")
        } ?: -1
        val cleanup = (failureIf + 1 until lines.size).firstOrNull {
            lines[it].contains("Bash.Comand") && lines[it].contains("rm -f")
        } ?: -1
        assertTrue("Failure log and cleanup must remain inside the failure branch",
            failureLog > failureIf && cleanup > failureLog)
        assertTrue("Failure branch must be closed", lines.drop(cleanup + 1).takeWhile { it.isBlank() }.isEmpty() &&
            lines.drop(cleanup + 1).firstOrNull { it.isNotBlank() } == "}")
        assertEquals(
            patched,
            LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(patched)
        )
    }

    @Test
    fun repairsPreviouslyPatchedLinuxBranchesThatWereLeftWithoutBraces() {
        val legacyPatched = """
            string uname = await Bash.ComandAsync("uname -m");
            if (downloaded)
                Bash.Comand($"chmod +x {tspath}");
                File.WriteAllText(assetMarkerPath, desiredAssetMarker);
                Log.Information("TorrServer binary downloaded: {Asset}", Path.GetFileName(downloadUrl));
            else
                Log.Error("TorrServer binary download failed: {Asset}", Path.GetFileName(downloadUrl));
                Bash.Comand($"rm -f {tspath}");
        """.trimIndent()

        val repaired = LampacTorrServerCompatibilityPatches.ensureLinuxDownloadBranchBraces(legacyPatched)

        val repairedLines = repaired.lines()
        val ifIndex = repairedLines.indexOf("if (downloaded)")
        assertTrue(ifIndex >= 0)
        assertEquals("{", repairedLines[ifIndex + 1].trim())
        val failureIfIndex = repairedLines.indexOf("if (!downloaded)")
        assertTrue(failureIfIndex > ifIndex)
        assertEquals("}", repairedLines[failureIfIndex - 1].trim())
        assertEquals("{", repairedLines[failureIfIndex + 1].trim())
        val removeIndex = repairedLines.indexOfFirst { it.contains("Bash.Comand") && it.contains("rm -f") }
        assertTrue(removeIndex > failureIfIndex)
        assertEquals("}", repairedLines[removeIndex + 1].trim())
        assertEquals(repaired, LampacTorrServerCompatibilityPatches.ensureLinuxDownloadBranchBraces(repaired))
    }

    @Test
    fun patchesFormattedLinuxDownloadBlockWithBracesAndDiagnostics() {
        val formattedLinuxDownload = """                            bool success = await Http.DownloadFile(downloadUrl, tspath, timeoutSeconds: 200);
                            if (success)
                            {
                                Bash.Comand($"chmod +x {tspath}");
                                Log.Information("TorrServer download completed");
                            }
                            else
                            {
                                Log.Error("TorrServer download failed");
                                Bash.Comand($"rm -f {tspath}");
                            }"""
        val source = fullSource().replace(originalLinuxDownload, formattedLinuxDownload)

        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(source)

        assertTrue(patched.contains("TorrServer binary downloaded: {Asset}"))
        assertTrue(patched.contains("TorrServer binary download failed: {Asset}"))
        assertFalse(patched.contains(formattedLinuxDownload))
        assertEquals(
            patched,
            LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(patched)
        )
    }

    @Test
    fun guardsMissingBinaryBeforeReadingItsFileSize() {
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(fullSource())

        assertFalse(patched.contains(originalFileSizeCheck))
        assertTrue(patched.contains("TorrServer binary is missing after download attempts: {Asset}"))
        assertTrue(patched.contains("else if (response != null && response.Content.Headers.ContentLength.HasValue && new FileInfo(tspath).Length"))
        assertEquals(
            patched,
            LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(patched)
        )
    }

    @Test
    fun forwardsTorrServerStderrAndExitCodeToLampacJournal() {
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(fullSource())

        assertFalse(patched.contains(originalStderrHandler))
        assertFalse(patched.contains(originalWaitBlock))
        assertTrue(patched.contains("Log.Error(\"TorrServer stderr: {Message}\", args.Data);"))
        assertTrue(patched.contains("Log.Warning(\"TorrServer process exited with code {ExitCode}\", tsprocess.ExitCode);"))
    }

    @Test
    fun preservesWindowsLineEndingsWhenPatchingSource() {
        val windowsSource = fullSource().replace("\n", "\r\n")
        val patched = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(windowsSource)

        assertTrue(patched.contains("\r\n"))
        assertFalse(Regex("(?<!\\r)\\n").containsMatchIn(patched))
        assertTrue(patched.contains(".lampa-torrserver-asset"))
    }

    @Test
    fun sourcePatchIsIdempotent() {
        val source = fullSource()
        val first = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(source)
        val second = LampacTorrServerCompatibilityPatches.patchTorrServerArchitectureSource(first)

        assertEquals(first, second)
    }

    @Test
    fun removesCachedArm64BinaryWhenRuntimeIsArm32() {
        val server = Files.createTempDirectory("lampac-torrserver-arm32").toFile()
        try {
            val modInit = File(server, "module/TorrServer/ModInit.cs")
            assertTrue(modInit.parentFile!!.mkdirs())
            modInit.writeText(fullSource(), Charsets.UTF_8)

            val binary = File(server, "data/ts/TorrServer-linux")
            assertTrue(binary.parentFile!!.mkdirs())
            writeFakeElf(binary, elfClass = 2, machine = 183)

            val report = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM32
            )

            assertEquals(1, report.filesFound)
            assertEquals(1, report.updatedFiles)
            assertEquals(0, report.unrecognizedFiles)
            assertTrue(report.incompatibleBinaryRemoved)
            assertFalse(binary.exists())
            assertTrue(modInit.readText().contains("RuntimeInformation.ProcessArchitecture"))
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun removesCachedLinuxArm32EtExecEvenWhenTheCpuArchitectureMatches() {
        val server = Files.createTempDirectory("lampac-torrserver-arm32-linux-elf").toFile()
        try {
            val modInit = File(server, "module/TorrServer/ModInit.cs")
            assertTrue(modInit.parentFile!!.mkdirs())
            modInit.writeText(fullSource(), Charsets.UTF_8)

            val binary = File(server, "data/ts/TorrServer-linux")
            assertTrue(binary.parentFile!!.mkdirs())
            writeFakeElf(binary, elfClass = 1, machine = 40, elfType = 2)

            val report = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM32
            )

            assertTrue(report.incompatibleBinaryRemoved)
            assertFalse(binary.exists())
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun keepsNativeAndroidArm32PieWithBionicInterpreter() {
        val server = Files.createTempDirectory("lampac-torrserver-arm32-android-elf").toFile()
        try {
            val modInit = File(server, "module/TorrServer/ModInit.cs")
            assertTrue(modInit.parentFile!!.mkdirs())
            modInit.writeText(fullSource(), Charsets.UTF_8)

            val binary = File(server, "data/ts/TorrServer-linux")
            assertTrue(binary.parentFile!!.mkdirs())
            writeFakeAndroidArm32Elf(binary)

            val report = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM32
            )

            assertFalse(report.incompatibleBinaryRemoved)
            assertTrue(binary.isFile)
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun keepsCachedBinaryWhenElfMatchesRuntimeArchitecture() {
        val server = Files.createTempDirectory("lampac-torrserver-arm64").toFile()
        try {
            val modInit = File(server, "module/TorrServer/ModInit.cs")
            assertTrue(modInit.parentFile!!.mkdirs())
            modInit.writeText(fullSource(), Charsets.UTF_8)

            val binary = File(server, "data/ts/TorrServer-linux")
            assertTrue(binary.parentFile!!.mkdirs())
            writeFakeElf(binary, elfClass = 2, machine = 183)

            val report = LampacTorrServerCompatibilityPatches.apply(
                server,
                LampacRuntimeArchitecture.ARM64
            )

            assertEquals(1, report.updatedFiles)
            assertFalse(report.incompatibleBinaryRemoved)
            assertTrue(binary.isFile)
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun keepsDownloadedStandardFallbackForTheSameMatriX152Arm64Release() {
        val server = Files.createTempDirectory("lampac-torrserver-standard-fallback").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.152"}}""", Charsets.UTF_8)
            val data = File(server, "data/ts")
            assertTrue(data.mkdirs())
            val binary = File(data, "TorrServer-linux")
            binary.writeBytes(byteArrayOf(1, 2, 3))
            File(data, ".lampa-torrserver-asset").writeText(
                "MatriX.152|https://github.com/YouROK/TorrServer/releases/download/MatriX.152/TorrServer-linux-arm64",
                Charsets.UTF_8
            )

            assertFalse(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertTrue(binary.isFile)
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun doesNotKeepStandardFallbackMarkerFromAnotherRelease() {
        val server = Files.createTempDirectory("lampac-torrserver-old-fallback").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.152"}}""", Charsets.UTF_8)
            val data = File(server, "data/ts")
            assertTrue(data.mkdirs())
            val binary = File(data, "TorrServer-linux")
            binary.writeBytes(byteArrayOf(1, 2, 3))
            File(data, ".lampa-torrserver-asset").writeText(
                "MatriX.151|https://github.com/YouROK/TorrServer/releases/download/MatriX.151/TorrServer-linux-arm64",
                Charsets.UTF_8
            )

            assertTrue(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertFalse(binary.exists())
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun invalidatesAnUnverifiedStandardBinaryOnceForMatriX152Arm64() {
        val server = Files.createTempDirectory("lampac-torrserver-gst-migration").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.152"}}""", Charsets.UTF_8)
            val data = File(server, "data/ts")
            assertTrue(data.mkdirs())
            val binary = File(data, "TorrServer-linux")
            binary.writeBytes(byteArrayOf(1, 2, 3))

            assertTrue(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertFalse(binary.exists())

            assertTrue(
                LampacTorrServerCompatibilityPatches.markGStreamerBinaryValidated(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            binary.writeBytes(byteArrayOf(4, 5, 6))
            assertFalse(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertTrue(binary.isFile)
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun restoresUserSettingsIfUpstreamOverwritesThemDuringBinaryDownload() {
        val server = Files.createTempDirectory("lampac-torrserver-settings-backup").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.152"}}""", Charsets.UTF_8)
            val settings = File(server, "data/ts/settings.json")
            assertTrue(settings.parentFile!!.mkdirs())
            val userSettings = """{"BitTorr":{"ReaderReadAHead":91,"CacheSize":12345},"custom":"keep"}"""
            settings.writeText(userSettings, Charsets.UTF_8)

            val binary = File(settings.parentFile, "TorrServer-linux")
            binary.writeBytes(byteArrayOf(1, 2, 3))

            assertTrue(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertFalse(binary.exists())

            // Simulate the old upstream ModInit copy with overwrite=true.
            settings.writeText("""{"BitTorr":{"ReaderReadAHead":83}}""", Charsets.UTF_8)

            assertTrue(LampacTorrServerCompatibilityPatches.restoreSettingsAfterBinaryMigration(server))
            assertEquals(userSettings, settings.readText(Charsets.UTF_8))
            assertFalse(LampacTorrServerCompatibilityPatches.restoreSettingsAfterBinaryMigration(server))
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun removesRedundantSettingsBackupWithoutRestartWhenOriginalSettingsStayedIntact() {
        val server = Files.createTempDirectory("lampac-torrserver-settings-unchanged").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.152"}}""", Charsets.UTF_8)
            val settings = File(server, "data/ts/settings.json")
            assertTrue(settings.parentFile!!.mkdirs())
            settings.writeText("""{"BitTorr":{"ReaderReadAHead":95}}""", Charsets.UTF_8)

            val binary = File(settings.parentFile, "TorrServer-linux")
            binary.writeBytes(byteArrayOf(1, 2, 3))

            assertTrue(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertFalse(LampacTorrServerCompatibilityPatches.restoreSettingsAfterBinaryMigration(server))
            assertEquals("""{"BitTorr":{"ReaderReadAHead":95}}""", settings.readText(Charsets.UTF_8))
        } finally {
            server.deleteRecursively()
        }
    }

    @Test
    fun doesNotRequireGStreamerForArm32OrLegacyRelease() {
        val server = Files.createTempDirectory("lampac-torrserver-legacy").toFile()
        try {
            val init = File(server, "init.conf")
            init.writeText("""{"TorrServer":{"releases":"MatriX.135"}}""", Charsets.UTF_8)
            val binary = File(server, "data/ts/TorrServer-linux")
            assertTrue(binary.parentFile!!.mkdirs())
            binary.writeBytes(byteArrayOf(1, 2, 3))

            assertFalse(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM64
                )
            )
            assertFalse(
                LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                    server,
                    LampacRuntimeArchitecture.ARM32
                )
            )
            assertTrue(binary.isFile)
        } finally {
            server.deleteRecursively()
        }
    }

    private fun writeFakeElf(
        file: File,
        elfClass: Int,
        machine: Int,
        elfType: Int = 2
    ) {
        val header = ByteArray(64)
        header[0] = 0x7f
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = elfClass.toByte()
        header[5] = 1 // Little-endian ELF.
        header[16] = (elfType and 0xff).toByte()
        header[17] = ((elfType ushr 8) and 0xff).toByte()
        header[18] = (machine and 0xff).toByte()
        header[19] = ((machine ushr 8) and 0xff).toByte()
        file.writeBytes(header)
    }

    private fun writeFakeAndroidArm32Elf(file: File) {
        val interpreter = "/system/bin/linker\u0000".toByteArray(Charsets.US_ASCII)
        val programHeaderOffset = 52
        val interpreterOffset = programHeaderOffset + 32
        val bytes = ByteArray(interpreterOffset + interpreter.size)

        bytes[0] = 0x7f
        bytes[1] = 'E'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        bytes[4] = 1 // ELF32
        bytes[5] = 1 // Little-endian
        bytes[16] = 3 // ET_DYN / PIE
        bytes[18] = 40 // EM_ARM
        bytes[28] = programHeaderOffset.toByte()
        bytes[42] = 32 // e_phentsize
        bytes[44] = 1 // e_phnum

        // PT_INTERP program header.
        bytes[programHeaderOffset] = 3
        bytes[programHeaderOffset + 4] = interpreterOffset.toByte()
        val size = interpreter.size
        bytes[programHeaderOffset + 16] = size.toByte()
        bytes[programHeaderOffset + 17] = (size ushr 8).toByte()
        bytes[programHeaderOffset + 18] = (size ushr 16).toByte()
        bytes[programHeaderOffset + 19] = (size ushr 24).toByte()
        interpreter.copyInto(bytes, interpreterOffset)
        file.writeBytes(bytes)
    }
}
