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
import kotlinx.coroutines.withContext


private enum class TrackerTextField {
    HOST,
    USERNAME,
    PASSWORD
}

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
    val busy = checkingInstallation || runtime.phase == LampacRuntimePhase.INSTALLING ||
        runtime.phase == LampacRuntimePhase.STARTING ||
        runtime.phase == LampacRuntimePhase.STOPPING
    // Read the delegated StateFlow snapshot once; this also keeps nullable progress
    // smart-casts stable inside Compose's deferred progress lambda.
    val progress = runtime.progress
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Выберите трекер и откройте его отдельную карточку. Логин, пароль и адрес редактируются только после нажатия «Изменить» — клавиатура телевизора не будет появляться при обычной навигации по списку.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (trackerLoading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Читаем сохранённые настройки…")
                    }
                    trackerSettings.forEachIndexed { index, tracker ->
                        val (title, hint) = when (tracker.id) {
                            "Rutor" -> "Rutor" to "Обычно доступен без регистрации."
                            "Megapeer" -> "Megapeer" to "Настройки доступа и маршрутизации Megapeer."
                            "TorrentBy" -> "Torrent.by" to "Обычно доступен без регистрации."
                            "Rutracker" -> "RuTracker" to "Закрытый трекер. Нужны логин и пароль."
                            "Toloka" -> "Толока" to "Закрытый трекер. Нужны логин и пароль."
                            "Animelayer" -> "AnimeLayer" to "Нужна учётная запись AnimeLayer."
                            "Selezen" -> "Selezen" to "Нужна учётная запись Selezen."
                            "Lostfilm" -> "LostFilm" to "Доступ к поиску и загрузке раздач через аккаунт."
                            "Kinozal" -> "Кинозал.ТВ" to "Можно пользоваться без аккаунта; авторизация расширяет доступ."
                            "NNMClub" -> "NNMClub" to "Можно искать открытые раздачи; аккаунт нужен для закрытых."
                            "Bitru" -> "Bitru" to "Обычно доступен без регистрации."
                            "BigFanGroup" -> "BigFanGroup" to "Настройки доступа к индексатору BigFanGroup."
                            "Anilibria" -> "AniLibria" to "Параметры доступа к Anime-трекеру."
                            "Anifilm" -> "AniFilm" to "Параметры доступа к Anime-трекеру."
                            else -> tracker.id to "Настройки авторизации трекера."
                        }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(title, fontWeight = FontWeight.Bold)
                                    Text(
                                        hint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    val loginState = if (tracker.username.isBlank()) "логин не задан" else "логин задан"
                                    val passwordState = if (tracker.password.isBlank()) "пароль не задан" else "пароль сохранён"
                                    Text(
                                        "$loginState • $passwordState",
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
                    trackerError?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error)
                    }
                    if (trackerSaving) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Сохраняем настройки трекеров…")
                    }
                    Text(
                        "Прокси, адрес, логин и пароль задаются отдельно для каждого трекера. После сохранения работающий Lampac будет перезапущен.",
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
                                    runCatching {
                                        LampacRuntimeInstaller(context).saveTrackerSettings(valuesToSave)
                                    }
                                }
                                trackerSaving = false
                                result.onSuccess {
                                    trackersVisible = false
                                    trackerEditorId = null
                                    trackerTextEditor = null
                                    settingsVisible = true
                                    if (restartAfterSave) LampacRuntimeService.restart(context)
                                }.onFailure { error ->
                                    trackerError = error.message ?: "Не удалось сохранить настройки трекеров"
                                }
                            }
                        }
                    ) {
                        Text(
                            when {
                                trackerSaving -> "Сохранение…"
                                runtime.phase == LampacRuntimePhase.RUNNING -> "Сохранить и перезапустить"
                                else -> "Сохранить"
                            }
                        )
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
                onDismissRequest = {
                    if (!trackerSaving && trackerTextEditor == null) trackerEditorId = null
                },
                title = { Text("Трекер • $editorId", fontWeight = FontWeight.Bold) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 560.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Адрес сайта", fontWeight = FontWeight.Medium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                tracker.host.ifBlank { "Адрес по умолчанию" },
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall
                            )
                            TextButton(
                                enabled = !trackerSaving,
                                onClick = {
                                    trackerTextDraft = tracker.host
                                    trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.HOST)
                                }
                            ) { Text(if (tracker.host.isBlank()) "Задать" else "Изменить") }
                        }
                        Text("Авторизация", fontWeight = FontWeight.Medium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                tracker.username.ifBlank { "Логин не задан" },
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall
                            )
                            TextButton(
                                enabled = !trackerSaving,
                                onClick = {
                                    trackerTextDraft = tracker.username
                                    trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.USERNAME)
                                }
                            ) { Text(if (tracker.username.isBlank()) "Задать логин" else "Изменить") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (tracker.password.isBlank()) "Пароль не задан" else "Пароль сохранён ••••••••",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall
                            )
                            TextButton(
                                enabled = !trackerSaving,
                                onClick = {
                                    trackerTextDraft = tracker.password
                                    trackerTextEditor = TrackerTextEdit(editorId, TrackerTextField.PASSWORD)
                                }
                            ) { Text(if (tracker.password.isBlank()) "Задать пароль" else "Изменить") }
                        }
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Прокси для поиска и API", modifier = Modifier.weight(1f))
                            Switch(
                                checked = tracker.useProxy,
                                enabled = !trackerSaving,
                                onCheckedChange = { enabled ->
                                    trackerSettings = trackerSettings.toMutableList().also {
                                        it[index] = tracker.copy(useProxy = enabled)
                                    }
                                }
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Прокси для потоков", modifier = Modifier.weight(1f))
                            Switch(
                                checked = tracker.useProxyStream,
                                enabled = !trackerSaving,
                                onCheckedChange = { enabled ->
                                    trackerSettings = trackerSettings.toMutableList().also {
                                        it[index] = tracker.copy(useProxyStream = enabled)
                                    }
                                }
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Профиль прокси", fontWeight = FontWeight.Medium)
                            Text(
                                tracker.globalNameProxy.ifBlank { "Общий прокси Lampac" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    enabled = !trackerSaving,
                                    onClick = {
                                        expandedTrackerProxyId =
                                            if (expandedTrackerProxyId == tracker.id) null else tracker.id
                                    }
                                ) { Text("Выбрать профиль") }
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
                                Text(
                                    "Именованных профилей нет. Добавьте их в «Профессиональное управление → Прокси».",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { trackerEditorId = null }) { Text("Готово") }
                }
            )
        }
    }

    trackerTextEditor?.let { editTarget ->
        val index = trackerSettings.indexOfFirst { it.id == editTarget.trackerId }
        AlertDialog(
            onDismissRequest = { trackerTextEditor = null },
            title = {
                Text(
                    when (editTarget.field) {
                        TrackerTextField.HOST -> "Адрес трекера"
                        TrackerTextField.USERNAME -> "Логин • ${editTarget.trackerId}"
                        TrackerTextField.PASSWORD -> "Пароль • ${editTarget.trackerId}"
                    }
                )
            },
            text = {
                OutlinedTextField(
                    value = trackerTextDraft,
                    onValueChange = { trackerTextDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = {
                        Text(
                            when (editTarget.field) {
                                TrackerTextField.HOST -> "https://example.org"
                                TrackerTextField.USERNAME -> "Логин"
                                TrackerTextField.PASSWORD -> "Пароль"
                            }
                        )
                    },
                    visualTransformation = if (editTarget.field == TrackerTextField.PASSWORD) {
                        PasswordVisualTransformation()
                    } else androidx.compose.ui.text.input.VisualTransformation.None
                )
            },
            confirmButton = {
                Button(
                    enabled = index >= 0 && !trackerSaving,
                    onClick = {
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
                    }
                ) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { trackerTextEditor = null }) { Text("Отмена") }
            }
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
