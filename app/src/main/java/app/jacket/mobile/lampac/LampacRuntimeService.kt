package app.jacket.mobile.lampac

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.jacket.mobile.BuildConfig
import app.jacket.mobile.MainActivity
import app.jacket.mobile.R
import id.or.oo.pr.engine.ProotLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Do not depend on which platform-specific Node binary the generic upstream
 * Lampac ZIP contains. The Playwright JS driver is architecture-independent;
 * use the ABI-matched Debian Node package via PLAYWRIGHT_NODEJS_PATH.
 */
internal fun buildLampacServerCommand(): String =
    "cd /opt/lampac && " +
        "export DOTNET_ROOT=/opt/dotnet " +
        "DOTNET_SYSTEM_GLOBALIZATION_INVARIANT=0 " +
        "DOTNET_CLI_TELEMETRY_OPTOUT=1 " +
        "DOTNET_NOLOGO=1 " +
        "PLAYWRIGHT_NODEJS_PATH=/usr/bin/node " +
        "PATH=/opt/dotnet:\$PATH && " +
        "exec /opt/dotnet/dotnet /opt/lampac/Core.dll"

/**
 * User-started owner of the embedded Lampac process.
 *
 * It runs only while the user has explicitly installed or started the server.
 * No boot receiver or background auto-start is registered.
 */
class LampacRuntimeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commandLock = Any()
    @Volatile private var serverSession: ProotLauncher.Session? = null
    private var operationJob: Job? = null
    private var monitorJob: Job? = null
    private val isStopping = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            startAsForeground("Останавливаем Lampac…")
            stopServer()
            return START_NOT_STICKY
        }

        startAsForeground("Подготовка встроенного Lampac…")
        synchronized(commandLock) {
            val activeOperation = operationJob
            if (activeOperation?.isActive == true) {
                if (action == ACTION_RESTART &&
                    LampacRuntimeState.state.value.phase == LampacRuntimePhase.RUNNING
                ) {
                    // The initial START operation publishes RUNNING just before it
                    // completes. Queue a restart behind it instead of dropping the
                    // user's module-save request during that small transition.
                    operationJob = scope.launch {
                        activeOperation.join()
                        restartInstalledServer()
                    }
                } else {
                    updateNotification(LampacRuntimeState.state.value.message)
                }
                return START_NOT_STICKY
            }
            operationJob = scope.launch {
                when (action) {
                    ACTION_INSTALL_AND_START -> installAndStart()
                    ACTION_START -> startInstalledServer()
                    ACTION_RESTART -> restartInstalledServer()
                    ACTION_UPDATE_LAMPAC -> updateInstalledLampac(intent)
                    else -> {
                        LampacRuntimeState.update(LampacRuntimePhase.ERROR, "Неизвестная команда Lampac")
                        finishService()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun installAndStart() {
        LampacRuntimeState.clearLogs()
        LampacRuntimeState.update(LampacRuntimePhase.INSTALLING, "Установка встроенного Lampac…")
        updateNotification("Установка встроенного Lampac…")
        try {
            val installer = LampacRuntimeInstaller(applicationContext)
            var lastNotificationAt = 0L
            installer.install { progress ->
                val phase = progress.phase
                val message = progress.message
                val value = progress.percent
                LampacRuntimeState.update(LampacRuntimePhase.INSTALLING, message, value)
                LampacRuntimeState.appendLog(message)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastNotificationAt >= NOTIFICATION_UPDATE_INTERVAL_MS ||
                    phase == "installed" || value == 100
                ) {
                    lastNotificationAt = now
                    updateNotification(value?.let { "$message • $it%" } ?: message)
                }
            }
            LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Lampac установлен. Запускаем сервер…")
            startInstalledServer()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail("Установка Lampac не завершилась: ${safeMessage(error)}")
        }
    }

    private suspend fun updateInstalledLampac(intent: Intent?) {
        val version = intent?.getStringExtra(EXTRA_UPDATE_VERSION).orEmpty()
        val url = intent?.getStringExtra(EXTRA_UPDATE_URL).orEmpty()
        val sha256 = intent?.getStringExtra(EXTRA_UPDATE_SHA256).orEmpty()
        val sizeBytes = intent?.getLongExtra(EXTRA_UPDATE_SIZE, -1L) ?: -1L

        LampacRuntimeState.clearLogs()
        try {
            val installer = LampacRuntimeInstaller(applicationContext)
            check(installer.isInstalled()) { "Сначала установите встроенный Lampac" }
            check(version.isNotBlank() && url.isNotBlank() && sha256.isNotBlank() && sizeBytes > 0L) {
                "Данные обновления Lampac неполные"
            }

            LampacRuntimeState.update(LampacRuntimePhase.STOPPING, "Останавливаем Lampac перед обновлением…")
            updateNotification("Обновление Lampac…")
            isStopping.set(true)
            ExternalMediaProxy.stop()
            stopSession()
            monitorJob?.cancelAndJoin()
            monitorJob = null
            serverSession = null
            isStopping.set(false)

            var lastNotificationAt = 0L
            installer.updateFromRelease(version, url, sha256, sizeBytes) { progress ->
                LampacRuntimeState.update(LampacRuntimePhase.INSTALLING, progress.message, progress.percent)
                LampacRuntimeState.appendLog(progress.message)
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastNotificationAt >= NOTIFICATION_UPDATE_INTERVAL_MS ||
                    progress.phase == "updated" || progress.percent == 100
                ) {
                    lastNotificationAt = now
                    updateNotification(progress.percent?.let { "${progress.message} • $it%" } ?: progress.message)
                }
            }
            LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Lampac обновлён. Запускаем сервер…")
            startInstalledServer()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = "Обновление Lampac не завершилось: ${safeMessage(error)}"
            LampacRuntimeState.appendLog(message)
            val installer = LampacRuntimeInstaller(applicationContext)
            val rollback = runCatching { installer.rollbackPendingUpdateBackup() }
            if (rollback.getOrDefault(false)) {
                LampacRuntimeState.appendLog("Восстановлена предыдущая версия Lampac после ошибки обновления.")
                LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Запускаем восстановленную версию Lampac…")
                runCatching { startInstalledServer(rollbackAttempt = true) }
                if (LampacRuntimeState.state.value.phase != LampacRuntimePhase.RUNNING) fail(message)
            } else if (installer.isInstalled()) {
                LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Обновление не активировано. Запускаем прежний Lampac…")
                runCatching { startInstalledServer() }
                if (LampacRuntimeState.state.value.phase != LampacRuntimePhase.RUNNING) fail(message)
            } else {
                rollback.exceptionOrNull()?.let {
                    LampacRuntimeState.appendLog("Ошибка отката Lampac: ${safeMessage(it)}")
                }
                fail(message)
            }
        }
    }

    private suspend fun startInstalledServer(compatibilityRestartAttempt: Int = 0, rollbackAttempt: Boolean = false) {
        val installer = LampacRuntimeInstaller(applicationContext)
        if (!installer.isInstalled()) {
            LampacRuntimeState.update(
                LampacRuntimePhase.ERROR,
                "Встроенный Lampac не установлен. Сначала выберите «Установить полный Lampac»."
            )
            finishService()
            return
        }
        if (serverSession != null) {
            if (!ExternalMediaProxy.start()) {
                LampacRuntimeState.appendLog("Не удалось запустить локальный прокси внешнего плеера.")
            }
            LampacRuntimeState.update(LampacRuntimePhase.RUNNING, "Lampac уже работает на 127.0.0.1:9118")
            updateNotification("Lampac работает • 127.0.0.1:9118")
            return
        }

        isStopping.set(false)
        LampacRuntimeState.update(
            LampacRuntimePhase.STARTING,
            "Подготавливаем Debian и PRoot для запуска Lampac…"
        )
        LampacRuntimeState.appendLog("Запуск Lampac: начата подготовка встроенного сервера.")
        updateNotification("Подготавливаем Lampac…")
        try {
            val host = LampaProotHost(applicationContext)
            LampacRuntimeState.appendLog("Этап 1/5: проверяем библиотеки Android и контейнер Debian.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Проверяем контейнер Debian и нативные библиотеки…"
            )
            LampacProotBootstrap.prepare(host)

            LampacRuntimeState.appendLog("Этап 2/5: проверяем совместимость модулей и TorrServer.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Проверяем и подготавливаем модули Lampac…"
            )

            // Aladin's Accepts-Controls value can make its generated /proxy URL exceed
            // Kestrel's request-line limit. Force compact, server-stored proxy keys
            // before Lampac dynamically compiles modules on this startup.
            val providerPatch = withContext(Dispatchers.IO) {
                LampacProviderCompatibilityPatches.apply(File(host.debianRootfsDir, "opt/lampac"))
            }
            when {
                providerPatch.updatedFiles > 0 ->
                    LampacRuntimeState.appendLog(
                        "Aladin: исправлены исходники (${providerPatch.updatedFiles}/${providerPatch.filesFound}); " +
                            "обновлено извлечение ссылок и включены короткие /proxy-ссылки."
                    )
                providerPatch.alreadyPatchedFiles > 0 ->
                    LampacRuntimeState.appendLog(
                        "Aladin: исходники найдены (${providerPatch.filesFound}) и уже исправлены; " +
                            "извлечение ссылок и короткие /proxy-ссылки активны."
                    )
                providerPatch.filesFound == 0 ->
                    LampacRuntimeState.appendLog("Aladin: исходник динамического модуля не найден; проверьте комплект Lampac.")
            }
            providerPatch.patchErrors.take(3).forEach { error ->
                LampacRuntimeState.appendLog(
                    "Aladin: совместимость с текущим исходником не применена ($error). " +
                        "Запуск Lampac продолжается без этого патча."
                )
            }

            // TorrServer's upstream module used uname -m, which describes the
            // Android kernel rather than the 32/64-bit Debian/.NET process in PRoot.
            // This caused ARM64 binaries to be selected on some ARM32 TV devices.
            val torrServerDirectory = File(host.debianRootfsDir, "opt/lampac")
            val bundledTorrServerModInit = applicationContext.assets
                .open("lampac-patches/TorrServer/ModInit.cs")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val playwrightDriverReady = withContext(Dispatchers.IO) {
                ensureLampacPlaywrightReferencesPackage(torrServerDirectory)
            }
            LampacRuntimeState.appendLog(
                if (playwrightDriverReady) {
                    "Chromium: Playwright CLI проверен в runtimes/references/.playwright/package."
                } else {
                    "Chromium: JavaScript-драйвер Playwright отсутствует; Core и остальные модули продолжат запуск."
                }
            )
            val torrServerArchitecture = LampacProotBootstrap.runtimeArchitecture()
                ?: throw IOException("Не удалось определить ABI встроенного PRoot")

            val torrServerPatch = runCatching {
                withContext(Dispatchers.IO) {
                    LampacTorrServerCompatibilityPatches.apply(
                        torrServerDirectory,
                        torrServerArchitecture,
                        bundledTorrServerModInit
                    )
                }
            }
            torrServerPatch.onSuccess { report ->
                when {
                    report.updatedFiles > 0 ->
                        LampacRuntimeState.appendLog(
                            "TorrServer: для ARM32 Android выбран нативный TorrServer-android-arm7; ABI определяется по процессу .NET."
                        )
                    report.alreadyPatchedFiles > 0 ->
                        LampacRuntimeState.appendLog(
                            "TorrServer: выбор Android ARMv7-сборки для ARM32 и определение ABI уже настроены."
                        )
                    report.filesFound == 0 ->
                        LampacRuntimeState.appendLog(
                            "TorrServer: ModInit.cs не найден; проверьте комплект модуля."
                        )
                }
                if (report.unrecognizedFiles > 0) {
                    LampacRuntimeState.appendLog(
                        "TorrServer: исходник отличается от ожидаемой версии; автоматический патч не применён."
                    )
                }
                report.patchErrors.take(3).forEach { error ->
                    LampacRuntimeState.appendLog("TorrServer: $error")
                }
                if (report.incompatibleBinaryRemoved) {
                    LampacRuntimeState.appendLog(
                        "TorrServer: удалён несовместимый ELF-бинарник; для ARM32 Android требуется /system/bin/linker."
                    )
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "TorrServer: не удалось проверить совместимость бинарника (" + error.javaClass.simpleName + ")."
                )
            }

            // PidTor may need longer than the old upstream defaults while JacRed
            // responds and TorrServer waits for the first verified torrent pieces.
            // Extend only request/manifest wait windows; do not alter tracker filters
            // or the user's torrent-selection settings.
            val torrentPlaybackPatch = runCatching {
                withContext(Dispatchers.IO) {
                    LampacTorrentPlaybackCompatibilityPatches.apply(
                        File(host.debianRootfsDir, "opt/lampac")
                    )
                }
            }
            torrentPlaybackPatch.onSuccess { report ->
                if (report.pidTorFilesUpdated > 0 || report.torrServerFilesUpdated > 0) {
                    LampacRuntimeState.appendLog(
                        "Торренты: увеличены тайм-ауты JacRed/TorrServer; ошибки ответа JacRed больше не кешируются как пустой поиск."
                    )
                } else if (report.pidTorFilesAlreadyPatched > 0 || report.torrServerFilesAlreadyPatched > 0) {
                    LampacRuntimeState.appendLog("Торренты: увеличенные тайм-ауты уже установлены.")
                }
                if (report.settingsFilesUpdated > 0) {
                    LampacRuntimeState.appendLog(
                        "TorrServer: read-ahead увеличен с 83% до 95%; размер кеша, preload и responsive mode сохранены."
                    )
                }
                if (report.pidTorFilesFound == 0 || report.torrServerFilesFound == 0) {
                    LampacRuntimeState.appendLog(
                        "Торренты: не найдены все исходники PidTor/TorrServer; проверьте комплект модулей."
                    )
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "Торренты: исправление тайм-аутов не применено (${error.javaClass.simpleName})."
                )
            }

            // The upstream Potok package uses ES modules and PotokSDK, neither of
            // which is supported by Lampa's classic plugin loader in this build.
            // Install a classic Lampa adapter through the existing Naked Gun
            // static-resource route; the Potok backend/controller stays upstream.
            val potokPatch = runCatching {
                withContext(Dispatchers.IO) {
                    LampacPotokCompatibilityPatches.apply(
                        File(host.debianRootfsDir, "opt/lampac"),
                        applicationContext.assets
                    )
                }
            }
            potokPatch.onSuccess { report ->
                when {
                    report.ready && (report.controllerUpdated || report.clientAssetUpdated) ->
                        LampacRuntimeState.appendLog(
                            "Potok: установлен совместимый плагин Lampa и включён серверный модуль."
                        )
                    report.ready ->
                        LampacRuntimeState.appendLog("Potok: совместимый плагин Lampa уже установлен.")
                    !report.moduleFound ->
                        LampacRuntimeState.appendLog("Potok: модуль не найден в установленном Lampac.")
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "Potok: не удалось установить совместимый клиент (" + error.javaClass.simpleName + ")."
                )
            }

            // Keep all balancers in the selector. Lampac checks every provider,
            // but the stock plugin discards show=false entries before startSource,
            // preventing the user from manually retrying grey/negative providers.
            val onlineUiPatch = runCatching {
                withContext(Dispatchers.IO) {
                    LampacOnlinePluginCompatibilityPatches.apply(File(host.debianRootfsDir, "opt/lampac"))
                }
            }
            onlineUiPatch.onSuccess { report ->
                when {
                    report.updatedFiles > 0 ->
                        LampacRuntimeState.appendLog("Балансеры: включён ручной выбор всех источников, включая отмеченные без результата.")
                    report.alreadyPatchedFiles > 0 ->
                        LampacRuntimeState.appendLog("Балансеры: ручной выбор всех источников уже включён.")
                    report.filesFound == 0 ->
                        LampacRuntimeState.appendLog("Балансеры: Online/plugin.js не найден; ручной выбор всех источников не применён.")
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "Балансеры: не удалось применить исправление ручного выбора (${error.javaClass.simpleName})."
                )
            }

            val gstPluginPatch = runCatching {
                withContext(Dispatchers.IO) {
                    LampacGStreamerPluginCompatibilityPatches.apply(
                        File(host.debianRootfsDir, "opt/lampac")
                    )
                }
            }
            gstPluginPatch.onSuccess { report ->
                when {
                    report.updatedFiles > 0 ->
                        LampacRuntimeState.appendLog(
                            "GStreamer: включён выбор аудиодорожек в панели плеера Lampa; торрент-метаданные сохранены."
                        )
                    report.alreadyPatchedFiles > 0 ->
                        LampacRuntimeState.appendLog(
                            "GStreamer: интеграция выбора аудиодорожек с плеером Lampa уже установлена."
                        )
                    report.filesFound == 0 ->
                        LampacRuntimeState.appendLog(
                            "GStreamer: plugins/gst.js не найден; интеграция аудиодорожек не применена."
                        )
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "GStreamer: не удалось подготовить аудиодорожки Lampa (${error.javaClass.simpleName}: ${error.message ?: "без подробностей"})."
                )
            }

            // Existing installs keep their original init.conf across APK updates.
            // Apply the safe Android module profile before launching Core.dll.
            LampacRuntimeState.appendLog("Этап 3/5: применяем Android-профиль и проверяем init.conf.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Применяем профиль настроек Lampac…"
            )
            LampacEmbeddedConfig.ensureAndroidRuntimeConfig(torrServerDirectory)

            // Run this migration after normalizing init.conf so the fingerprint
            // reflects the actual selected TorrServer release, including upgrades
            // from older MatriX defaults on existing installations.
            val staleGStreamerBinaryRemoved = runCatching {
                withContext(Dispatchers.IO) {
                    LampacTorrServerCompatibilityPatches.invalidateUnvalidatedGStreamerBinary(
                        torrServerDirectory,
                        torrServerArchitecture
                    )
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "TorrServer: не удалось проверить старый GST-бинарник (" + error.javaClass.simpleName + ")."
                )
            }.getOrDefault(false)
            if (staleGStreamerBinaryRemoved) {
                LampacRuntimeState.appendLog(
                    "TorrServer: удалён неподтверждённый старый бинарник; будет загружена сборка GStreamer для ARM64."
                )
            }

            val commands = LampacProotCommands(host)
            val command = buildLampacServerCommand()
            // Keep a side reference: withContext may throw on return if the
            // service is cancelled just after PRoot starts, otherwise the newly
            // spawned PTY session would be lost and the child could be orphaned.
            val launchedSession = AtomicReference<ProotLauncher.Session?>()
            LampacRuntimeState.appendLog("Этап 4/5: запускаем .NET 10 и Core.dll; начинается компиляция модулей.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Запускаем .NET 10 и компилируем модули Lampac…"
            )
            val session = try {
                withContext(Dispatchers.IO) {
                    commands.start(listOf("login", LAMPAC_DEBIAN_ALIAS, "--user", "root", "--", command))
                        .also(launchedSession::set)
                }
            } catch (cancelled: CancellationException) {
                launchedSession.get()?.let { pendingSession ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { pendingSession.write(byteArrayOf(3)) }
                        repeat(30) {
                            if (pendingSession.exitCode != null) return@withContext
                            delay(50)
                        }
                        pendingSession.close()
                    }
                }
                throw cancelled
            }
            serverSession = session
            monitorServer(session)
            LampacRuntimeState.appendLog("Этап 5/5: процесс Core.dll запущен; ожидаем HTTP-ответ на 127.0.0.1:9118.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Ожидаем готовности HTTP-сервера Lampac…"
            )
            waitForServerReady(session)
            val torrServerSettingsRestored = runCatching {
                withContext(Dispatchers.IO) {
                    LampacTorrServerCompatibilityPatches.restoreSettingsAfterBinaryMigration(
                        torrServerDirectory
                    )
                }
            }.onFailure { error ->
                LampacRuntimeState.appendLog(
                    "TorrServer: не удалось восстановить пользовательские настройки (" +
                        error.javaClass.simpleName + ")."
                )
            }.getOrDefault(false)
            if (torrServerSettingsRestored) {
                LampacRuntimeState.appendLog(
                    "TorrServer: пользовательские настройки восстановлены после первой загрузки нового бинарника."
                )
            }
            LampacRuntimeState.appendLog("HTTP-сервер отвечает. Проверяем регистрацию модулей и клиентский bootstrap.")
            LampacRuntimeState.update(
                LampacRuntimePhase.STARTING,
                "Проверяем регистрацию источников и модулей…"
            )
            verifyProviderRegistration()

            // Validate the actual TorrServer feature endpoint, not only that the
            // Lampac proxy route exists. A standard binary returns 404 for GST.
            val torrServerGstStatus = withContext(Dispatchers.IO) {
                readLoopbackStatus("/ts/gst/echo")
            }
            when (torrServerGstStatus) {
                in 200..299 -> {
                    val marked = withContext(Dispatchers.IO) {
                        LampacTorrServerCompatibilityPatches.markGStreamerBinaryValidated(
                            serverDirectory = torrServerDirectory,
                            architecture = torrServerArchitecture
                        )
                    }
                    LampacRuntimeState.appendLog(
                        if (marked) {
                            "TorrServer: GStreamer подтверждён HTTP $torrServerGstStatus; версия/ABI сохранены."
                        } else {
                            "TorrServer: GStreamer endpoint отвечает HTTP $torrServerGstStatus."
                        }
                    )
                }
                404 -> LampacRuntimeState.appendLog(
                    "TorrServer: /ts/gst/echo вернул HTTP 404. Используется стандартная сборка без GStreamer; " +
                        "проверьте отдельный статус /ts/echo для подтверждения обычного торрент API."
                )
                null -> LampacRuntimeState.appendLog(
                    "TorrServer: не удалось проверить /ts/gst/echo; подтверждение GST отложено."
                )
                else -> LampacRuntimeState.appendLog(
                    "TorrServer: проверка /ts/gst/echo вернула HTTP $torrServerGstStatus; подтверждение GST отложено."
                )
            }

            // ModuleRepository.UpdateModules runs inside Core.dll startup and may
            // download/replace the dynamic Aladin source after our pre-start patch.
            // Re-apply after the first ready signal; if it changed the source, restart
            // once so Lampac compiles the patched source (DynamicModule is off in the
            // Android profile, so a file change alone cannot trigger hot recompilation).
            val moduleDirectory = File(host.debianRootfsDir, "opt/lampac")
            val postStartupPatch = withContext(Dispatchers.IO) {
                LampacProviderCompatibilityPatches.apply(moduleDirectory)
            }
            postStartupPatch.patchErrors.take(3).forEach { error ->
                LampacRuntimeState.appendLog(
                    "Aladin: после обновления модулей патч совместимости не применён ($error)."
                )
            }

            // ModuleRepository.UpdateModules may replace PidTor/Controller.cs
            // after the initial timeout/API patch. Reapply it against the actual
            // synchronized source and restart once if it changed.
            val postStartupPidTorPatch = withContext(Dispatchers.IO) {
                LampacTorrentPlaybackCompatibilityPatches.applyPidTorAfterModuleSync(moduleDirectory)
            }
            when {
                postStartupPidTorPatch.updatedFiles > 0 ->
                    LampacRuntimeState.appendLog(
                        "PidTor: после синхронизации модулей повторно применён патч JacRed; требуется перезапуск для компиляции."
                    )
                postStartupPidTorPatch.alreadyPatchedFiles > 0 ->
                    LampacRuntimeState.appendLog(
                        "PidTor: исходник после синхронизации уже содержит исправление JacRed."
                    )
                postStartupPidTorPatch.filesFound == 0 ->
                    LampacRuntimeState.appendLog(
                        "PidTor: после синхронизации не найден Controller.cs; исправление поиска не подтверждено."
                    )
            }
            postStartupPidTorPatch.patchErrors.take(3).forEach { error ->
                LampacRuntimeState.appendLog("PidTor: после обновления модулей патч не применён ($error).")
            }

            // ModuleRepository.UpdateModules also replaces TorrServer/ModInit.cs.
            // Re-apply the ABI + release-marker patch after repository sync. The
            // marker makes the module discard a cached non-GStreamer binary when
            // its configured release/asset changes (e.g. MatriX.152 ARM64 GST).
            val postStartupTorrServerPatch = withContext(Dispatchers.IO) {
                val architecture = LampacProotBootstrap.runtimeArchitecture()
                    ?: throw IOException("Не удалось определить ABI PRoot для TorrServer")
                LampacTorrServerCompatibilityPatches.apply(
                    moduleDirectory,
                    architecture,
                    bundledTorrServerModInit
                )
            }
            if (postStartupTorrServerPatch.unrecognizedFiles > 0) {
                LampacRuntimeState.appendLog(
                    "TorrServer: после обновления модулей исходник не распознан; " +
                        "выбор нативного Android ARMv7-бинарника не подтверждён."
                )
            }
            postStartupTorrServerPatch.patchErrors.take(3).forEach { error ->
                LampacRuntimeState.appendLog("TorrServer: после обновления модулей: $error")
            }

            val aladinSourceChanged = postStartupPatch.updatedFiles > 0
            val pidTorSourceChanged = postStartupPidTorPatch.updatedFiles > 0
            val torrServerSourceChanged = postStartupTorrServerPatch.updatedFiles > 0
            val torrServerBinaryRemoved = postStartupTorrServerPatch.incompatibleBinaryRemoved
            if (torrServerBinaryRemoved) {
                LampacRuntimeState.appendLog(
                    "TorrServer: после синхронизации найден Linux ARM32 ELF без /system/bin/linker; " +
                        "удалён старый бинарник, будет загружена Android ARMv7-сборка и выполнен перезапуск."
                )
            }
            if (aladinSourceChanged || pidTorSourceChanged || torrServerSourceChanged || torrServerSettingsRestored || torrServerBinaryRemoved) {
                if (aladinSourceChanged) {
                    LampacRuntimeState.appendLog(
                        "Aladin: исходник обновлён репозиторием; применяем исправление после компиляции."
                    )
                }
                if (pidTorSourceChanged) {
                    LampacRuntimeState.appendLog(
                        "PidTor: исходник обновлён репозиторием; перезапускаем Core для применения исправления поиска."
                    )
                }
                if (torrServerSourceChanged) {
                    LampacRuntimeState.appendLog(
                        "TorrServer: исходник обновлён репозиторием; восстанавливаем выбор Android ARMv7 для ARM32 и ABI для остальных устройств."
                    )
                }
                if (compatibilityRestartAttempt >= 1) {
                    throw IOException(
                        "После синхронизации модулей исходники Aladin/TorrServer повторно потребовали исправления."
                    )
                }

                isStopping.set(true)
                stopSession()
                monitorJob?.cancelAndJoin()
                monitorJob = null
                serverSession = null
                isStopping.set(false)
                startInstalledServer(compatibilityRestartAttempt + 1, rollbackAttempt)
                return
            }

            if (serverSession === session && !isStopping.get()) {
                if (!ExternalMediaProxy.start()) {
                    LampacRuntimeState.appendLog("Не удалось запустить локальный прокси внешнего плеера.")
                }
                // The staged server has now passed its first startup probe.
                // Only at this point is the previous release safe to discard.
                installer.commitPendingUpdateBackup()
                LampacRuntimeState.update(LampacRuntimePhase.RUNNING, "Lampac работает • http://127.0.0.1:9118")
                updateNotification("Lampac работает • 127.0.0.1:9118")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Stop the monitor before our intentional Ctrl+C cleanup so the
            // expected signal exit (130) cannot replace the actual startup error.
            isStopping.set(true)
            ExternalMediaProxy.stop()
            stopSession()
            monitorJob?.cancelAndJoin()
            monitorJob = null
            serverSession = null

            if (!rollbackAttempt) {
                val rollback = runCatching { installer.rollbackPendingUpdateBackup() }
                if (rollback.getOrDefault(false)) {
                    LampacRuntimeState.appendLog(
                        "Новая версия Lampac не запустилась. Восстановлена предыдущая версия."
                    )
                    isStopping.set(false)
                    startInstalledServer(compatibilityRestartAttempt, rollbackAttempt = true)
                    return
                }
                rollback.exceptionOrNull()?.let {
                    LampacRuntimeState.appendLog("Не удалось выполнить откат Lampac: ${safeMessage(it)}")
                }
            }

            fail("Не удалось запустить Lampac: ${safeMessage(error)}")
        }
    }

    private fun monitorServer(session: ProotLauncher.Session) {
        monitorJob?.cancel()
        monitorJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(4096)
            val outputLines = LampacOutputLineBuffer { line ->
                if (line.isNotBlank()) {
                    LampacRuntimeState.appendLog(line)
                    if (LampacRuntimeState.state.value.phase == LampacRuntimePhase.STARTING) {
                        updateNotification(line.take(100))
                    }
                }
            }
            while (isActive && !isStopping.get()) {
                val count = runCatching { session.read(buffer) }.getOrDefault(-1)
                when {
                    count > 0 -> outputLines.append(buffer, count)
                    count <= 0 && session.exitCode != null -> break
                    else -> delay(35)
                }
            }
            outputLines.finish()

            val exitCode = session.exitCode
            if (serverSession === session && !isStopping.get()) {
                withContext(Dispatchers.Main.immediate) {
                    serverSession = null
                    ExternalMediaProxy.stop()
                    if (exitCode == 0) {
                        LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Lampac остановился")
                    } else {
                        LampacRuntimeState.update(
                            LampacRuntimePhase.ERROR,
                            "Lampac завершился с кодом ${exitCode ?: "неизвестно"}. Проверьте журнал."
                        )
                    }
                    updateNotification(LampacRuntimeState.state.value.message)
                    finishService()
                }
            }
        }
    }

    private suspend fun waitForServerReady(session: ProotLauncher.Session) {
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        var lastStatusUpdateMs = startedAtMs
        while (true) {
            if (isStopping.get()) throw CancellationException("Lampac остановлен пользователем")
            session.exitCode?.let { exitCode ->
                throw IOException("Процесс Lampac завершился с кодом ${exitCode} до готовности")
            }
            if (withContext(Dispatchers.IO) { probeLoopback() }) return
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (LampacStartupPolicy.hasTimedOut(startedAtMs, nowMs)) {
                throw IOException(
                    "Lampac не ответил за 5 минут. При первом запуске .NET компилирует модули; " +
                        "проверьте журнал и свободную память."
                )
            }
            if (nowMs - lastStatusUpdateMs >= STARTUP_STATUS_INTERVAL_MS) {
                val elapsedSeconds = ((nowMs - startedAtMs) / 1_000L).coerceAtLeast(1L)
                val status = "Lampac запускается… прошло ${elapsedSeconds} с. .NET может компилировать модули."
                LampacRuntimeState.update(LampacRuntimePhase.STARTING, status)
                updateNotification(status)
                lastStatusUpdateMs = nowMs
            }
            delay(LampacStartupPolicy.PROBE_INTERVAL_MS)
        }
    }

    /**
     * Check the real upstream provider registry after Core.dll has started.
     * This separates a missing module/client bootstrap from provider-side API or
     * CDN failures. Diagnostics are written to the visible Lampac runtime log.
     */
    private suspend fun verifyProviderRegistration() = withContext(Dispatchers.IO) {
        // Report which dynamic assemblies were actually compiled and registered.
        // A healthy /version endpoint alone does not prove the Lampa modules loaded.
        val buildInfo = readLoopbackDiagnostic("/version?type=build")
        val loadedModules = buildInfo?.let { raw ->
            runCatching {
                val modules = JSONObject(raw)
                    .optJSONObject("assemblies")
                    ?.optJSONArray("modules")
                    ?: JSONArray()
                (0 until modules.length())
                    .mapNotNull { modules.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
                    .toSet()
            }.getOrNull()
        }
        val enabledModules = runCatching {
            LampacRuntimeInstaller(applicationContext).readModuleSettings().enabledModuleIds
        }.onFailure {
            LampacRuntimeState.appendLog(
                "Не удалось прочитать список включённых модулей для проверки реестра: ${safeMessage(it)}"
            )
        }.getOrNull()
        if (loadedModules == null) {
            LampacRuntimeState.appendLog(
                "Lampac: не удалось прочитать реестр модулей из /version?type=build."
            )
        } else {
            val expected = listOf(
                "LampaWeb", "Catalog", "Tracks", "Sync", "TimeCode",
                "GStreamer", "TorrServer", "CubProxy", "TmdbProxy",
                "Online", "SISI", "JacRed", "AdminPanel"
            )
            // A module explicitly disabled in SkipModules is not expected in the
            // compiled assembly registry; do not report its absence as a failure.
            val missing = expected
                .filter { enabledModules == null || it in enabledModules }
                .filterNot(loadedModules::contains)
            LampacRuntimeState.appendLog(
                "Lampac: загружено модулей ${loadedModules.size}; " +
                    "LampaWeb/Catalog/Tracks/Sync/GStreamer/TorrServer проверены. " +
                    "Нет в реестре: ${missing.joinToString().ifBlank { "нет" }}."
            )
            LampacRuntimeState.appendLog(
                "Lampac modules: ${loadedModules.sorted().joinToString()}"
            )
        }

        // Probe the real GET routes used by the Lampa plugin loader. Include
        // Allow/Server headers so 404/405 can be attributed to a module or method.
        listOf(
            "/lampainit.js",
            "/privateinit.js",
            "/catalog.js",
            "/tracks.js",
            "/sync.js",
            "/gst.js",
            "/gst/tracks.js"
        ).forEach { endpoint ->
            LampacRuntimeState.appendLog(probeLoopbackEndpoint(endpoint))
        }

        // Probe both the standard TorrServer API and its optional GStreamer
        // endpoint. This distinguishes a stopped backend from a running
        // non-GStreamer build and records response details in the native log.
        listOf("/ts/echo", "/ts/gst/echo").forEach { endpoint ->
            LampacRuntimeState.appendLog(
                "TorrServer health: " + probeLoopbackEndpoint(endpoint, includeBody = true)
            )
        }

        // Filmix is optional in the TV module selector. Do not emit a false
        // startup warning when the user intentionally excluded it in SkipModules
        // (or excluded its OnlinePaid parent group).
        val filmixExpected = enabledModules == null || "Filmix" in enabledModules
        val withSearch = readLoopbackDiagnostic("/lite/withsearch")
        if (!filmixExpected) {
            LampacRuntimeState.appendLog(
                "Filmix отключён в настройках модулей (SkipModules); отсутствие в реестре источников ожидаемо."
            )
        } else if (withSearch == null) {
            LampacRuntimeState.appendLog("Проверка Filmix: не удалось прочитать /lite/withsearch.")
        } else {
            runCatching {
                val json = JSONArray(withSearch)
                (0 until json.length())
                    .mapNotNull { json.optString(it).takeIf(String::isNotBlank) }
                    .map { it.lowercase() }
                    .toSet()
            }.onSuccess { registered ->
                if ("pidtor" in registered) {
                    LampacRuntimeState.appendLog(
                        "PidTor: источник зарегистрирован в /lite/withsearch; проверка регистрации пройдена."
                    )
                } else {
                    LampacRuntimeState.appendLog(
                        "PidTor: источник отсутствует в /lite/withsearch. Проверьте PidTor, Online и исключения SkipModules."
                    )
                }

                if ("aladin" in registered) {
                    LampacRuntimeState.appendLog(
                        "Aladin: источник зарегистрирован в /lite/withsearch; серверный модуль загружен."
                    )
                } else {
                    LampacRuntimeState.appendLog(
                        "Aladin: отсутствует в /lite/withsearch. Проверьте загрузку OnlineRUS/Aladin и ошибки компиляции."
                    )
                }

                if ("filmix" in registered) {
                    LampacRuntimeState.appendLog("Lampac зарегистрировал источник Filmix.")
                } else {
                    LampacRuntimeState.appendLog(
                        "Filmix включён, но не зарегистрирован в /lite/withsearch. " +
                            "Проверьте manifest.json и ошибки компиляции модуля."
                    )
                }
            }.onFailure {
                LampacRuntimeState.appendLog("Не удалось разобрать список провайдеров Lampac.")
            }
        }
    }

    private fun readLoopbackStatus(path: String): Int? {
        val connection = runCatching {
            (URL("http://127.0.0.1:9118$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                // TorrServerController cancels the upstream echo request after
                // five seconds. Allow its HTTP error/success response to arrive.
                readTimeout = 7_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Lampa-Android/${BuildConfig.VERSION_NAME}")
            }
        }.getOrNull() ?: return null

        return try {
            connection.responseCode
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun probeLoopbackEndpoint(path: String, includeBody: Boolean = false): String {
        val connection = runCatching {
            (URL("http://127.0.0.1:9118$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                // The TorrServer echo routes have a five-second upstream
                // cancellation window; other bootstrap probes stay lightweight.
                readTimeout = if (path == "/ts/echo" || path == "/ts/gst/echo") 7_000 else 3_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Lampa-Android/${BuildConfig.VERSION_NAME}")
            }
        }.getOrNull() ?: return "Lampac route probe $path: connection could not be created"

        return try {
            val status = connection.responseCode
            val allow = connection.getHeaderField("Allow").orEmpty().ifBlank { "-" }
            val server = connection.getHeaderField("Server").orEmpty().ifBlank { "-" }
            val contentType = connection.contentType.orEmpty().ifBlank { "-" }
            val preview = if (status >= 400 || includeBody) {
                runCatching {
                    (connection.errorStream ?: connection.inputStream)
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText().take(180).replace("\\n", " ").replace("\\r", " ") }
                }.getOrDefault("")
            } else {
                ""
            }
            "Lampac route probe GET $path -> HTTP $status; Allow=$allow; Server=$server; Type=$contentType" +
                if (preview.isNotBlank()) "; body=$preview" else ""
        } catch (error: Exception) {
            "Lampac route probe GET $path failed: ${error.javaClass.simpleName}: ${safeMessage(error)}"
        } finally {
            connection.disconnect()
        }
    }

    private fun readLoopbackDiagnostic(path: String): String? {
        val connection = runCatching {
            (URL("http://127.0.0.1:9118$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_000
                readTimeout = 3_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Lampa-Android/${BuildConfig.VERSION_NAME}")
            }
        }.getOrNull() ?: return null

        return try {
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun probeLoopback(): Boolean {
        val connection = runCatching {
            (URL("http://127.0.0.1:9118/version?type=hash").openConnection() as HttpURLConnection).apply {
                connectTimeout = 900
                readTimeout = 1_200
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Lampa-Android/${BuildConfig.VERSION_NAME}")
            }
        }.getOrNull() ?: return false
        return try {
            val status = connection.responseCode
            status in 200..299 && connection.inputStream.use { it.read() >= 0 }
        } catch (_: Exception) {
            false
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun restartInstalledServer() {
        if (!LampacRuntimeInstaller(applicationContext).isInstalled()) {
            LampacRuntimeState.update(
                LampacRuntimePhase.ERROR,
                "Встроенный Lampac не установлен. Сначала выберите «Установить полный Lampac»."
            )
            finishService()
            return
        }

        LampacRuntimeState.update(LampacRuntimePhase.STOPPING, "Применяем настройки модулей и перезапускаем Lampac…")
        updateNotification("Перезапуск Lampac…")
        isStopping.set(true)
        ExternalMediaProxy.stop()
        stopSession()
        monitorJob?.cancelAndJoin()
        monitorJob = null
        serverSession = null
        isStopping.set(false)
        startInstalledServer()
    }

    private fun stopServer() {
        if (!isStopping.compareAndSet(false, true)) return
        ExternalMediaProxy.stop()
        operationJob?.cancel()
        scope.launch {
            LampacRuntimeState.update(LampacRuntimePhase.STOPPING, "Останавливаем Lampac…")
            updateNotification("Останавливаем Lampac…")
            stopSession()
            monitorJob?.cancel()
            serverSession = null
            if (LampacRuntimeInstaller(applicationContext).isInstalled()) {
                LampacRuntimeState.update(LampacRuntimePhase.INSTALLED, "Lampac остановлен")
            } else {
                LampacRuntimeState.update(LampacRuntimePhase.IDLE, "Lampac ещё не установлен")
            }
            finishService()
        }
    }

    private suspend fun stopSession() {
        val session = serverSession ?: return
        withContext(Dispatchers.IO) {
            runCatching { session.write(byteArrayOf(3)) }
            repeat(40) {
                if (session.exitCode != null) return@withContext
                delay(100)
            }
            session.close()
        }
    }

    private fun fail(message: String) {
        LampacRuntimeState.update(LampacRuntimePhase.ERROR, message)
        LampacRuntimeState.appendLog(message)
        updateNotification(message)
        scope.launch {
            delay(1_500)
            finishService()
        }
    }

    private fun finishService() {
        ExternalMediaProxy.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startAsForeground(status: String) {
        val notification = buildNotification(status)
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, 0)
        }
    }

    private fun updateNotification(status: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(status))
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, LampacRuntimeService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lampa)
            .setContentTitle("Lampa • Lampac")
            .setContentText(LampacLogSanitizer.sanitize(status).take(140))
            .setContentIntent(openPending)
            .setOngoing(serverSession != null || operationJob?.isActive == true)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_lampa, "Остановить", stopPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Встроенный Lampac",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Статус локального медиасервера Lampa"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun safeMessage(error: Throwable): String =
        LampacLogSanitizer.sanitize(error.message.orEmpty()).take(200)
            .ifBlank { error.javaClass.simpleName }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isStopping.set(true)
        ExternalMediaProxy.stop()
        monitorJob?.cancel()
        serverSession?.close()
        serverSession = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "lampa-lampac-runtime"
        private const val NOTIFICATION_ID = 4412
        private const val NOTIFICATION_UPDATE_INTERVAL_MS = 1_000L
        private const val STARTUP_STATUS_INTERVAL_MS = 5_000L

        const val ACTION_INSTALL_AND_START = "app.jacket.mobile.lampac.INSTALL_AND_START"
        const val ACTION_START = "app.jacket.mobile.lampac.START"
        const val ACTION_RESTART = "app.jacket.mobile.lampac.RESTART"
        const val ACTION_UPDATE_LAMPAC = "app.jacket.mobile.lampac.UPDATE_LAMPAC"
        const val ACTION_STOP = "app.jacket.mobile.lampac.STOP"

        private const val EXTRA_UPDATE_VERSION = "update_version"
        private const val EXTRA_UPDATE_URL = "update_url"
        private const val EXTRA_UPDATE_SHA256 = "update_sha256"
        private const val EXTRA_UPDATE_SIZE = "update_size"

        fun installAndStart(context: Context) =
            startForeground(context, ACTION_INSTALL_AND_START)

        fun start(context: Context) =
            startForeground(context, ACTION_START)

        fun restart(context: Context) =
            startForeground(context, ACTION_RESTART)

        fun updateLampac(
            context: Context,
            version: String,
            url: String,
            sha256: String,
            sizeBytes: Long
        ) {
            val intent = Intent(context, LampacRuntimeService::class.java)
                .setAction(ACTION_UPDATE_LAMPAC)
                .putExtra(EXTRA_UPDATE_VERSION, version)
                .putExtra(EXTRA_UPDATE_URL, url)
                .putExtra(EXTRA_UPDATE_SHA256, sha256)
                .putExtra(EXTRA_UPDATE_SIZE, sizeBytes)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LampacRuntimeService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        private fun startForeground(context: Context, action: String) {
            val intent = Intent(context, LampacRuntimeService::class.java).setAction(action)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
