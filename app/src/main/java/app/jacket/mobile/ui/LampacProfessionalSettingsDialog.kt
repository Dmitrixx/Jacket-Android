package app.jacket.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.jacket.mobile.lampac.LampacConfigBackup
import app.jacket.mobile.lampac.LampacConfigConflictException
import app.jacket.mobile.lampac.LampacConfigSnapshot
import app.jacket.mobile.lampac.LampacDiagnosticResult
import app.jacket.mobile.lampac.LampacDiagnostics
import app.jacket.mobile.lampac.LampacGStreamerConfig
import app.jacket.mobile.lampac.LampacGStreamerSettings
import app.jacket.mobile.lampac.LampacRuntimeInstaller
import app.jacket.mobile.lampac.LampacRuntimeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.text.DateFormat
import java.util.Date

@Composable
fun LampacProfessionalSettingsDialog(
    serverRunning: Boolean,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val tabsFocusRequester = remember { FocusRequester() }
    val categoryFocusRequester = remember { FocusRequester() }
    val diagnosticsScrollFocusRequester = remember { FocusRequester() }
    val diagnosticsScrollState = rememberScrollState()

    var snapshot by remember { mutableStateOf<LampacConfigSnapshot?>(null) }
    var editedConfig by remember { mutableStateOf("") }
    var backups by remember { mutableStateOf(emptyList<LampacConfigBackup>()) }
    var selectedTab by remember { mutableStateOf("config") }
    var selectedCategory by remember { mutableStateOf("Все") }
    var search by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var restoreTarget by remember { mutableStateOf<LampacConfigBackup?>(null) }
    var deleteTarget by remember { mutableStateOf<LampacConfigBackup?>(null) }
    var diagnosticResults by remember { mutableStateOf(emptyList<LampacDiagnosticResult>()) }
    var diagnosticsLoading by remember { mutableStateOf(false) }
    var diagnosticsError by remember { mutableStateOf<String?>(null) }
    var proxyProfilesVisible by remember { mutableStateOf(false) }
    var gstreamerSettingsVisible by remember { mutableStateOf(false) }
    var searchEditorVisible by remember { mutableStateOf(false) }

    fun loadConfig() {
        scope.launch {
            loading = true
            error = null
            val result = withContext(Dispatchers.IO) {
                runCatching { LampacRuntimeInstaller(context).readProfessionalConfig() }
            }
            result.onSuccess {
                snapshot = it
                editedConfig = it.content
                notice = null
            }.onFailure {
                error = it.message ?: "Не удалось прочитать конфигурацию Lampac"
            }
            loading = false
        }
    }

    fun runDiagnostics() {
        scope.launch {
            diagnosticsLoading = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val configuredPort = runCatching {
                        val config = LampacRuntimeInstaller(context).readProfessionalConfig()
                        JSONObject(config.content)
                            .optJSONObject("TorrServer")
                            ?.optInt("tsport", 9085)
                            ?: 9085
                    }.getOrDefault(9085)
                    LampacDiagnostics.runChecks(configuredPort.coerceIn(1, 65_535))
                }
            }
            result.onSuccess {
                diagnosticResults = it
                diagnosticsError = null
            }.onFailure {
                diagnosticsError = it.message ?: "Не удалось выполнить проверку Lampac"
            }
            diagnosticsLoading = false
        }
    }

    fun loadBackups() {
        scope.launch {
            loading = true
            error = null
            val result = withContext(Dispatchers.IO) {
                runCatching { LampacRuntimeInstaller(context).listConfigBackups() }
            }
            result.onSuccess { backups = it }
                .onFailure { error = it.message ?: "Не удалось получить резервные копии" }
            loading = false
        }
    }

    LaunchedEffect(Unit) {
        loadConfig()
        // Compose dialogs do not always receive initial D-pad focus on Android TV.
        tabsFocusRequester.requestFocus()
    }
    LaunchedEffect(selectedTab) {
        when (selectedTab) {
            "config" -> if (!loading) categoryFocusRequester.requestFocus()
            "backups" -> loadBackups()
            "diagnostics" -> {
                runDiagnostics()
                diagnosticsScrollFocusRequester.requestFocus()
            }
        }
    }
    LaunchedEffect(selectedTab, loading) {
        // On Android TV move focus into the actual category selector after the
        // configuration has loaded; the row is otherwise easy to skip with D-pad.
        if (selectedTab == "config" && !loading) {
            categoryFocusRequester.requestFocus()
        }
    }

    val root = remember(editedConfig) {
        runCatching { JSONObject(editedConfig) }.getOrNull()
    }
    val original = snapshot
    val dirty = original != null && editedConfig != original.content
    val restartRequired = remember(editedConfig, original?.sha256) {
        original != null && lampacConfigNeedsRestart(original.content, editedConfig)
    }
    val categories = listOf(
        "Все", "Провайдеры", "Прокси", "Торренты",
        "Видео", "Безопасность", "Производительность", "Система"
    )
    val allConfigKeys = root?.keys()?.asSequence()?.toList()?.sorted().orEmpty()
    fun matchesSearch(key: String): Boolean =
        search.isBlank() || lampacConfigContains(root?.opt(key), search) ||
            key.contains(search, ignoreCase = true)
    val matchingKeys = allConfigKeys.filter { key ->
        (selectedCategory == "Все" || lampacConfigCategory(key) == selectedCategory) &&
            matchesSearch(key)
    }
    val categoryCounts = categories.associateWith { category ->
        allConfigKeys.count { key ->
            (category == "Все" || lampacConfigCategory(key) == category) && matchesSearch(key)
        }
    }

    Dialog(
        onDismissRequest = { if (!saving && !loading) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.94f)
                .padding(horizontal = 20.dp, vertical = 12.dp),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Профессиональное управление Lampac", fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleLarge)
                        Text(
                            "Управление сервером с пульта • настройки • резервные копии • диагностика",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        enabled = !saving && !loading,
                        onClick = onDismiss
                    ) { Text("Закрыть") }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusGroup()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        modifier = Modifier.focusRequester(tabsFocusRequester).heightIn(min = 52.dp),
                        onClick = {
                            if (selectedTab != "config" || snapshot == null || error != null) loadConfig()
                            selectedTab = "config"
                        }
                    ) {
                        Text(
                            if (selectedTab == "config") "● НАСТРОЙКИ" else "НАСТРОЙКИ",
                            maxLines = 1,
                            softWrap = false,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    OutlinedButton(
                        modifier = Modifier.heightIn(min = 52.dp),
                        onClick = { selectedTab = "backups" }
                    ) {
                        Text(
                            if (selectedTab == "backups") "● РЕЗЕРВНЫЕ КОПИИ" else "РЕЗЕРВНЫЕ КОПИИ",
                            maxLines = 1,
                            softWrap = false,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    OutlinedButton(
                        modifier = Modifier.heightIn(min = 52.dp),
                        onClick = { selectedTab = "diagnostics" }
                    ) {
                        Text(
                            if (selectedTab == "diagnostics") "● ДИАГНОСТИКА" else "ДИАГНОСТИКА",
                            maxLines = 1,
                            softWrap = false,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (selectedTab == "config" && original != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                clipboard.setText(AnnotatedString(editedConfig))
                                notice = "Текущий init.conf скопирован в буфер обмена."
                            }
                        ) { Text("Копировать конфигурацию", maxLines = 1, softWrap = false) }
                    }
                }
                HorizontalDivider()

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (loading) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Читаем данные Lampac…")
                    } else if (selectedTab == "config") {
                        Text(
                            "Изменения сохраняются в приватный init.conf. Неизвестные параметры и настройки сторонних модулей сохраняются. Перед каждой записью создаётся резервная копия.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                modifier = Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(1.dp)
                                    ) {
                                        Text("Фильтр параметров", fontWeight = FontWeight.Medium)
                                        Text(
                                            search.ifBlank { "Не задан" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                    TextButton(
                                        enabled = !saving,
                                        onClick = { searchEditorVisible = true }
                                    ) { Text(if (search.isBlank()) "Поиск" else "Изменить") }
                                    if (search.isNotBlank()) {
                                        TextButton(
                                            enabled = !saving,
                                            onClick = { search = "" }
                                        ) { Text("Сброс") }
                                    }
                                }
                            }
                            TextButton(
                                onClick = {
                                    selectedCategory = "Все"
                                    search = ""
                                    loadConfig()
                                },
                                enabled = !saving
                            ) { Text("Обновить") }
                        }
    
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .heightIn(min = 260.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .width(if (LocalConfiguration.current.screenWidthDp < 600) 156.dp else 224.dp)
                                    .fillMaxHeight()
                                    .verticalScroll(rememberScrollState())
                                    .focusGroup(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                categories.forEachIndexed { index, category ->
                                    val focusModifier = if (index == 0) {
                                        Modifier.focusRequester(categoryFocusRequester)
                                    } else Modifier
                                    OutlinedButton(
                                        modifier = focusModifier
                                            .fillMaxWidth()
                                            .heightIn(min = 64.dp)
                                            .onFocusChanged { state ->
                                                if (state.isFocused && selectedCategory != category) {
                                                    selectedCategory = category
                                                }
                                            },
                                        enabled = !saving,
                                        onClick = { selectedCategory = category }
                                    ) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(1.dp)
                                        ) {
                                            Text(
                                                if (selectedCategory == category) "● $category" else category,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = if (selectedCategory == category) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                            Text(
                                                "${categoryCounts[category] ?: 0} разделов",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .verticalScroll(rememberScrollState())
                                    .focusGroup(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    lampacCategoryDisplayName(selectedCategory),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    lampacCategoryDescription(selectedCategory),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.38f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(
                                        "Пульт: ↑/↓ — выбрать раздел слева • OK — открыть или изменить • ←/→ — перейти между списком и настройками",
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Text(
                                    "Найдено настроек: ${matchingKeys.size}. Изменения пока не записаны на сервер — нажмите «Сохранить» внизу.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                if (selectedCategory == "Прокси" && root != null) {
                                    Button(
                                        enabled = !saving,
                                        onClick = { proxyProfilesVisible = true }
                                    ) {
                                        Text("Управление профилями прокси")
                                    }
                                }

                                if (selectedCategory == "Видео" && root != null) {
                                    Button(
                                        enabled = !saving,
                                        onClick = { gstreamerSettingsVisible = true }
                                    ) {
                                        Text("Настройки видеоплеера и GStreamer")
                                    }
                                    Text(
                                        "Профили меняют обработку HLS/fMP4. Перекодирование требует ресурсов; для большинства файлов оставляйте режим Copy.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }

                                if (root == null) {
                                    Text(
                                        "Конфигурация повреждена или содержит некорректный JSON.",
                                        color = MaterialTheme.colorScheme.error
                                    )
                                } else if (matchingKeys.isEmpty()) {
                                    Text("По этому фильтру параметры не найдены.")
                                } else {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        matchingKeys.forEach { key ->
                                            val value = root.opt(key)
                                            val displayName = lampacConfigDisplayName(key)
                                            when (value) {
                                                is JSONObject -> JsonObjectSetting(
                                                    title = displayName,
                                                    value = value,
                                                    path = listOf(key),
                                                    depth = 0,
                                                    initiallyExpanded = search.isNotBlank(),
                                                    onChange = { path, newValue ->
                                                        editedConfig = updateLampacJsonValue(editedConfig, path, newValue)
                                                    }
                                                )
                                                is JSONArray -> JsonArraySetting(
                                                    title = displayName,
                                                    value = value,
                                                    path = listOf(key),
                                                    onChange = { path, newValue ->
                                                        editedConfig = updateLampacJsonValue(editedConfig, path, newValue)
                                                    }
                                                )
                                                else -> JsonScalarSetting(
                                                    title = displayName,
                                                    value = value,
                                                    path = listOf(key),
                                                    depth = 0,
                                                    onChange = { path, newValue ->
                                                        editedConfig = updateLampacJsonValue(editedConfig, path, newValue)
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (restartRequired) {
                            Text(
                                "В изменённых параметрах есть настройки запуска. Для полного применения потребуется перезапуск Lampac.",
                                color = MaterialTheme.colorScheme.tertiary,
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            Text(
                                "Обычные параметры init.conf Lampac перечитывает автоматически. Не все изменения требуют перезапуска.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        notice?.let {
                            Text(it, color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall)
                        }
                        error?.let {
                            Text(it, color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
    
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                enabled = dirty && !saving && root != null && snapshot != null,
                                onClick = {
                                    val contentToSave = root?.toString(2) ?: editedConfig
                                    val expectedRevision = snapshot?.sha256 ?: return@Button
                                    scope.launch {
                                        saving = true
                                        error = null
                                        notice = null
                                        val result = withContext(Dispatchers.IO) {
                                            runCatching {
                                                LampacRuntimeInstaller(context)
                                                    .saveProfessionalConfig(contentToSave, expectedRevision)
                                            }
                                        }
                                        result.onSuccess { saved ->
                                            snapshot = saved
                                            editedConfig = saved.content
                                            notice = if (restartRequired && serverRunning) {
                                                "Сохранено. Для применения этих параметров перезапустите Lampac."
                                            } else {
                                                "Конфигурация сохранена. Lampac перечитает файл автоматически."
                                            }
                                        }.onFailure {
                                            error = when (it) {
                                                is LampacConfigConflictException ->
                                                    "Конфигурация изменилась в другом окне. Нажмите «Обновить», чтобы загрузить актуальные значения."
                                                else -> it.message ?: "Не удалось сохранить конфигурацию"
                                            }
                                        }
                                        saving = false
                                    }
                                }
                            ) {
                                Text(if (saving) "Сохранение…" else "Сохранить")
                            }
                            if (serverRunning) {
                                Button(
                                    enabled = dirty && !saving && root != null && snapshot != null,
                                    onClick = {
                                        val contentToSave = root?.toString(2) ?: editedConfig
                                        val expectedRevision = snapshot?.sha256 ?: return@Button
                                        scope.launch {
                                            saving = true
                                            error = null
                                            val result = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    LampacRuntimeInstaller(context)
                                                        .saveProfessionalConfig(contentToSave, expectedRevision)
                                                }
                                            }
                                            result.onSuccess { saved ->
                                                snapshot = saved
                                                editedConfig = saved.content
                                                if (restartRequired) {
                                                    LampacRuntimeService.restart(context)
                                                    notice = "Конфигурация сохранена. Перезапуск Lampac запрошен."
                                                } else {
                                                    notice = "Конфигурация сохранена. Перезапуск не требуется."
                                                }
                                            }.onFailure {
                                                error = when (it) {
                                                    is LampacConfigConflictException ->
                                                        "Конфигурация изменилась в другом окне. Сначала обновите данные."
                                                    else -> it.message ?: "Не удалось сохранить конфигурацию"
                                                }
                                            }
                                            saving = false
                                        }
                                    }
                                ) { Text("Сохранить и перезапустить") }
                            }
                            TextButton(
                                enabled = !saving && dirty,
                                onClick = {
                                    editedConfig = snapshot?.content.orEmpty()
                                    error = null
                                    notice = "Несохранённые изменения отменены."
                                }
                            ) { Text("Отменить изменения") }
                        }
                    } else if (selectedTab == "backups") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Сохраняются последние 20 копий init.conf в закрытом каталоге приложения.",
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = { loadBackups() }, enabled = !saving) {
                                Text("Обновить список")
                            }
                        }
                        if (backups.isEmpty()) {
                            Text("Резервных копий пока нет. Первая появится после изменения конфигурации.")
                        } else {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                backups.forEach { backup ->
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                DateFormat.getDateTimeInstance().format(Date(backup.createdAtMillis)),
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                backup.fileName + " • " + formatLampacBytes(backup.sizeBytes),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            Text(
                                                "SHA-256: " + backup.sha256.take(16) + "…",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(
                                                    enabled = !saving,
                                                    onClick = { restoreTarget = backup }
                                                ) { Text("Восстановить") }
                                                TextButton(
                                                    enabled = !saving,
                                                    onClick = { deleteTarget = backup }
                                                ) { Text("Удалить копию") }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        error?.let {
                            Text(it, color = MaterialTheme.colorScheme.error)
                        }
                        notice?.let {
                            Text(it, color = MaterialTheme.colorScheme.primary)
                        }
                    } else {
                        Text(
                            "Проверяются реальные локальные HTTP-маршруты Lampac. Ответы модулей не выводятся на экран, чтобы не раскрывать токены и другие данные.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                if (diagnosticsLoading) "Проверяем сервер и модули…" else "Последняя проверка: ${diagnosticResults.size} маршрутов",
                                modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.Medium
                            )
                            Button(
                                enabled = !diagnosticsLoading && !saving,
                                onClick = { runDiagnostics() }
                            ) { Text(if (diagnosticResults.isEmpty()) "Проверить" else "Повторить") }
                        }
                        if (diagnosticsLoading) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .focusRequester(diagnosticsScrollFocusRequester)
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) {
                                        false
                                    } else {
                                        when (event.key) {
                                            Key.DirectionDown -> {
                                                if (diagnosticsScrollState.value >= diagnosticsScrollState.maxValue) {
                                                    false
                                                } else {
                                                    scope.launch {
                                                        diagnosticsScrollState.animateScrollTo(
                                                            (diagnosticsScrollState.value + 420)
                                                                .coerceAtMost(diagnosticsScrollState.maxValue)
                                                        )
                                                    }
                                                    true
                                                }
                                            }
                                            Key.DirectionUp -> {
                                                if (diagnosticsScrollState.value <= 0) {
                                                    false
                                                } else {
                                                    scope.launch {
                                                        diagnosticsScrollState.animateScrollTo(
                                                            (diagnosticsScrollState.value - 420)
                                                                .coerceAtLeast(0)
                                                        )
                                                    }
                                                    true
                                                }
                                            }
                                            else -> false
                                        }
                                    }
                                }
                                .focusable()
                                .verticalScroll(diagnosticsScrollState),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            diagnosticResults.forEach { check ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(check.title, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                check.path,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                check.details,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (check.available) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.error
                                            )
                                        }
                                        Column(horizontalAlignment = Alignment.End) {
                                            Text(
                                                check.httpCode?.let { "HTTP $it" } ?: "Нет связи",
                                                fontWeight = FontWeight.Bold
                                            )
                                            Text(
                                                if (check.httpCode == null) "—" else "${check.elapsedMillis} мс",
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        diagnosticsError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
    
    
                }

                if (saving) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (searchEditorVisible) {
        var searchDraft by remember(search, searchEditorVisible) { mutableStateOf(search) }
        AlertDialog(
            onDismissRequest = { searchEditorVisible = false },
            title = { Text("Поиск параметра Lampac") },
            text = {
                OutlinedTextField(
                    value = searchDraft,
                    onValueChange = { searchDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Название, ключ или значение") }
                )
            },
            confirmButton = {
                Button(onClick = {
                    search = searchDraft.trim()
                    searchEditorVisible = false
                }) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { searchEditorVisible = false }) { Text("Отмена") }
            }
        )
    }

    if (proxyProfilesVisible) {
        GlobalProxyProfilesDialog(
            initialProfiles = root?.optJSONArray("globalproxy")?.toString(2) ?: "[]",
            onDismiss = { proxyProfilesVisible = false },
            onApply = { serialized ->
                runCatching { JSONArray(serialized) }
                    .onSuccess { profiles ->
                        val updatedRoot = JSONObject(editedConfig)
                        updatedRoot.put("globalproxy", profiles)
                        editedConfig = updatedRoot.toString(2)
                        proxyProfilesVisible = false
                        notice = "Профили прокси обновлены. Нажмите «Сохранить», чтобы записать их в Lampac."
                    }
                    .onFailure { error = it.message ?: "Некорректный список прокси" }
            }
        )
    }

    if (gstreamerSettingsVisible) {
        GStreamerSettingsDialog(
            initialConfig = editedConfig,
            onDismiss = { gstreamerSettingsVisible = false },
            onApply = { settings ->
                runCatching {
                    LampacGStreamerConfig.update(editedConfig, settings)
                }.fold(
                    onSuccess = { updated ->
                        editedConfig = updated
                        notice = "Параметры GStreamer обновлены. Нажмите «Сохранить и перезапустить» для применения."
                        gstreamerSettingsVisible = false
                        null
                    },
                    onFailure = { it.message ?: "Не удалось проверить параметры GStreamer" }
                )
            }
        )
    }

    restoreTarget?.let { backup ->
        AlertDialog(
            onDismissRequest = { if (!saving) restoreTarget = null },
            title = { Text("Восстановить конфигурацию?") },
            text = {
                Text(
                    "Текущий init.conf тоже будет сохранён в резервную копию. " +
                        "После восстановления работающий Lampac будет перезапущен, " +
                        "чтобы применить весь набор параметров."
                )
            },
            confirmButton = {
                Button(
                    enabled = !saving,
                    onClick = {
                        val expected = snapshot?.sha256
                        if (expected == null) {
                            restoreTarget = null
                        } else {
                            scope.launch {
                                saving = true
                                error = null
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        LampacRuntimeInstaller(context)
                                            .restoreConfigBackup(backup.fileName, expected)
                                    }
                                }
                                result.onSuccess {
                                    snapshot = it
                                    editedConfig = it.content
                                    restoreTarget = null
                                    loadBackups()
                                    if (serverRunning) LampacRuntimeService.restart(context)
                                    notice = "Конфигурация восстановлена."
                                }.onFailure {
                                    error = it.message ?: "Не удалось восстановить резервную копию"
                                }
                                saving = false
                            }
                        }
                    }
                ) { Text("Восстановить") }
            },
            dismissButton = {
                TextButton(onClick = { restoreTarget = null }, enabled = !saving) {
                    Text("Отмена")
                }
            }
        )
    }

    deleteTarget?.let { backup ->
        AlertDialog(
            onDismissRequest = { if (!saving) deleteTarget = null },
            title = { Text("Удалить резервную копию?") },
            text = { Text(backup.fileName) },
            confirmButton = {
                Button(
                    enabled = !saving,
                    onClick = {
                        scope.launch {
                            saving = true
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    LampacRuntimeInstaller(context).deleteConfigBackup(backup.fileName)
                                }
                            }
                            result.onSuccess {
                                backups = backups.filterNot { item -> item.fileName == backup.fileName }
                                notice = "Резервная копия удалена."
                                deleteTarget = null
                            }.onFailure {
                                error = it.message ?: "Не удалось удалить резервную копию"
                            }
                            saving = false
                        }
                    }
                ) { Text("Удалить") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }, enabled = !saving) {
                    Text("Отмена")
                }
            }
        )
    }
}

@Composable
private fun JsonObjectSetting(
    title: String,
    value: JSONObject,
    path: List<String>,
    depth: Int,
    initiallyExpanded: Boolean,
    onChange: (List<String>, Any) -> Unit
) {
    var expanded by remember(path.joinToString("."), initiallyExpanded) {
        mutableStateOf(initiallyExpanded)
    }
    var focused by remember(path.joinToString(".")) { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = if (depth == 0) MaterialTheme.colorScheme.surfaceVariant
            else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp)
    ) {
        Column(modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 7.dp, bottom = 7.dp)) {
            OutlinedButton(
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused },
                onClick = { expanded = !expanded }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(if (expanded) "▾" else "▸")
                    Spacer(Modifier.width(8.dp))
                    Text(
                        title,
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                        color = if (focused) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        value.length().toString() + " параметров",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (expanded) {
                val keys = value.keys().asSequence().toList().sorted()
                keys.forEach { key ->
                    val child = value.opt(key)
                    val childPath = path + key
                    when (child) {
                        is JSONObject -> JsonObjectSetting(
                            title = key,
                            value = child,
                            path = childPath,
                            depth = depth + 1,
                            initiallyExpanded = false,
                            onChange = onChange
                        )
                        is JSONArray -> JsonArraySetting(
                            title = key,
                            value = child,
                            path = childPath,
                            onChange = onChange
                        )
                        else -> JsonScalarSetting(
                            title = key,
                            value = child,
                            path = childPath,
                            depth = depth + 1,
                            onChange = onChange
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun JsonScalarSetting(
    title: String,
    value: Any?,
    path: List<String>,
    depth: Int,
    onChange: (List<String>, Any) -> Unit
) {
    val current = value?.takeUnless { it == JSONObject.NULL }
    val secret = path.any { segment ->
        val normalized = segment.lowercase()
        listOf("password", "passwd", "token", "secret", "cookie", "api_key", "apikey").any {
            normalized.contains(it)
        }
    }
    val integer = current is Int || current is Long
    var editorVisible by remember(path.joinToString("."), current) { mutableStateOf(false) }
    var draft by remember(path.joinToString("."), current) {
        mutableStateOf(current?.toString().orEmpty())
    }
    var revealSecret by remember(path.joinToString(".")) { mutableStateOf(false) }
    var validationError by remember(path.joinToString(".")) { mutableStateOf<String?>(null) }

    if (current is Boolean) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(start = (depth * 10).dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            Switch(checked = current, onCheckedChange = { onChange(path, it) })
        }
    } else {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = (depth * 10).dp, top = 3.dp, bottom = 3.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f),
            shape = RoundedCornerShape(8.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(title, fontWeight = FontWeight.Medium)
                    Text(
                        when {
                            current == null -> "Не задано"
                            secret -> "••••••••"
                            else -> current.toString().ifBlank { "Пустое значение" }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2
                    )
                }
                OutlinedButton(
                    modifier = Modifier.heightIn(min = 48.dp),
                    onClick = {
                        draft = current?.toString().orEmpty()
                        validationError = null
                        revealSecret = false
                        editorVisible = true
                    }
                ) {
                    Text(if (current == null) "Задать" else "Изменить")
                }
            }
        }

        if (editorVisible) {
            AlertDialog(
                onDismissRequest = { editorVisible = false },
                title = { Text(title) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = {
                                draft = it
                                validationError = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(title) },
                            keyboardOptions = if (current is Number) {
                                KeyboardOptions(keyboardType = KeyboardType.Number)
                            } else {
                                KeyboardOptions.Default
                            },
                            visualTransformation = if (secret && !revealSecret) {
                                PasswordVisualTransformation()
                            } else {
                                VisualTransformation.None
                            },
                            trailingIcon = if (secret) {
                                {
                                    TextButton(onClick = { revealSecret = !revealSecret }) {
                                        Text(if (revealSecret) "Скрыть" else "Показать")
                                    }
                                }
                            } else null
                        )
                        validationError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        val newValue: Any? = when (current) {
                            is Number -> if (integer) draft.toLongOrNull() else draft.toDoubleOrNull()
                            else -> draft
                        }
                        if (newValue == null) {
                            validationError = if (current is Number) {
                                "Укажи корректное числовое значение."
                            } else {
                                "Значение не может быть пустым."
                            }
                        } else {
                            onChange(path, newValue)
                            editorVisible = false
                        }
                    }) { Text("Применить") }
                },
                dismissButton = {
                    TextButton(onClick = { editorVisible = false }) { Text("Отмена") }
                }
            )
        }
    }
}

@Composable
private fun JsonArraySetting(
    title: String,
    value: JSONArray,
    path: List<String>,
    onChange: (List<String>, Any) -> Unit
) {
    var editorVisible by remember(path.joinToString("."), value.toString()) {
        mutableStateOf(false)
    }
    var draft by remember(path.joinToString("."), value.toString()) {
        mutableStateOf(value.toString(2))
    }
    var validationError by remember(path.joinToString(".")) { mutableStateOf<String?>(null) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
        shape = RoundedCornerShape(8.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(title, fontWeight = FontWeight.Medium)
                Text(
                    value.length().toString() + " элементов",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                modifier = Modifier.heightIn(min = 48.dp),
                onClick = {
                    draft = value.toString(2)
                    validationError = null
                    editorVisible = true
                }
            ) { Text("Изменить") }
        }
    }

    if (editorVisible) {
        AlertDialog(
            onDismissRequest = { editorVisible = false },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it; validationError = null },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp, max = 300.dp),
                        minLines = 4,
                        label = { Text("JSON-массив") }
                    )
                    validationError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    runCatching { JSONTokener(draft).nextValue() }
                        .onSuccess { parsed ->
                            if (parsed is JSONArray) {
                                onChange(path, parsed)
                                validationError = null
                                editorVisible = false
                            } else {
                                validationError = "Ожидается JSON-массив [ … ]."
                            }
                        }
                        .onFailure { validationError = it.message ?: "Некорректный JSON" }
                }) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { editorVisible = false }) { Text("Отмена") }
            }
        )
    }
}

private fun updateLampacJsonValue(
    source: String,
    path: List<String>,
    newValue: Any
): String {
    require(path.isNotEmpty()) { "Путь параметра пуст" }
    val root = JSONObject(source)
    var parent = root
    path.dropLast(1).forEach { segment ->
        parent = parent.optJSONObject(segment)
            ?: throw IllegalArgumentException("Путь параметра изменился: " + segment)
    }
    parent.put(path.last(), newValue)
    return root.toString(2)
}

private fun lampacCategoryDisplayName(category: String): String = when (category) {
    "Все" -> "Все параметры Lampac"
    "Провайдеры" -> "Онлайн-провайдеры"
    "Прокси" -> "Прокси и маршрутизация"
    "Торренты" -> "Торренты и TorrServer"
    "Видео" -> "Видео и обработка потока"
    "Безопасность" -> "Безопасность и доступ"
    "Производительность" -> "Производительность"
    "Система" -> "Система и запуск"
    else -> category
}

private fun lampacCategoryDescription(category: String): String = when (category) {
    "Все" -> "Полный список параметров init.conf. Категории слева помогают быстро найти нужный раздел."
    "Провайдеры" -> "Настройки онлайн-источников, их авторизации, качества и поведения."
    "Прокси" -> "Прокси-профили, правила маршрутизации запросов и настройки зеркал."
    "Торренты" -> "TorrServer, JacRed и параметры поиска и подключения к торрент-источникам."
    "Видео" -> "Chromium, GStreamer, обработка HLS/fMP4, аппаратное ускорение и совместимость кодеков."
    "Безопасность" -> "Параметры защиты, фильтрации запросов и учётных данных."
    "Производительность" -> "Пулы, память, сборка мусора и нагрузка фоновых задач."
    "Система" -> "Сетевой интерфейс, список загружаемых модулей и параметры запуска сервера."
    else -> "Выберите параметр справа. Для изменения нажмите OK."
}

private fun lampacConfigDisplayName(key: String): String = when (key.lowercase()) {
    "basemodule" -> "Модули и загрузка"
    "listen" -> "Сетевой интерфейс"
    "globalproxy" -> "Глобальные прокси"
    "proxy" -> "Прокси"
    "cub" -> "Зеркала CUB"
    "torrserver" -> "TorrServer"
    "jacred" -> "JacRed"
    "gst" -> "GStreamer"
    "chromium" -> "Chromium и браузер"
    "waf" -> "Защита WAF"
    "accsdb" -> "База авторизаций"
    "pool" -> "Пулы задач"
    "lowmemorymode" -> "Режим экономии памяти"
    "gc" -> "Сборка мусора"
    "openstat" -> "Статистика"
    "lampaweb" -> "Веб-интерфейс Lampa"
    else -> key.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
        .replace('_', ' ')
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
}

private fun lampacConfigCategory(key: String): String = when (key.lowercase()) {
    "proxy", "globalproxy", "cub" -> "Прокси"
    "torrserver", "jacred" -> "Торренты"
    "gst", "chromium" -> "Видео"
    "waf", "accsdb" -> "Безопасность"
    "pool", "lowmemorymode", "gc", "openstat" -> "Производительность"
    "listen", "basemodule", "lampaweb" -> "Система"
    else -> "Провайдеры"
}

private fun lampacConfigContains(value: Any?, query: String): Boolean {
    if (query.isBlank()) return true
    return when (value) {
        is JSONObject -> value.keys().asSequence().any { key ->
            key.contains(query, true) || lampacConfigContains(value.opt(key), query)
        }
        is JSONArray -> (0 until value.length()).any { index ->
            lampacConfigContains(value.opt(index), query)
        }
        else -> value?.toString()?.contains(query, true) == true
    }
}

private fun lampacConfigNeedsRestart(oldContent: String, newContent: String): Boolean {
    val old = runCatching { JSONObject(oldContent) }.getOrNull() ?: return false
    val new = runCatching { JSONObject(newContent) }.getOrNull() ?: return false
    return listOf("listen", "BaseModule", "chromium", "gst", "lowMemoryMode")
        .any { key -> old.opt(key)?.toString() != new.opt(key)?.toString() }
}

private fun formatLampacBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format("%.1f MiB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format("%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}


@Composable
private fun GStreamerSettingsDialog(
    initialConfig: String,
    onDismiss: () -> Unit,
    onApply: (LampacGStreamerSettings) -> String?
) {
    val initial = remember(initialConfig) { LampacGStreamerConfig.read(initialConfig) }

    var enable by remember(initialConfig) { mutableStateOf(initial.enable) }
    var subtitles by remember(initialConfig) { mutableStateOf(initial.subtitles) }
    var useGpu by remember(initialConfig) { mutableStateOf(initial.useGpu) }
    var hardwareAcceleration by remember(initialConfig) { mutableStateOf(initial.hardwareAcceleration) }
    var x264Ultrafast by remember(initialConfig) { mutableStateOf(initial.x264Ultrafast) }
    var hdrToSdr by remember(initialConfig) { mutableStateOf(initial.hdrToSdr) }
    var transcodeH264 by remember(initialConfig) { mutableStateOf(initial.transcodeH264) }
    var transcodeH265 by remember(initialConfig) { mutableStateOf(initial.transcodeH265) }
    var transcodeAv1 by remember(initialConfig) { mutableStateOf(initial.transcodeAv1) }
    var transcodeVp9 by remember(initialConfig) { mutableStateOf(initial.transcodeVp9) }
    var transcodeVp8 by remember(initialConfig) { mutableStateOf(initial.transcodeVp8) }
    var transcodeAvi by remember(initialConfig) { mutableStateOf(initial.transcodeAvi) }
    var segmentSeconds by remember(initialConfig) { mutableStateOf(initial.segmentSeconds.toString()) }
    var segmentPast by remember(initialConfig) { mutableStateOf(initial.segmentPast.toString()) }
    var segmentPastMb by remember(initialConfig) { mutableStateOf(initial.segmentPastMb.toString()) }
    var segmentBuffer by remember(initialConfig) { mutableStateOf(initial.segmentBuffer.toString()) }
    var segmentBufferMb by remember(initialConfig) { mutableStateOf(initial.segmentBufferMb.toString()) }
    var aacBitrate by remember(initialConfig) { mutableStateOf(initial.aacBitrate.toString()) }
    var aacSamplerate by remember(initialConfig) { mutableStateOf(initial.aacSamplerate.toString()) }
    var aacChannels by remember(initialConfig) { mutableStateOf(initial.aacChannels.toString()) }
    var videoBitrate by remember(initialConfig) { mutableStateOf(initial.videoBitrate.toString()) }
    var maxTasks by remember(initialConfig) { mutableStateOf(initial.maxTasks.toString()) }
    var inactiveMinutes by remember(initialConfig) { mutableStateOf(initial.inactiveMinutes.toString()) }
    var souphttpsrcMaxMb by remember(initialConfig) { mutableStateOf(initial.souphttpsrcMaxMb.toString()) }
    var showAdvanced by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun number(value: String, label: String): Int {
        return value.toIntOrNull() ?: throw IllegalArgumentException("Параметр «$label» должен быть целым числом")
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = 36.dp, vertical = 12.dp),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text("Видеоплеер и GStreamer", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Text(
                    "Базовый режим передаёт совместимые видео без повторного кодирования. Включайте transcode только при проблемах совместимости.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                GStreamerSwitchRow("GStreamer", "Включить обработку HLS/fMP4 и совместимые источники.",
                    enable, { enable = it })
                GStreamerSwitchRow("Текстовые субтитры", "Поддерживаемые текстовые дорожки будут добавляться как WebVTT.",
                    subtitles, { subtitles = it })
                HorizontalDivider()
                Text("Аппаратное ускорение", fontWeight = FontWeight.Bold)
                GStreamerSwitchRow("GPU-бэкенды", "Разрешить специальные GPU-бэкенды модуля.",
                    useGpu, { useGpu = it })
                GStreamerSwitchRow("Аппаратный H.264 encoder", "Использовать только после успешной проверки при запуске.",
                    hardwareAcceleration, { hardwareAcceleration = it })
                GStreamerSwitchRow("x264 ultrafast", "Снизить нагрузку CPU при программном кодировании ценой эффективности сжатия.",
                    x264Ultrafast, { x264Ultrafast = it })
                HorizontalDivider()
                Text("Совместимость форматов", fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        transcodeH264 = false
                        transcodeH265 = false
                        transcodeAv1 = false
                        transcodeVp9 = false
                        transcodeVp8 = false
                        transcodeAvi = false
                        hdrToSdr = false
                    }) { Text("Стандартный Copy") }
                    TextButton(onClick = {
                        transcodeH265 = true
                        transcodeAv1 = true
                        transcodeVp9 = true
                        transcodeVp8 = false
                        transcodeAvi = true
                        hdrToSdr = false
                        videoBitrate = "8000"
                    }) { Text("Совместимость") }
                    TextButton(onClick = { hdrToSdr = true }) { Text("HDR → SDR") }
                }
                GStreamerSwitchRow("H.265 / HEVC → H.264", "Перекодирование HEVC в H.264.",
                    transcodeH265, { transcodeH265 = it })
                GStreamerSwitchRow("AV1 → H.264", "Перекодирование AV1 в H.264.",
                    transcodeAv1, { transcodeAv1 = it })
                GStreamerSwitchRow("VP9 → H.264", "Перекодирование VP9 в H.264.",
                    transcodeVp9, { transcodeVp9 = it })
                GStreamerSwitchRow("HDR → SDR", "Tone mapping PQ/HLG в SDR BT.709 с перекодированием.",
                    hdrToSdr, { hdrToSdr = it })
                GStreamerSwitchRow("AVI → H.264", "Необходимо для воспроизведения AVI через встроенный транскодер; повышает нагрузку на CPU/GPU.",
                    transcodeAvi, { transcodeAvi = it })
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "Скрыть расширенные параметры" else "Показать расширенные параметры")
                }
                if (showAdvanced) {
                    HorizontalDivider()
                    Text("Дополнительные кодеки", fontWeight = FontWeight.Bold)
                    GStreamerSwitchRow("H.264 → H.264", "Повторно кодировать H.264, когда нужна строгая длительность сегментов.",
                        transcodeH264, { transcodeH264 = it })
                    GStreamerSwitchRow("VP8 → H.264", "Разрешить и перекодировать VP8.",
                        transcodeVp8, { transcodeVp8 = it })
                    HorizontalDivider()
                    Text("Сегменты и кеш", fontWeight = FontWeight.Bold)
                    GStreamerNumberField("Сегмент, сек", segmentSeconds, { segmentSeconds = it }, Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GStreamerNumberField("Сегментов позади", segmentPast, { segmentPast = it }, Modifier.weight(1f))
                        GStreamerNumberField("Сегментов впереди", segmentBuffer, { segmentBuffer = it }, Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GStreamerNumberField("Кеш позади, MiB (0 — без лимита)", segmentPastMb, { segmentPastMb = it }, Modifier.weight(1f))
                        GStreamerNumberField("Кеш впереди, MiB (0 — без лимита)", segmentBufferMb, { segmentBufferMb = it }, Modifier.weight(1f))
                    }
                    HorizontalDivider()
                    Text("Аудио AAC", fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GStreamerNumberField("Битрейт, кбит/с", aacBitrate, { aacBitrate = it }, Modifier.weight(1f))
                        GStreamerNumberField("Частота, Гц (0 — авто)", aacSamplerate, { aacSamplerate = it }, Modifier.weight(1f))
                    }
                    GStreamerNumberField("Каналы (0 — авто, до 8)", aacChannels, { aacChannels = it }, Modifier.fillMaxWidth())
                    HorizontalDivider()
                    Text("Видео и нагрузка", fontWeight = FontWeight.Bold)
                    GStreamerNumberField("Битрейт видео, кбит/с", videoBitrate, { videoBitrate = it }, Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        GStreamerNumberField("Максимум задач (0 — без лимита)", maxTasks, { maxTasks = it }, Modifier.weight(1f))
                        GStreamerNumberField("Простой, минут", inactiveMinutes, { inactiveMinutes = it }, Modifier.weight(1f))
                    }
                    GStreamerNumberField("Лимит чтения источника, MiB/с (0 — без лимита)",
                        souphttpsrcMaxMb, { souphttpsrcMaxMb = it }, Modifier.fillMaxWidth())
                }
                Text(
                    "Перекодирование особенно тяжёлое для 4K. При проблемах начните со стандартного Copy. HDR → SDR также требует перекодирования.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(onClick = {
                        val candidate = runCatching {
                            LampacGStreamerSettings(
                                enable = enable,
                                subtitles = subtitles,
                                useGpu = useGpu,
                                hardwareAcceleration = hardwareAcceleration,
                                x264Ultrafast = x264Ultrafast,
                                hdrToSdr = hdrToSdr,
                                transcodeH264 = transcodeH264,
                                transcodeH265 = transcodeH265,
                                transcodeAv1 = transcodeAv1,
                                transcodeVp9 = transcodeVp9,
                                transcodeVp8 = transcodeVp8,
                                transcodeAvi = transcodeAvi,
                                segmentSeconds = number(segmentSeconds, "Сегмент"),
                                segmentPast = number(segmentPast, "Сегментов позади"),
                                segmentPastMb = number(segmentPastMb, "Кеш позади"),
                                segmentBuffer = number(segmentBuffer, "Сегментов впереди"),
                                segmentBufferMb = number(segmentBufferMb, "Кеш впереди"),
                                aacBitrate = number(aacBitrate, "AAC bitrate"),
                                aacSamplerate = number(aacSamplerate, "AAC sample rate"),
                                aacChannels = number(aacChannels, "AAC channels"),
                                videoBitrate = number(videoBitrate, "Video bitrate"),
                                maxTasks = number(maxTasks, "Max tasks"),
                                inactiveMinutes = number(inactiveMinutes, "Inactive minutes"),
                                souphttpsrcMaxMb = number(souphttpsrcMaxMb, "Source read limit")
                            )
                        }
                        candidate.onSuccess { settings ->
                            error = onApply(settings)
                        }.onFailure {
                            error = it.message ?: "Проверьте числовые параметры"
                        }
                    }) { Text("Применить") }
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                }
            }
        }
    }
}

@Composable
private fun GStreamerSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun GStreamerNumberField(
    title: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = { entered -> if (entered.all(Char::isDigit)) onValueChange(entered) },
        modifier = modifier,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        label = { Text(title) }
    )
}

@Composable
private fun GlobalProxyProfilesDialog(
    initialProfiles: String,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit
) {
    var profiles by remember(initialProfiles) {
        mutableStateOf(
            runCatching { JSONArray(initialProfiles) }.getOrElse { JSONArray() }
                .toString(2)
        )
    }
    val array = remember(profiles) {
        runCatching { JSONArray(profiles) }.getOrNull()
    }
    var editorInitial by remember { mutableStateOf<String?>(null) }
    var editorIndex by remember { mutableStateOf<Int?>(null) }
    var validationError by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = 32.dp, vertical = 16.dp),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Глобальные профили прокси", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                Text(
                    "Lampac применяет профиль, когда адрес запроса совпадает с регулярным выражением pattern. Каждый профиль содержит список серверов-прокси.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            editorIndex = null
                            editorInitial = JSONObject()
                                .put("name", "Proxy-${(array?.length() ?: 0) + 1}")
                                .put("pattern", "")
                                .put("list", JSONArray())
                                .put("useAuth", false)
                                .put("BypassOnLocal", false)
                                .put("maxRequestError", 2)
                                .toString(2)
                        }
                    ) { Text("Добавить профиль") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                    Button(
                        enabled = array != null && validationError == null,
                        onClick = { onApply(profiles) }
                    ) { Text("Применить") }
                }
                validationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (array == null) {
                    Text("Список globalproxy содержит некорректный JSON.",
                        color = MaterialTheme.colorScheme.error)
                } else if (array.length() == 0) {
                    Text("Профили не добавлены. Общий прокси и настройки провайдеров остаются без изменений.")
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        (0 until array.length()).forEach { index ->
                            val profile = array.optJSONObject(index)
                            if (profile == null) {
                                Text("Профиль #${index + 1}: некорректная запись",
                                    color = MaterialTheme.colorScheme.error)
                            } else {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Text(
                                            profile.optString("name").ifBlank { "Без имени" },
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            "Правило: ${profile.optString("pattern").ifBlank { "не задано" }}",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Text(
                                            "Серверов: ${profile.optJSONArray("list")?.length() ?: 0}" +
                                                if (profile.optBoolean("useAuth")) " • авторизация" else "",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                onClick = {
                                                    editorIndex = index
                                                    editorInitial = profile.toString(2)
                                                }
                                            ) { Text("Изменить") }
                                            TextButton(
                                                onClick = {
                                                    val updated = JSONArray()
                                                    (0 until array.length()).forEach { item ->
                                                        if (item != index) updated.put(array.opt(item))
                                                    }
                                                    profiles = updated.toString(2)
                                                    validationError = null
                                                }
                                            ) { Text("Удалить") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editorInitial?.let { initial ->
        ProxyProfileEditorDialog(
            initialProfile = initial,
            existingNames = (0 until (array?.length() ?: 0))
                .filter { it != editorIndex }
                .mapNotNull { array?.optJSONObject(it)?.optString("name") },
            onDismiss = {
                editorInitial = null
                editorIndex = null
            },
            onSave = { serialized ->
                val profile = JSONObject(serialized)
                val updated = JSONArray()
                val current = array ?: JSONArray()
                var inserted = false
                (0 until current.length()).forEach { index ->
                    if (index == editorIndex) {
                        updated.put(profile)
                        inserted = true
                    } else {
                        updated.put(current.opt(index))
                    }
                }
                if (!inserted) updated.put(profile)
                profiles = updated.toString(2)
                validationError = null
                editorInitial = null
                editorIndex = null
            }
        )
    }
}

@Composable
private fun ProxyProfileEditorDialog(
    initialProfile: String,
    existingNames: List<String>,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val initial = remember(initialProfile) { JSONObject(initialProfile) }
    var name by remember(initialProfile) { mutableStateOf(initial.optString("name")) }
    var pattern by remember(initialProfile) { mutableStateOf(initial.optString("pattern")) }
    var listText by remember(initialProfile) {
        mutableStateOf(
            (0 until (initial.optJSONArray("list")?.length() ?: 0))
                .mapNotNull { initial.optJSONArray("list")?.optString(it) }
                .joinToString("\n")
        )
    }
    var useAuth by remember(initialProfile) { mutableStateOf(initial.optBoolean("useAuth")) }
    var username by remember(initialProfile) { mutableStateOf(initial.optString("username")) }
    var password by remember(initialProfile) { mutableStateOf(initial.optString("password")) }
    var bypassLocal by remember(initialProfile) { mutableStateOf(initial.optBoolean("BypassOnLocal")) }
    var maxRequestError by remember(initialProfile) {
        mutableStateOf(initial.optInt("maxRequestError", 2).toString())
    }
    var refreshUri by remember(initialProfile) { mutableStateOf(initial.optString("refresh_uri")) }
    var validationError by remember(initialProfile) { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .padding(horizontal = 44.dp, vertical = 16.dp),
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Параметры прокси-профиля", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Имя профиля") }
                )
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Regex правила URL") },
                    supportingText = { Text("Пример: \\.example\\.com") }
                )
                OutlinedTextField(
                    value = listText,
                    onValueChange = { listText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 7,
                    label = { Text("Прокси-серверы, по одному на строку") },
                    supportingText = { Text("Например: http://127.0.0.1:8080") }
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Использовать логин и пароль", modifier = Modifier.weight(1f))
                    Switch(checked = useAuth, onCheckedChange = { useAuth = it })
                }
                if (useAuth) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Логин прокси") }
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("Пароль прокси") }
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Обход локальных адресов", modifier = Modifier.weight(1f))
                    Switch(checked = bypassLocal, onCheckedChange = { bypassLocal = it })
                }
                OutlinedTextField(
                    value = maxRequestError,
                    onValueChange = { maxRequestError = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("Ошибок до смены прокси") }
                )
                OutlinedTextField(
                    value = refreshUri,
                    onValueChange = { refreshUri = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("URL обновления списка (необязательно)") }
                )
                validationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val urls = listText.lineSequence().map { it.trim() }
                                .filter { it.isNotEmpty() }.toList()
                            val regexValid = runCatching { Regex(pattern) }.isSuccess
                            val duplicate = existingNames.any { it.equals(name.trim(), ignoreCase = true) }
                            val uriValid = urls.all { value ->
                                runCatching {
                                    val uri = java.net.URI(value)
                                    uri.isAbsolute && (uri.scheme.equals("http", true) || uri.scheme.equals("https", true))
                                }.getOrDefault(false)
                            }
                            val error = when {
                                name.isBlank() -> "Укажи имя профиля."
                                duplicate -> "Профиль с таким именем уже существует."
                                pattern.isBlank() -> "Укажи регулярное выражение для адресов."
                                !regexValid -> "Регулярное выражение содержит ошибку."
                                urls.isEmpty() -> "Добавь хотя бы один прокси-сервер."
                                !uriValid -> "Используй абсолютные HTTP/HTTPS адреса прокси."
                                useAuth && (username.isBlank() || password.isBlank()) ->
                                    "Для авторизации нужны логин и пароль."
                                maxRequestError.toIntOrNull()?.let { it in 1..100 } != true ->
                                    "Порог ошибок должен быть от 1 до 100."
                                refreshUri.isNotBlank() && runCatching {
                                    val uri = java.net.URI(refreshUri.trim())
                                    !uri.isAbsolute || !(uri.scheme.equals("http", true) || uri.scheme.equals("https", true))
                                }.getOrDefault(true) ->
                                    "URL обновления должен быть абсолютным HTTP или HTTPS адресом."
                                else -> null
                            }
                            if (error != null) {
                                validationError = error
                            } else {
                                val updated = JSONObject(initial.toString())
                                    .put("name", name.trim())
                                    .put("pattern", pattern.trim())
                                    .put("list", JSONArray(urls))
                                    .put("useAuth", useAuth)
                                    .put("username", username.trim())
                                    .put("password", password)
                                    .put("BypassOnLocal", bypassLocal)
                                    .put("maxRequestError", maxRequestError.toInt())
                                if (refreshUri.isBlank()) updated.remove("refresh_uri")
                                else updated.put("refresh_uri", refreshUri.trim())
                                onSave(updated.toString(2))
                            }
                        }
                    ) { Text("Сохранить профиль") }
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                }
            }
        }
    }
}

