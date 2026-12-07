package app.jacket.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.jacket.mobile.adblock.AdBlockPolicy
import app.jacket.mobile.byedpi.ByeDpiSettingsDialog
import app.jacket.mobile.lampac.LampacRuntimeInstaller
import app.jacket.mobile.lampac.LampacTrackerAuth
import app.jacket.mobile.lampac.LampacModuleInfo
import app.jacket.mobile.lampac.LampacRuntimePhase
import app.jacket.mobile.lampac.LampacRuntimeService
import app.jacket.mobile.lampac.LampacRuntimeState
import app.jacket.mobile.lampac.LampaUpdateManager
import app.jacket.mobile.lampac.UpdateCheckResult
import androidx.compose.runtime.key
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext


private enum class TrackerTextField { HOST, USERNAME, PASSWORD }

private data class TrackerTextEdit(
    val trackerId: String,
    val field: TrackerTextField
)

@Composable
fun LampaApp(onExit: () -> Unit) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val runtime by LampacRuntimeState.state.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    val runtimeLogScrollState = rememberScrollState()
    LaunchedEffect(runtime.logs.size) {
        runtimeLogScrollState.scrollTo(runtimeLogScrollState.maxValue)
    }
    var settingsVisible by remember { mutableStateOf(false) }
    var adminPanelPassword by remember { mutableStateOf<String?>(null) }
    var adminPanelPasswordMessage by remember { mutableStateOf<String?>(null) }
    var adminPanelPasswordLoading by remember { mutableStateOf(false) }
    var adminPanelNavigationRequest by remember { mutableStateOf(0) }
    var adBlockSettingsVisible by remember { mutableStateOf(false) }
    var byeDpiSettingsVisible by remember { mutableStateOf(false) }
    var blockAdDomains by remember { mutableStateOf(true) }
    var blockTrackers by remember { mutableStateOf(false) }
    var removeStreamAds by remember { mutableStateOf(true) }
    var modulesVisible by remember { mutableStateOf(false) }
    var moduleLoading by remember { mutableStateOf(false) }
    var moduleSaving by remember { mutableStateOf(false) }
    var moduleError by remember { mutableStateOf<String?>(null) }
    var moduleSearch by remember { mutableStateOf("") }
    var moduleList by remember { mutableStateOf(emptyList<LampacModuleInfo>()) }
    var enabledModuleIds by remember { mutableStateOf(emptySet<String>()) }
    var trackersVisible by remember { mutableStateOf(false) }
    var professionalSettingsVisible by remember { mutableStateOf(false) }
    var trackerLoading by remember { mutableStateOf(false) }
    var trackerSaving by remember { mutableStateOf(false) }
    var trackerError by remember { mutableStateOf<String?>(null) }
    var trackerSettings by remember { mutableStateOf(emptyList<LampacTrackerAuth>()) }
    var expandedTrackerProxyId by remember { mutableStateOf<String?>(null) }
    var trackerEditorId by remember { mutableStateOf<String?>(null) }
    var trackerTextEditor by remember { mutableStateOf<TrackerTextEdit?>(null) }
    var trackerTextDraft by remember { mutableStateOf("") }
    var installed by remember { mutableStateOf(false) }
    var checkingInstallation by remember { mutableStateOf(true) }
    var updatesVisible by remember { mutableStateOf(false) }
    var updateChecking by remember { mutableStateOf(false) }
    var updateCheck by remember { mutableStateOf<UpdateCheckResult?>(null) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var lampaUpdating by remember { mutableStateOf(false) }
    var lampaUpdateProgress by remember { mutableStateOf<Int?>(null) }
    var webAssetRevision by remember { mutableStateOf(0) }
    var webBootStatus by remember { mutableStateOf("Ожидаем запуска интерфейса Lampa") }
    var webBootInterfaceRendered by remember { mutableStateOf(false) }
    var webBootDiagnosticsVisible by remember { mutableStateOf(false) }
    var webReloadRequest by remember { mutableStateOf(0) }
    val latestWebBootStatus = rememberUpdatedState(webBootStatus)
    val latestWebBootInterfaceRendered = rememberUpdatedState(webBootInterfaceRendered)
    val busy = checkingInstallation || runtime.phase == LampacRuntimePhase.INSTALLING ||
        runtime.phase == LampacRuntimePhase.STARTING ||
        runtime.phase == LampacRuntimePhase.STOPPING
    // Read the delegated StateFlow snapshot once; this also keeps nullable progress
    // smart-casts stable inside Compose's deferred progress lambda.
    val progress = runtime.progress
    // Start the timeout again when WebView actually begins loading. The previous
    // timer started at screen composition and could expire while Lampac was still
    // preparing Debian/PRoot, before the main Lampa page had even started.
    LaunchedEffect(webReloadRequest, webBootStatus) {
        delay(120_000)
        if (!latestWebBootStatus.value.contains("готова", ignoreCase = true) &&
            !latestWebBootStatus.value.contains("задерживается", ignoreCase = true) &&
            !latestWebBootStatus.value.contains("завершается", ignoreCase = true)) {
            // Some TV devices take longer to finish the first Lampa initialization.
            // Keep the diagnostic timeout generous so normal startup is not marked
            // as delayed while the JavaScript bootstrap is still progressing.
            webBootStatus = if (latestWebBootInterfaceRendered.value) {
                "Lampa: интерфейс работает; завершается инициализация сервисов"
            } else {
                "Lampa: запуск задерживается; подробности находятся в журнале"
            }
            LampacRuntimeState.appendLog(
                "Диагностика запуска: через 120 секунд финальное событие готовности не получено. " +
                    "Интерфейс отрисован: ${latestWebBootInterfaceRendered.value}. " +
                    "Последний статус: ${latestWebBootStatus.value}. Автоматическое окно отключено."
            )
        }
    }

    LaunchedEffect(settingsVisible) {
        if (!settingsVisible) {
            adminPanelPassword = null
            adminPanelPasswordMessage = null
        }
    }

    LaunchedEffect(Unit) {
        installed = withContext(Dispatchers.IO) {
            runCatching { LampacRuntimeInstaller(context).isInstalled() }.getOrDefault(false)
        }
        checkingInstallation = false
        if (installed && runtime.phase == LampacRuntimePhase.IDLE) {
            LampacRuntimeState.update(
                LampacRuntimePhase.INSTALLED,
                "Полный Lampac NextGen установлен. Сервер остановлен."
            )
        }
    }

    LaunchedEffect(runtime.phase) {
        when (runtime.phase) {
            LampacRuntimePhase.INSTALLED, LampacRuntimePhase.RUNNING -> installed = true
            LampacRuntimePhase.ERROR -> {
                installed = withContext(Dispatchers.IO) {
                    runCatching { LampacRuntimeInstaller(context).isInstalled() }.getOrDefault(false)
                }
            }
            else -> Unit
        }
    }

    LaunchedEffect(runtime.phase, updatesVisible) {
        // Refresh the displayed Lampac version when the update service has
        // completed its restart, and whenever the update centre is opened.
        if (updatesVisible && runtime.phase == LampacRuntimePhase.RUNNING && updateCheck != null) {
            updateChecking = true
            val result = withContext(Dispatchers.IO) {
                runCatching { LampaUpdateManager(context).checkUpdates() }
            }
            result.onSuccess { updateCheck = it }
                .onFailure { updateError = it.message ?: "Не удалось обновить сведения о версиях" }
            updateChecking = false
        }
    }

    LaunchedEffect(adBlockSettingsVisible) {
        if (adBlockSettingsVisible) {
            val preferences = context.getSharedPreferences(
                AdBlockPolicy.PREFERENCES_NAME,
                android.content.Context.MODE_PRIVATE
            )
            blockAdDomains = preferences.getBoolean(AdBlockPolicy.KEY_BLOCK_AD_DOMAINS, true)
            blockTrackers = preferences.getBoolean(AdBlockPolicy.KEY_BLOCK_TRACKERS, false)
            removeStreamAds = preferences.getBoolean(AdBlockPolicy.KEY_REMOVE_STREAM_ADS, true)
        }
    }

    LaunchedEffect(trackersVisible) {
        if (trackersVisible) {
            trackerLoading = true
            trackerError = null
            val result = withContext(Dispatchers.IO) {
                runCatching { LampacRuntimeInstaller(context).readTrackerSettings() }
            }
            result.onSuccess { trackerSettings = it }
                .onFailure { error -> trackerError = error.message ?: "Не удалось прочитать настройки трекеров" }
            trackerLoading = false
        }
    }

    LaunchedEffect(modulesVisible) {
        if (modulesVisible) {
            moduleLoading = true
            moduleError = null
            moduleSearch = ""
            val result = withContext(Dispatchers.IO) {
                runCatching { LampacRuntimeInstaller(context).readModuleSettings() }
            }
            result.onSuccess { settings ->
                moduleList = settings.modules
                enabledModuleIds = settings.enabledModuleIds
            }.onFailure { error ->
                moduleError = error.message ?: "Не удалось прочитать список модулей"
            }
            moduleLoading = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (busy) {
            // Android 9 runs this device's system Chromium in the app process.
            // Dispose the WebView while Debian/APT/.NET/Lampac are being installed
            // so its JavaScript heap does not compete with the installer.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    runtime.message,
                    modifier = Modifier.padding(top = 16.dp),
                    color = Color.White,
                    fontWeight = FontWeight.Medium
                )
                progress?.let { Text("$it%", color = Color.White) }
            }
        } else {
            key(webAssetRevision) {
                LampaWebViewScreen(
                    modifier = Modifier.fillMaxSize(),
                    onBack = onExit,
                    onOpenLampacSettings = { settingsVisible = true },
                    onOpenAdBlockSettings = { adBlockSettingsVisible = true },
                    onOpenByeDpi = { byeDpiSettingsVisible = true },
                    adminPanelNavigationRequest = adminPanelNavigationRequest,
                    onBootStatus = { status ->
                        webBootStatus = status
                        when {
                            status.contains("загружается локальный интерфейс", ignoreCase = true) ||
                                status.contains("повторная загрузка интерфейса", ignoreCase = true) ->
                                webBootInterfaceRendered = false
                            status.contains("готова", ignoreCase = true) ->
                                webBootInterfaceRendered = true
                        }
                    },
                    reloadRequest = webReloadRequest
                )
            }
        }


    }

    if (webBootDiagnosticsVisible) {
        AlertDialog(
            onDismissRequest = { webBootDiagnosticsVisible = false },
            title = { Text("Диагностика запуска Lampa", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Текущий статус: $webBootStatus", fontWeight = FontWeight.Medium)
                    Text(
                        "Последние сообщения WebView, JavaScript и локальных ресурсов:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    runtime.logs.takeLast(30).forEach { line ->
                        Text(line, style = MaterialTheme.typography.labelSmall)
                    }
                    if (runtime.logs.isEmpty()) {
                        Text("Сообщения пока не получены.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        webBootDiagnosticsVisible = false
                        webBootStatus = "Запрошена повторная загрузка Lampa"
                        webReloadRequest += 1
                    }) {
                        Text("Перезапустить")
                    }
                    TextButton(onClick = {
                        clipboardManager.setText(
                            AnnotatedString(
                                buildString {
                                    appendLine("Статус: $webBootStatus")
                                    append(runtime.logs.joinToString("\n"))
                                }
                            )
                        )
                    }) {
                        Text("Копировать журнал")
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { webBootDiagnosticsVisible = false }) {
                    Text("Закрыть")
                }
            }
        )
    }

    if (settingsVisible) {
        AlertDialog(
            onDismissRequest = { if (!busy) settingsVisible = false },
            title = {
                Text("Полный Lampac NextGen", fontWeight = FontWeight.Bold)
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(runtime.message, fontWeight = FontWeight.Medium)
                    when {
                        progress != null -> {
                            LinearProgressIndicator(
                                progress = { progress.coerceIn(0, 100) / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text("$progress%")
                        }
                        busy -> {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                "Идёт подготовка или запуск. Не закрывайте это окно: ниже будут появляться этапы и сообщения сервера.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Text(
                        "Устанавливается официальный полный серверный архив, .NET 10, Chromium, FFmpeg и GStreamer. Требуется несколько гигабайт свободной памяти. Настройки сервера сохраняются при обновлении приложения.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (installed) {
                        TextButton(
                            enabled = !busy && !moduleSaving && !lampaUpdating,
                            onClick = {
                                settingsVisible = false
                                updatesVisible = true
                            }
                        ) {
                            Text("Обновления Lampa и Lampac")
                        }
                        TextButton(
                            enabled = !busy && !moduleSaving && !trackerSaving,
                            onClick = {
                                settingsVisible = false
                                trackersVisible = true
                            }
                        ) {
                            Text("Настройки торрент-трекеров")
                        }
                        TextButton(
                            enabled = !busy && !moduleSaving,
                            onClick = {
                                settingsVisible = false
                                modulesVisible = true
                            }
                        ) {
                            Text("Выбрать загружаемые модули")
                        }
                        TextButton(
                            enabled = !busy && !moduleSaving && !trackerSaving && !lampaUpdating,
                            onClick = {
                                settingsVisible = false
                                professionalSettingsVisible = true
                            }
                        ) {
                            Text("Профессиональное управление Lampac")
                        }
                        Text(
                            "Ненужные модули можно отключить: они будут исключены из компиляции при следующем запуске Lampac.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "Admin Panel защищена root-паролем. Сервер остаётся доступен только через 127.0.0.1.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        TextButton(
                            enabled = runtime.phase == LampacRuntimePhase.RUNNING,
                            onClick = {
                                settingsVisible = false
                                adminPanelNavigationRequest += 1
                            }
                        ) {
                            Text("Открыть Admin Panel")
                        }
                        TextButton(
                            enabled = !adminPanelPasswordLoading,
                            onClick = {
                                coroutineScope.launch {
                                    adminPanelPasswordLoading = true
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            LampacRuntimeInstaller(context).readAdminPanelPassword()
                                        }
                                    }
                                    if (settingsVisible) {
                                        adminPanelPassword = result.getOrNull()
                                        adminPanelPasswordMessage = when {
                                            result.isFailure -> result.exceptionOrNull()?.message
                                                ?: "Не удалось прочитать root-пароль Lampac."
                                            adminPanelPassword == null ->
                                                "Пароль ещё не создан. Запустите Lampac и повторите запрос."
                                            else -> null
                                        }
                                    }
                                    adminPanelPasswordLoading = false
                                }
                            }
                        ) {
                            Text(if (adminPanelPasswordLoading) "Читаем пароль…" else "Показать root-пароль")
                        }
                        adminPanelPassword?.let { password ->
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text("Пароль Admin Panel", fontWeight = FontWeight.Bold)
                                    Text(password, style = MaterialTheme.typography.bodyMedium)
                                    TextButton(
                                        onClick = {
                                            clipboardManager.setText(AnnotatedString(password))
                                        }
                                    ) {
                                        Text("Копировать пароль")
                                    }
                                }
                            }
                        }
                        adminPanelPasswordMessage?.let { message ->
                            Text(message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (runtime.logs.isNotEmpty()) {
                        Text(
                            "Журнал запуска • последние ${runtime.logs.size} сообщений",
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.labelMedium
                        )
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 72.dp, max = 220.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .padding(10.dp)
                                    .verticalScroll(runtimeLogScrollState),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                runtime.logs.forEach { line ->
                                    Text(
                                        line,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                        TextButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(runtime.logs.joinToString("\n")))
                            }
                        ) {
                            Text("Копировать полный журнал")
                        }
                    } else if (busy) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                "Журнал пока пуст. Ожидаем вывод PRoot/.NET и сообщения о готовности Lampac…",
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        checkingInstallation -> {
                            Button(enabled = false, onClick = {}) { Text("Проверка Lampac…") }
                        }
                        runtime.phase == LampacRuntimePhase.RUNNING -> {
                            Button(
                                enabled = !busy,
                                onClick = { LampacRuntimeService.stop(context) }
                            ) { Text("Остановить") }
                        }
                        installed -> {
                            Button(
                                enabled = !busy,
                                onClick = { LampacRuntimeService.start(context) }
                            ) { Text("Запустить") }
                        }
                        else -> {
                            Button(
                                enabled = !busy,
                                onClick = { LampacRuntimeService.installAndStart(context) }
                            ) { Text("Установить полный Lampac") }
                        }
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = { settingsVisible = false }
                    ) { Text("Закрыть") }
                }
            }
        )
    }

    if (adBlockSettingsVisible) {
        AlertDialog(
            onDismissRequest = { adBlockSettingsVisible = false },
            title = { Text("Блокировка рекламы", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Удалять рекламу внутри видеопотока", fontWeight = FontWeight.Medium)
                            Text(
                                "Удалять HLS-сегменты и DASH-периоды по cue/SCTE-35, DATERANGE, рекламным меткам и явным ad-именам в адресах сегментов и периодов.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = removeStreamAds,
                            onCheckedChange = { enabled ->
                                removeStreamAds = enabled
                                context.getSharedPreferences(
                                    AdBlockPolicy.PREFERENCES_NAME,
                                    android.content.Context.MODE_PRIVATE
                                ).edit().putBoolean(AdBlockPolicy.KEY_REMOVE_STREAM_ADS, enabled).apply()
                            }
                        )
                    }
                    Text(
                        "Если реклама уже склеена с фильмом в общий MP4/TS или отдаётся без меток и отдельных рекламных адресов, безопасно отличить её от фильма по манифесту невозможно.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Рекламные домены", fontWeight = FontWeight.Medium)
                            Text(
                                "Блокировать известные сторонние рекламные сети в запросах WebView.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = blockAdDomains,
                            onCheckedChange = { enabled ->
                                blockAdDomains = enabled
                                context.getSharedPreferences(
                                    AdBlockPolicy.PREFERENCES_NAME,
                                    android.content.Context.MODE_PRIVATE
                                ).edit().putBoolean(AdBlockPolicy.KEY_BLOCK_AD_DOMAINS, enabled).apply()
                            }
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Аналитические трекеры", fontWeight = FontWeight.Medium)
                            Text(
                                "Дополнительно блокировать известные сервисы аналитики. Некоторые сайты могут потерять статистику или отдельные функции.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = blockTrackers,
                            onCheckedChange = { enabled ->
                                blockTrackers = enabled
                                context.getSharedPreferences(
                                    AdBlockPolicy.PREFERENCES_NAME,
                                    android.content.Context.MODE_PRIVATE
                                ).edit().putBoolean(AdBlockPolicy.KEY_BLOCK_TRACKERS, enabled).apply()
                            }
                        )
                    }
                    Text(
                        "Фильтр HLS/DASH применяется во встроенном плеере и при передаче потока во внешний плеер через локальный прокси. Реклама, уже встроенная в единый MP4/TS или неотличимая от фильма по манифесту, может остаться.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { adBlockSettingsVisible = false }) {
                    Text("Готово")
                }
            }
        )
    }

    if (byeDpiSettingsVisible) {
        ByeDpiSettingsDialog(
            onDismiss = { byeDpiSettingsVisible = false }
        )
    }

    if (modulesVisible) {
        val availableModules = moduleList.filter { it.enabledInManifest }
        val filteredModules = moduleList.filter { module ->
            moduleSearch.isBlank() ||
                module.id.contains(moduleSearch, ignoreCase = true) ||
                module.groupId?.contains(moduleSearch, ignoreCase = true) == true
        }
        val groupedModules = filteredModules.groupBy { it.groupId ?: "Основные модули" }
        val allAvailableIds = availableModules.map { it.id }.toSet()

        AlertDialog(
            onDismissRequest = {
                if (!moduleSaving) {
                    modulesVisible = false
                    settingsVisible = true
                }
            },
            title = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Модули Lampac", fontWeight = FontWeight.Bold)
                    Text(
                        "${enabledModuleIds.intersect(allAvailableIds).size} из ${availableModules.size} включено",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Список читается из manifest.json установленного Lampac. Отключённые модули не будут компилироваться при запуске.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            enabled = !moduleLoading && !moduleSaving,
                            onClick = { enabledModuleIds = allAvailableIds }
                        ) { Text("Включить все") }
                        TextButton(
                            enabled = !moduleLoading && !moduleSaving,
                            onClick = { enabledModuleIds = emptySet() }
                        ) { Text("Отключить все") }
                    }
                    OutlinedTextField(
                        value = moduleSearch,
                        onValueChange = { moduleSearch = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Поиск модуля") }
                    )

                    when {
                        moduleLoading -> {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text("Читаем список модулей…")
                        }
                        moduleError != null -> {
                            Text(
                                moduleError.orEmpty(),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        moduleList.isEmpty() -> {
                            Text("В установленном архиве не найдены manifest.json модулей.")
                        }
                        filteredModules.isEmpty() -> {
                            Text("По этому запросу модули не найдены.")
                        }
                        else -> {
                            groupedModules.forEach { (groupName, entries) ->
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            groupName,
                                            modifier = Modifier.weight(1f),
                                            fontWeight = FontWeight.Bold,
                                            style = MaterialTheme.typography.titleSmall
                                        )
                                        val groupIds = entries
                                            .filter { it.enabledInManifest }
                                            .map { it.id }
                                            .toSet()
                                        TextButton(
                                            enabled = groupIds.isNotEmpty() && !moduleSaving,
                                            onClick = { enabledModuleIds = enabledModuleIds + groupIds }
                                        ) { Text("Все") }
                                        TextButton(
                                            enabled = groupIds.isNotEmpty() && !moduleSaving,
                                            onClick = { enabledModuleIds = enabledModuleIds - groupIds }
                                        ) { Text("Нет") }
                                    }
                                    entries.forEach { module ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(
                                                checked = module.id in enabledModuleIds,
                                                enabled = module.enabledInManifest && !moduleSaving,
                                                onCheckedChange = { checked ->
                                                    enabledModuleIds = if (checked) {
                                                        enabledModuleIds + module.id
                                                    } else {
                                                        enabledModuleIds - module.id
                                                    }
                                                }
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(module.id, style = MaterialTheme.typography.bodyMedium)
                                                if (!module.enabledInManifest) {
                                                    Text(
                                                        "Запрещён в manifest.json",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (moduleSaving) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Сохраняем настройки модулей…")
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !moduleLoading && !moduleSaving && moduleError == null && moduleList.isNotEmpty(),
                        onClick = {
                            val restartAfterSave = runtime.phase == LampacRuntimePhase.RUNNING
                            coroutineScope.launch {
                                moduleSaving = true
                                moduleError = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        LampacRuntimeInstaller(context).saveModuleSettings(enabledModuleIds)
                                    }
                                }
                                moduleSaving = false
                                result.onSuccess {
                                    modulesVisible = false
                                    settingsVisible = true
                                    if (restartAfterSave) {
                                        LampacRuntimeService.restart(context)
                                    }
                                }.onFailure { error ->
                                    moduleError = error.message ?: "Не удалось сохранить список модулей"
                                }
                            }
                        }
                    ) {
                        Text(
                            when {
                                moduleSaving -> "Сохранение…"
                                runtime.phase == LampacRuntimePhase.RUNNING -> "Сохранить и перезапустить"
                                else -> "Сохранить"
                            }
                        )
                    }
                    TextButton(
                        enabled = !moduleSaving,
                        onClick = {
                            modulesVisible = false
                            settingsVisible = true
                        }
                    ) { Text("Отмена") }
                }
            }

        )
    }

    if (trackersVisible) {
        AlertDialog(
            onDismissRequest = {
                if (!trackerSaving && trackerEditorId == null && trackerTextEditor == null) {
                    trackersVisible = false
                    settingsVisible = true
                }
            },
            title = { Text("Настройки торрент-трекеров", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Выберите трекер и откройте его отдельную карточку. Адрес, логин и пароль редактируются только по отдельной команде.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (trackerLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Читаем сохранённые настройки…")
                    }
                    trackerSettings.forEachIndexed { index, tracker ->
                        val title = when (tracker.id) {
                            "Rutor" -> "Rutor"
                            "Megapeer" -> "Megapeer"
                            "TorrentBy" -> "Torrent.by"
                            "Rutracker" -> "RuTracker"
                            "Toloka" -> "Толока"
                            "Animelayer" -> "AnimeLayer"
                            "Selezen" -> "Selezen"
                            "Lostfilm" -> "LostFilm"
                            "Kinozal" -> "Кинозал.ТВ"
                            "NNMClub" -> "NNMClub"
                            "Bitru" -> "Bitru"
                            "BigFanGroup" -> "BigFanGroup"
                            "Anilibria" -> "AniLibria"
                            "Anifilm" -> "AniFilm"
                            else -> tracker.id
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(title, fontWeight = FontWeight.Bold)
                                    Text(
                                        (if (tracker.username.isBlank()) "логин не задан" else "логин задан") +
                                            " • " +
                                            (if (tracker.password.isBlank()) "пароль не задан" else "пароль сохранён"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = tracker.enabled,
                                    enabled = !trackerLoading && !trackerSaving,
                                    onCheckedChange = { enabled ->
                                        trackerSettings = trackerSettings.toMutableList().also {
                                            it[index] = tracker.copy(enabled = enabled)
                                        }
                                    }
                                )
                                TextButton(
                                    enabled = !trackerLoading && !trackerSaving,
                                    onClick = { trackerEditorId = tracker.id }
                                ) { Text("Настроить") }
                            }
                        }
                    }
                    trackerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (trackerSaving) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Сохраняем настройки трекеров…")
                    }
                    Text(
                        "Настройки сохраняются в init.conf. После сохранения работающий Lampac будет перезапущен.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !trackerLoading && !trackerSaving && trackerSettings.isNotEmpty(),
                        onClick = {
                            val valuesToSave = trackerSettings
                            val restartAfterSave = runtime.phase == LampacRuntimePhase.RUNNING
                            coroutineScope.launch {
                                trackerSaving = true
                                trackerError = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { LampacRuntimeInstaller(context).saveTrackerSettings(valuesToSave) }
                                }
                                trackerSaving = false
                                result.onSuccess {
                                    trackersVisible = false
                                    trackerEditorId = null
                                    trackerTextEditor = null
                                    settingsVisible = true
                                    if (restartAfterSave) LampacRuntimeService.restart(context)
                                }.onFailure { trackerError = it.message ?: "Не удалось сохранить настройки трекеров" }
                            }
                        }
                    ) {
                        Text(if (trackerSaving) "Сохранение…" else if (runtime.phase == LampacRuntimePhase.RUNNING) {
                            "Сохранить и перезапустить"
                        } else "Сохранить")
                    }
                    TextButton(
                        enabled = !trackerSaving,
                        onClick = {
                            trackersVisible = false
                            trackerEditorId = null
                            trackerTextEditor = null
                            settingsVisible = true
                        }
                    ) { Text("Отмена") }
                }
            }
        )
    }

    trackerEditorId?.let { editorId ->
        val index = trackerSettings.indexOfFirst { it.id == editorId }
        if (index >= 0) {
            val tracker = trackerSettings[index]
            AlertDialog(
                onDismissRequest = { if (!trackerSaving && trackerTextEditor == null) trackerEditorId = null },
                title = { Text("Трекер • $editorId", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Адрес сайта", fontWeight = FontWeight.Medium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tracker.host.ifBlank { "Адрес по умолчанию" }, Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                trackerTextDraft = tracker.host
                                trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.HOST)
                            }) { Text(if (tracker.host.isBlank()) "Задать" else "Изменить") }
                        }
                        Text("Авторизация", fontWeight = FontWeight.Medium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(tracker.username.ifBlank { "Логин не задан" }, Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                trackerTextDraft = tracker.username
                                trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.USERNAME)
                            }) { Text(if (tracker.username.isBlank()) "Задать логин" else "Изменить") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (tracker.password.isBlank()) "Пароль не задан" else "Пароль сохранён ••••••••",
                                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = {
                                trackerTextDraft = tracker.password
                                trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.PASSWORD)
                            }) { Text(if (tracker.password.isBlank()) "Задать пароль" else "Изменить") }
                        }
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Прокси для поиска и API", Modifier.weight(1f))
                            Switch(checked = tracker.useProxy, onCheckedChange = { enabled ->
                                trackerSettings = trackerSettings.toMutableList().also {
                                    it[index] = tracker.copy(useProxy = enabled)
                                }
                            })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Прокси для потоков", Modifier.weight(1f))
                            Switch(checked = tracker.useProxyStream, onCheckedChange = { enabled ->
                                trackerSettings = trackerSettings.toMutableList().also {
                                    it[index] = tracker.copy(useProxyStream = enabled)
                                }
                            })
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Профиль прокси", fontWeight = FontWeight.Medium)
                            Text(tracker.globalNameProxy.ifBlank { "Общий прокси Lampac" },
                                style = MaterialTheme.typography.bodySmall)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = {
                                    expandedTrackerProxyId = if (expandedTrackerProxyId == tracker.id) null else tracker.id
                                }) { Text("Выбрать профиль") }
                                DropdownMenu(
                                    expanded = expandedTrackerProxyId == tracker.id,
                                    onDismissRequest = { expandedTrackerProxyId = null }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Общий прокси Lampac") },
                                        onClick = {
                                            trackerSettings = trackerSettings.toMutableList().also {
                                                it[index] = tracker.copy(globalNameProxy = "", useProxy = true)
                                            }
                                            expandedTrackerProxyId = null
                                        }
                                    )
                                    tracker.availableProxyNames.distinct().forEach { proxyName ->
                                        DropdownMenuItem(
                                            text = { Text(proxyName) },
                                            onClick = {
                                                trackerSettings = trackerSettings.toMutableList().also {
                                                    it[index] = tracker.copy(globalNameProxy = proxyName, useProxy = true)
                                                }
                                                expandedTrackerProxyId = null
                                            }
                                        )
                                    }
                                }
                            }
                            if (tracker.availableProxyNames.isEmpty()) {
                                Text("Именованных профилей нет. Добавьте их в «Профессиональное управление → Прокси».",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { trackerEditorId = null }) { Text("Готово") } }
            )
        }
    }

    trackerTextEditor?.let { editTarget ->
        val index = trackerSettings.indexOfFirst { it.id == editTarget.trackerId }
        AlertDialog(
            onDismissRequest = { trackerTextEditor = null },
            title = {
                Text(when (editTarget.field) {
                    TrackerTextField.HOST -> "Адрес трекера"
                    TrackerTextField.USERNAME -> "Логин • " + editTarget.trackerId
                    TrackerTextField.PASSWORD -> "Пароль • " + editTarget.trackerId
                })
            },
            text = {
                OutlinedTextField(
                    value = trackerTextDraft,
                    onValueChange = { trackerTextDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(when (editTarget.field) {
                        TrackerTextField.HOST -> "https://example.org"
                        TrackerTextField.USERNAME -> "Логин"
                        TrackerTextField.PASSWORD -> "Пароль"
                    }) },
                    visualTransformation = if (editTarget.field == TrackerTextField.PASSWORD) {
                        PasswordVisualTransformation()
                    } else androidx.compose.ui.text.input.VisualTransformation.None
                )
            },
            confirmButton = {
                Button(enabled = index >= 0 && !trackerSaving, onClick = {
                    if (index >= 0) {
                        val old = trackerSettings[index]
                        val updated = when (editTarget.field) {
                            TrackerTextField.HOST -> old.copy(host = trackerTextDraft.trim())
                            TrackerTextField.USERNAME -> old.copy(username = trackerTextDraft)
                            TrackerTextField.PASSWORD -> old.copy(password = trackerTextDraft)
                        }
                        trackerSettings = trackerSettings.toMutableList().also { it[index] = updated }
                    }
                    trackerTextEditor = null
                }) { Text("Применить") }
            },
            dismissButton = { TextButton(onClick = { trackerTextEditor = null }) { Text("Отмена") } }
        )
    }

    if (professionalSettingsVisible) {
        LampacProfessionalSettingsDialog(
            serverRunning = runtime.phase == LampacRuntimePhase.RUNNING,
            onDismiss = {
                professionalSettingsVisible = false
                settingsVisible = true
            }
        )
    }

    if (updatesVisible) {
        val latestLampa = updateCheck?.lampa
        val latestLampac = updateCheck?.lampac
        AlertDialog(
            onDismissRequest = { if (!updateChecking && !lampaUpdating) updatesVisible = false },
            title = { Text("Центр обновлений", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("Lampa и Lampac обновляются независимо от APK приложения.")
                    Button(
                        enabled = !updateChecking && !lampaUpdating && !busy,
                        onClick = {
                            coroutineScope.launch {
                                updateChecking = true
                                updateError = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { LampaUpdateManager(context).checkUpdates() }
                                }
                                result.onSuccess { updateCheck = it }
                                    .onFailure { updateError = it.message ?: "Не удалось проверить обновления" }
                                updateChecking = false
                            }
                        }
                    ) {
                        Text(if (updateChecking) "Проверяем…" else "Проверить обновления")
                    }
                    if (updateChecking) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (updateError != null) {
                        Text(
                            updateError.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (runtime.phase == LampacRuntimePhase.INSTALLING ||
                        runtime.phase == LampacRuntimePhase.STOPPING ||
                        runtime.phase == LampacRuntimePhase.STARTING
                    ) {
                        Text(runtime.message)
                        if (runtime.progress != null) {
                            LinearProgressIndicator(
                                progress = { runtime.progress!!.coerceIn(0, 100) / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    updateCheck?.let { checked ->
                        Text("LAMPA", fontWeight = FontWeight.Bold)
                        Text("Установлена сборка: ${checked.localLampaBuild.take(7)}")
                        if (checked.lampaError != null) {
                            Text("Проверка Lampa: ${checked.lampaError}", color = MaterialTheme.colorScheme.error)
                        } else if (latestLampa == null) {
                            Text("Новых веб-обновлений нет.")
                        } else {
                            Text("Доступна сборка: ${latestLampa.displayVersion} • Lampa ${latestLampa.versionName}")
                            Text("Исходники: ${latestLampa.sourceCommit.take(7)}")
                            Button(
                                enabled = !lampaUpdating && !updateChecking && !busy,
                                onClick = {
                                    coroutineScope.launch {
                                        lampaUpdating = true
                                        lampaUpdateProgress = 0
                                        updateError = null
                                        val result = runCatching {
                                            LampaUpdateManager(context).updateLampa(latestLampa) { percent, message ->
                                                lampaUpdateProgress = percent
                                                LampacRuntimeState.appendLog(message)
                                            }
                                        }
                                        result.onSuccess {
                                            webAssetRevision += 1
                                            val refreshed = withContext(Dispatchers.IO) {
                                                runCatching { LampaUpdateManager(context).checkUpdates() }
                                            }
                                            refreshed.onSuccess { updateCheck = it }
                                            updateError = "Lampa обновлена. Интерфейс перезагружен."
                                        }.onFailure {
                                            updateError = it.message ?: "Не удалось обновить Lampa"
                                        }
                                        lampaUpdating = false
                                    }
                                }
                            ) {
                                Text(if (lampaUpdating) "Обновление…" else "Обновить Lampa")
                            }
                            if (lampaUpdating) {
                                LinearProgressIndicator(
                                    progress = { (lampaUpdateProgress ?: 0).coerceIn(0, 100) / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text("${lampaUpdateProgress ?: 0}%")
                            }
                        }

                        Text("LAMPAC NEXTGEN", fontWeight = FontWeight.Bold)
                        Text("Установлена версия: ${checked.localLampacVersion ?: "не обнаружена"}")
                        if (checked.lampacError != null) {
                            Text("Проверка Lampac: ${checked.lampacError}", color = MaterialTheme.colorScheme.error)
                        } else if (latestLampac == null) {
                            Text("Новой стабильной версии Lampac не найдено.")
                        } else {
                            Text("Доступна версия: ${latestLampac.version}")
                            Text("Архив будет проверен по SHA-256 перед установкой.")
                            Button(
                                enabled = !updateChecking && !busy && !lampaUpdating,
                                onClick = {
                                    LampacRuntimeService.updateLampac(
                                        context = context,
                                        version = latestLampac.version,
                                        url = latestLampac.assetUrl,
                                        sha256 = latestLampac.sha256,
                                        sizeBytes = latestLampac.sizeBytes
                                    )
                                }
                            ) { Text("Обновить Lampac") }
                        }
                    } ?: Text("Нажмите «Проверить обновления», чтобы получить актуальные версии.")
                    Text(
                        "Обновление самого Android-приложения по-прежнему устанавливается отдельным APK.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !updateChecking && !lampaUpdating && !busy,
                    onClick = { updatesVisible = false }
                ) { Text("Закрыть") }
            }
        )
    }

}
