package app.jacket.mobile.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import app.jacket.mobile.BuildConfig
import app.jacket.mobile.adblock.AdBlockPolicy
import app.jacket.mobile.lampac.ExternalMediaProxy
import app.jacket.mobile.lampac.ExternalPlaybackProgress
import app.jacket.mobile.lampac.ExternalPlaybackResultInput
import app.jacket.mobile.lampac.StreamAdManifestFilter
import app.jacket.mobile.lampac.LampaWebAssetUpdater
import app.jacket.mobile.lampac.LampacRuntimeState
import app.jacket.mobile.lampac.routeExternalMediaUrl
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

private const val LAMPA_ORIGIN = "http://127.0.0.1:9118"
private const val LAMPA_ASSET_PREFIX = "/app/"
private val loggedMissingLampaAssets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

@Composable
fun LampaWebViewScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onOpenLampacSettings: () -> Unit,
    onOpenAdBlockSettings: () -> Unit,
    onOpenByeDpi: () -> Unit,
    adminPanelNavigationRequest: Int = 0,
    onBootStatus: (String) -> Unit = {},
    reloadRequest: Int = 0
) {
    val context = LocalContext.current
    val playerOpen = remember { mutableStateOf(false) }
    val initialLampaLoadStarted = remember(context) { AtomicBoolean(false) }
    val webViewReference = remember { mutableStateOf<WebView?>(null) }
    val pendingExternalPlaybackSession = remember { mutableStateOf<String?>(null) }
    val externalPlayerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val sessionJson = pendingExternalPlaybackSession.value
        pendingExternalPlaybackSession.value = null
        if (sessionJson != null) {
            val resultIntent = result.data
            val isViMuResult = resultIntent?.action in setOf(
                "net.gtvbox.videoplayer.result",
                "net.gtvbox.vimuhd.result"
            )
            val isViMuOpenError = isViMuResult && result.resultCode == 4
            if (isViMuOpenError) {
                LampacRuntimeState.appendLog(
                    "ViMu: плеер вернул код 4 — Engine не смог открыть поток. " +
                        "Проверьте HTTP-ответ TorrServer/Lampac и доступность файла торрента."
                )
                Toast.makeText(
                    context,
                    "ViMu не открыл торрент (ошибка Engine, код 4). Проверьте журнал Lampac или попробуйте VLC.",
                    Toast.LENGTH_LONG
                ).show()
            }
            val report = ExternalPlaybackProgress.buildReport(
                sessionJson,
                ExternalPlaybackResultInput(
                    action = resultIntent?.action,
                    resultCode = result.resultCode,
                    returnedUrl = resultIntent?.data?.toString()
                        ?: resultIntent?.getStringExtra("extra_uri")
                        ?: resultIntent?.getStringExtra("url"),
                    positionMillis = resultIntent?.longExtraCompat(
                        if (resultIntent?.action == "org.videolan.vlc.player.result") "extra_position"
                        else "position"
                    ) ?: 0L,
                    durationMillis = resultIntent?.longExtraCompat(
                        if (resultIntent?.action == "org.videolan.vlc.player.result") "extra_duration"
                        else "duration"
                    ) ?: 0L,
                    endBy = resultIntent?.getStringExtra("end_by"),
                    isEnded = resultIntent?.getBooleanExtra("isEnded", false) == true
                )
            )
            val script = if (report != null) {
                buildExternalPlaybackResultJavascript(report)
            } else {
                if (!isViMuOpenError &&
                    (resultIntent != null || result.resultCode != android.app.Activity.RESULT_CANCELED)
                ) {
                    Toast.makeText(
                        context,
                        "Плеер не вернул прогресс просмотра. Используйте плеер с поддержкой отчёта о воспроизведении.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                "window.__lampaAndroidExternalPlaybackData = null;"
            }
            webViewReference.value?.post {
                webViewReference.value?.evaluateJavascript(script, null)
            }
        }
    }
    val currentOnBack by rememberUpdatedState(onBack)
    val currentOnOpenLampacSettings by rememberUpdatedState(onOpenLampacSettings)
    val currentOnOpenAdBlockSettings by rememberUpdatedState(onOpenAdBlockSettings)
    val currentOnOpenByeDpi by rememberUpdatedState(onOpenByeDpi)
    val chromeClient = remember(context) {
        context.findActivity()?.let(::LampaFullscreenChromeClient)
    }
    val webView = remember(context) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            // Match the official Lampa Android client marker so Platform.init() enables
            // the upstream Android player settings and native Android.openPlayer() path.
            settings.userAgentString = settings.userAgentString + " lampa_client Lampa-Android/1"
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY

            addJavascriptInterface(
                LampaAndroidBridge(
                    context.applicationContext,
                    onExit = { currentOnBack() },
                    onOpenLampacSettings = { currentOnOpenLampacSettings() },
                    onOpenAdBlockSettings = { currentOnOpenAdBlockSettings() },
                    onOpenByeDpi = { currentOnOpenByeDpi() },
                    onPlayerOpenChanged = { playerOpen.value = it },
                    onLaunchExternalPlayer = { intent, sessionJson ->
                        pendingExternalPlaybackSession.value = sessionJson
                        try {
                            externalPlayerLauncher.launch(intent)
                        } catch (_: Exception) {
                            pendingExternalPlaybackSession.value = null
                            Toast.makeText(
                                context,
                                "Не удалось открыть внешний видеоплеер",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    webView = this
                ),
                "AndroidJS"
            )

            webChromeClient = chromeClient ?: WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (url != null && isLocalLampaOrigin(Uri.parse(url))) {
                        onBootStatus("Lampa: загружается локальный интерфейс")
                        LampacRuntimeState.appendLog("Lampa WebView: начата загрузка главного документа.")
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && isLocalLampaOrigin(Uri.parse(url))) {
                        onBootStatus("Lampa: документ загружен, ожидается инициализация JavaScript")
                        LampacRuntimeState.appendLog("Lampa WebView: главный документ загружен; проверяем состояние загрузчика.")
                        view?.evaluateJavascript(
                            "(function(){var s=document.querySelector('.lp-status');var p=document.querySelector('.lp-step');var root=document.documentElement;var body=document.body;return JSON.stringify({appready:!!window.appready,prepared:!!window.prepared_app,step:p?p.textContent:'',status:s?s.textContent:'',welcome:!!document.querySelector('.welcome'),innerWidth:window.innerWidth,innerHeight:window.innerHeight,clientWidth:root?root.clientWidth:0,clientHeight:root?root.clientHeight:0,rootRectHeight:root?root.getBoundingClientRect().height:0,bodyRectHeight:body?body.getBoundingClientRect().height:0,visualHeight:window.visualViewport?window.visualViewport.height:0,screenWidth:window.screen?window.screen.width:0,screenHeight:window.screen.height:0,hasLampa:!!window.Lampa,hasListener:!!(window.Lampa&&window.Lampa.Listener),hasAndroidJS:!!window.AndroidJS,readyState:document.readyState,userAgent:(navigator.userAgent||'').slice(-100)});})()"
                        ) { snapshot ->
                            if (!snapshot.isNullOrBlank() && snapshot != "null") {
                                LampacRuntimeState.appendLog("Lampa JS boot snapshot: $snapshot")
                            }
                        }

                        // Validate inline script bodies without executing them. This identifies
                        // malformed JavaScript in a downloaded or bundled index.html, which
                        // otherwise reports only "Unexpected token" at the document URL.
                        view?.evaluateJavascript(
                            """(function(){
                                var errors = [];
                                var scripts = document.querySelectorAll('script:not([src])');
                                for (var i = 0; i < scripts.length; i++) {
                                    var script = scripts[i];
                                    var type = (script.getAttribute('type') || '').trim().toLowerCase();
                                    if (type && type !== 'text/javascript' &&
                                        type !== 'application/javascript' &&
                                        type !== 'text/ecmascript' &&
                                        type !== 'application/ecmascript') continue;
                                    var source = script.textContent || '';
                                    if (!source.trim()) continue;
                                    try {
                                        new Function(source);
                                    } catch (error) {
                                        errors.push({
                                            index: i,
                                            type: type || 'classic',
                                            length: source.length,
                                            name: error && error.name ? error.name : 'Error',
                                            message: error && error.message ? error.message : String(error)
                                        });
                                    }
                                }
                                return JSON.stringify(errors);
                            })()"""
                        ) { result ->
                            val inlineErrors = runCatching {
                                org.json.JSONTokener(result.orEmpty()).nextValue() as? String
                            }.getOrNull()
                            if (!inlineErrors.isNullOrBlank() && inlineErrors != "[]") {
                                LampacRuntimeState.appendLog(
                                    "Lampa JS: ошибка синтаксиса во встроенном скрипте index.html: $inlineErrors"
                                )
                                if (LampaWebAssetUpdater.activateBundledFallback(File(context.filesDir, "lampa-web"))) {
                                    LampacRuntimeState.appendLog(
                                        "Lampa WebView: повреждённый веб-пакет отключён; повторная загрузка ресурсов из APK."
                                    )
                                    view?.let { fallbackWebView ->
                                        fallbackWebView.post {
                                            fallbackWebView.loadUrl("$LAMPA_ORIGIN/app/index.html?bundled-fallback=1")
                                        }
                                    }
                                }
                            }
                        }

                        // Lampa sets both flags after its own UI bootstrap. Read
                        // them directly instead of relying on a bounded, rolling log.
                        val readyView = view
                        readyView?.postDelayed({
                            if (readyView.url?.startsWith("$LAMPA_ORIGIN/") == true) {
                                readyView.evaluateJavascript(
                                    "Boolean(window.appready === true && window.prepared_app === true)"
                                ) { result ->
                                    if (result?.trim() == "true") {
                                        onBootStatus("Lampa готова")
                                        LampacRuntimeState.appendLog(
                                            "Lampa WebView: JavaScript подтвердил appready=true и prepared_app=true."
                                        )
                                    }
                                }
                            }
                        }, 300)
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val uri = request?.url ?: return
                    val status = errorResponse?.statusCode ?: return
                    val isScriptOrStyle = uri.path.orEmpty().endsWith(".js", true) ||
                        uri.path.orEmpty().endsWith(".css", true)
                    if (status >= 400 && (request.isForMainFrame || isLocalLampaOrigin(uri) || isScriptOrStyle)) {
                        LampacRuntimeState.appendLog(
                            "WebView HTTP $status: ${diagnosticUrl(uri)}"
                        )
                    }
                }
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    if (AdBlockPolicy.shouldBlock(context, request.url, request.isForMainFrame)) {
                        return textResponse(204, "No Content")
                    }
                    interceptStreamAdManifest(context, request)?.let { return it }
                    return interceptLampaAsset(context, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    // A known ad-network redirect must not escape to the external browser.
                    if (AdBlockPolicy.shouldBlock(context, uri, isForMainFrame = false)) return true
                    if (isLocalLampaOrigin(uri)) return false
                    openExternal(context, uri)
                    return true
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request != null) {
                        val uri = request.url
                        val isScriptOrStyle = uri.path.orEmpty().endsWith(".js", true) ||
                            uri.path.orEmpty().endsWith(".css", true)
                        if (request.isForMainFrame || isLocalLampaOrigin(uri) || isScriptOrStyle) {
                            LampacRuntimeState.appendLog(
                                "WebView load error ${error?.errorCode ?: "unknown"}: " +
                                    "${error?.description ?: "нет описания"} — ${diagnosticUrl(uri)}"
                            )
                        }
                    }
                    if (request?.isForMainFrame == true) {
                        onBootStatus("Ошибка загрузки главного документа Lampa")
                        Toast.makeText(
                            context,
                            "Не удалось открыть встроенный интерфейс Lampa",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

        }
    }

    SideEffect {
        webViewReference.value = webView
    }

    LaunchedEffect(reloadRequest) {
        if (reloadRequest > 0) {
            onBootStatus("Lampa: повторная загрузка интерфейса")
            LampacRuntimeState.appendLog("Lampa WebView: пользователь запросил повторную загрузку интерфейса.")
            webView.stopLoading()
            webView.reload()
        }
    }

    LaunchedEffect(adminPanelNavigationRequest) {
        if (adminPanelNavigationRequest > 0) {
            webView.loadUrl("$LAMPA_ORIGIN/adminpanel/auth")
        }
    }

    BackHandler(enabled = true) {
        when {
            chromeClient?.hideCustomView() == true -> Unit
            playerOpen.value -> {
                webView.evaluateJavascript(
                    "if (window.Lampa && Lampa.Player && Lampa.Player.opened()) Lampa.Player.close();",
                    null
                )
                playerOpen.value = false
            }
            webView.canGoBack() -> webView.goBack()
            else -> onBack()
        }
    }

    DisposableEffect(webView) {
        onDispose {
            chromeClient?.hideCustomView()
            playerOpen.value = false
            webViewReference.value = null
            pendingExternalPlaybackSession.value = null
            webView.stopLoading()
            webView.removeJavascriptInterface("AndroidJS")
            webView.destroy()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { _ ->
                webView.apply {
                    addOnLayoutChangeListener { changedView, left, top, right, bottom, _, _, _, _ ->
                        val measuredWidth = right - left
                        val measuredHeight = bottom - top
                        if (measuredWidth > 0 && measuredHeight > 0 &&
                            initialLampaLoadStarted.compareAndSet(false, true)
                        ) {
                            LampacRuntimeState.appendLog(
                                "Lampa WebView: первый запуск после измерения экрана ${measuredWidth}x${measuredHeight}."
                            )
                            changedView.post {
                                (changedView as? WebView)?.loadUrl("$LAMPA_ORIGIN/app/index.html")
                            }
                        }
                    }
                    post {
                        if (width > 0 && height > 0 &&
                            initialLampaLoadStarted.compareAndSet(false, true)
                        ) {
                            LampacRuntimeState.appendLog(
                                "Lampa WebView: запуск после измерения экрана ${width}x${height}."
                            )
                            loadUrl("$LAMPA_ORIGIN/app/index.html")
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxSize(),
            update = { it.requestFocus() }
        )
    }
}

/**
 * Fetches only HLS/DASH manifests through the native WebView client, removes
 * explicitly signalled ad segments/periods, and returns a local manifest copy.
 * Media segment bytes are still fetched directly from their original CDN URLs.
 */
private fun interceptStreamAdManifest(
    context: Context,
    request: WebResourceRequest
): WebResourceResponse? {
    if (!request.method.equals("GET", true)) return null
    val preferences = context.getSharedPreferences(
        AdBlockPolicy.PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )
    if (!preferences.getBoolean(AdBlockPolicy.KEY_REMOVE_STREAM_ADS, true)) return null

    val requestedUri = request.url
    if (!requestedUri.scheme.equals("http", true) &&
        !requestedUri.scheme.equals("https", true)
    ) return null

    val path = requestedUri.path.orEmpty().lowercase()
    val isManifest = path.endsWith(".m3u8") ||
        path.endsWith(".m3u") ||
        path.endsWith(".mpd") ||
        requestedUri.getQueryParameter("format")?.contains("m3u8", true) == true ||
        requestedUri.getQueryParameter("format")?.contains("dash", true) == true
    val isLocalLampacMediaRoute = isLocalLampaOrigin(requestedUri) && (
        path == "/ts/stream" || path.startsWith("/ts/stream/") ||
            path == "/ts/gst" || path.startsWith("/ts/gst/") ||
            path.startsWith("/proxy/") || path.startsWith("/proxy-dash/")
        )
    if (!isManifest && !isLocalLampacMediaRoute) return null

    val connection = runCatching {
        (URL(requestedUri.toString()).openConnection() as? HttpURLConnection)
            ?: return null
    }.getOrNull() ?: return null

    var connectionTransferredToWebView = false
    return try {
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept-Encoding", "identity")

        val permittedRequestHeaders = setOf(
            "accept", "accept-language", "authorization", "cookie",
            "if-range", "range", "origin", "referer", "user-agent"
        )
        request.requestHeaders.forEach { (name, value) ->
            if (name.lowercase() in permittedRequestHeaders &&
                '\r' !in value && '\n' !in value
            ) {
                connection.setRequestProperty(name, value)
            }
        }

        val status = connection.responseCode
        val upstreamContentType = connection.contentType.orEmpty()
        val normalizedContentType = upstreamContentType.substringBefore(';').trim().lowercase()
        val responseIsManifest = isManifest ||
            normalizedContentType.contains("mpegurl") ||
            normalizedContentType.contains("dash+xml")

        if (!responseIsManifest) {
            // This is a live media body, not a finite manifest. Do not inherit
            // the short manifest-read timeout while WebView is consuming it.
            connection.readTimeout = 0
            val mediaStream = if (status >= 400) connection.errorStream else connection.inputStream
            val responseHeaders = linkedMapOf<String, String>()
            listOf(
                "Access-Control-Allow-Origin",
                "Access-Control-Allow-Credentials",
                "Access-Control-Allow-Headers",
                "Access-Control-Allow-Methods",
                "Access-Control-Expose-Headers",
                "Accept-Ranges",
                "Content-Range",
                "Content-Disposition",
                "Cache-Control",
                "ETag",
                "Expires",
                "Last-Modified",
                "Vary"
            ).forEach { name ->
                connection.getHeaderField(name)?.let { responseHeaders[name] = it }
            }
            connection.getHeaderField("Content-Length")?.let {
                responseHeaders["Content-Length"] = it
            }

            val mimeType = normalizedContentType.ifBlank { "application/octet-stream" }
            val mediaBody = mediaStream ?: ByteArrayInputStream(ByteArray(0))
            val managedStream = object : java.io.FilterInputStream(mediaBody) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        connection.disconnect()
                    }
                }
            }
            connectionTransferredToWebView = true
            return WebResourceResponse(
                mimeType,
                null,
                status,
                connection.responseMessage ?: "OK",
                responseHeaders,
                managedStream
            )
        }

        val responseStream = if (status >= 400) connection.errorStream else connection.inputStream
        val rawBytes = responseStream?.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > 8 * 1024 * 1024) {
                    throw IllegalStateException("Manifest exceeds 8 MiB safety limit")
                }
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: ByteArray(0)

        if (status !in 200..299) return null

        val charsetName = connection.contentType
            ?.substringAfter("charset=", "")
            ?.substringBefore(';')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "UTF-8"
        val responseCharset = runCatching { Charset.forName(charsetName) }
            .getOrDefault(StandardCharsets.UTF_8)
        val source = String(rawBytes, responseCharset)

        val filtered = StreamAdManifestFilter.filter(source, connection.url.toString())
        if (filtered.removedSegments > 0 || filtered.removedPeriods > 0 ||
            filtered.removedInterstitialMarkers > 0
        ) {
            LampacRuntimeState.appendLog(
                "Удалены рекламные блоки потока: HLS-сегментов ${filtered.removedSegments}, " +
                    "DASH-периодов ${filtered.removedPeriods}, interstitial-маркеров ${filtered.removedInterstitialMarkers}."
            )
        }

        val contentType = upstreamContentType.substringBefore(';').trim()
        val mimeType = when {
            contentType.isNotBlank() -> contentType
            path.endsWith(".mpd") -> "application/dash+xml"
            else -> "application/vnd.apple.mpegurl"
        }
        val preservedHeaders = linkedMapOf<String, String>()
        listOf(
            "Access-Control-Allow-Origin",
            "Access-Control-Allow-Credentials",
            "Access-Control-Allow-Headers",
            "Access-Control-Allow-Methods",
            "Access-Control-Expose-Headers",
            "Cache-Control",
            "ETag",
            "Expires",
            "Last-Modified",
            "Vary"
        ).forEach { name ->
            connection.getHeaderField(name)?.let { preservedHeaders[name] = it }
        }

        WebResourceResponse(
            mimeType,
            charsetName,
            status,
            connection.responseMessage ?: "OK",
            preservedHeaders,
            ByteArrayInputStream(filtered.content.toByteArray(responseCharset))
        )
    } catch (error: Exception) {
        LampacRuntimeState.appendLog(
            "Фильтр рекламы: не удалось обработать манифест ${requestedUri.host ?: "источника"} " +
                "(${error.javaClass.simpleName}). Обычная загрузка продолжится."
        )
        null
    } finally {
        if (!connectionTransferredToWebView) connection.disconnect()
    }
}

private fun interceptLampaAsset(
    context: Context,
    request: WebResourceRequest
): WebResourceResponse? {
    val uri = request.url
    if (!isLocalLampaOrigin(uri)) return null
    val path = Uri.decode(uri.path.orEmpty())
    // WebView requests a site icon automatically; this app has no web favicon.
    if (path == "/favicon.ico") return textResponse(204, "No Content")
    if (!path.startsWith(LAMPA_ASSET_PREFIX)) return null

    val relative = path.removePrefix(LAMPA_ASSET_PREFIX).ifBlank { "index.html" }
    val segments = relative.split('/')
    if (segments.any { it == ".." || it == "." || it.isBlank() }) {
        return textResponse(403, "Forbidden")
    }

    return try {
        val mime = lampaMimeType(relative)
        val stream = LampaWebAssetUpdater.openAsset(context, relative)
        if (stream == null) {
            // These two files are normally created empty by Lampac's LampaWeb
            // bootstrap. The standalone bundled client does not run that cron,
            // so provide the same defaults rather than emitting startup 404s.
            val defaultBody = when (relative) {
                "plugins_black_list.json" -> "[]"
                "personal.lampa" -> ""
                else -> null
            }
            if (defaultBody != null) {
                return WebResourceResponse(
                    mime.first,
                    mime.second,
                    200,
                    "OK",
                    mapOf("Cache-Control" to "no-store"),
                    ByteArrayInputStream(defaultBody.toByteArray(Charsets.UTF_8))
                )
            }
            if (loggedMissingLampaAssets.add(relative)) {
                LampacRuntimeState.appendLog("Lampa asset 404: /app/$relative отсутствует и во встроенном APK, и в активном обновлении.")
            }
            return textResponse(404, "Not Found")
        }
        WebResourceResponse(
            mime.first,
            mime.second,
            200,
            "OK",
            mapOf("Cache-Control" to "no-store"),
            stream
        )
    } catch (error: Exception) {
        if (loggedMissingLampaAssets.add(relative)) {
            LampacRuntimeState.appendLog("Lampa asset error: /app/$relative — ${error.javaClass.simpleName}.")
        }
        textResponse(404, "Not Found")
    }
}

private fun diagnosticUrl(uri: Uri): String {
    val port = if (uri.port >= 0) ":${uri.port}" else ""
    return "${uri.scheme}://${uri.host ?: "unknown"}$port${uri.path.orEmpty()}"
}

private fun isLocalLampaOrigin(uri: Uri): Boolean =
    uri.scheme.equals("http", true) &&
        uri.host.equals("127.0.0.1", true) &&
        (uri.port == 9118 || uri.port == -1)

private fun lampaMimeType(path: String): Pair<String, String?> =
    when (path.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html" to "UTF-8"
        "js", "mjs" -> "application/javascript" to "UTF-8"
        "css" -> "text/css" to "UTF-8"
        "json", "map" -> "application/json" to "UTF-8"
        "svg" -> "image/svg+xml" to null
        "png" -> "image/png" to null
        "jpg", "jpeg" -> "image/jpeg" to null
        "webp" -> "image/webp" to null
        "gif" -> "image/gif" to null
        "woff" -> "font/woff" to null
        "woff2" -> "font/woff2" to null
        "ttf" -> "font/ttf" to null
        "eot" -> "application/vnd.ms-fontobject" to null
        "mp3" -> "audio/mpeg" to null
        "mp4" -> "video/mp4" to null
        "webm" -> "video/webm" to null
        else -> "application/octet-stream" to null
    }

private fun textResponse(status: Int, reason: String) = WebResourceResponse(
    "text/plain",
    "UTF-8",
    status,
    reason,
    emptyMap(),
    ByteArrayInputStream(ByteArray(0))
)

private class LampaAndroidBridge(
    private val context: Context,
    private val onExit: () -> Unit,
    private val onOpenLampacSettings: () -> Unit,
    private val onOpenAdBlockSettings: () -> Unit,
    private val onOpenByeDpi: () -> Unit,
    private val onPlayerOpenChanged: (Boolean) -> Unit,
    private val onLaunchExternalPlayer: (Intent, String) -> Unit,
    webView: WebView
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nativeHttpBridge = LampaNativeHttpBridge(webView)
    @Volatile private var lastReportedLampacPluginState: String? = null

    // Keep the methods directly on AndroidJS: WebView discovers @JavascriptInterface
    // methods on this concrete bridge object through reflection.
    @JavascriptInterface
    fun httpReq(requestJson: String, returnId: Int) {
        nativeHttpBridge.httpReq(requestJson, returnId)
    }

    @JavascriptInterface
    fun getResp(requestId: String): String = nativeHttpBridge.getResp(requestId)

    @JavascriptInterface
    fun supportsHttpBodyEncoding(encoding: String): Boolean =
        nativeHttpBridge.supportsHttpBodyEncoding(encoding)

    @JavascriptInterface
    fun appVersion(): String = "Lampa-${BuildConfig.VERSION_NAME}-${BuildConfig.VERSION_CODE}"

    @JavascriptInterface
    fun isLampacRunning(): Boolean =
        LampacRuntimeState.state.value.phase == app.jacket.mobile.lampac.LampacRuntimePhase.RUNNING

    @JavascriptInterface
    fun useBundledLampaAssets(): Boolean {
        val activated = LampaWebAssetUpdater.activateBundledFallback(File(context.filesDir, "lampa-web"))
        if (activated) {
            LampacRuntimeState.appendLog(
                "Lampa WebView: активирован аварийный переход на встроенные ресурсы APK."
            )
        }
        return activated
    }

    @JavascriptInterface
    fun setLampacState(state: String?) {
        val safeState = when (state) {
            "stopped", "connecting", "connected", "unavailable" -> state
            else -> "unknown"
        }
        if (lastReportedLampacPluginState != safeState) {
            lastReportedLampacPluginState = safeState
            LampacRuntimeState.appendLog("Интеграция Lampac: $safeState")
        }
    }

    @JavascriptInterface
    fun setPlayerOpen(isOpen: Boolean) {
        mainHandler.post { onPlayerOpenChanged(isOpen) }
    }

    /**
     * Lampa calls this after favourite add/remove events on Android versions
     * that support launcher recommendation channels. This application does
     * not publish Android TV home-screen channels, so acknowledge the callback
     * as a no-op instead of throwing "AndroidJS.updateChannel is not a function"
     * from Lampa's global state-change listener.
     */
    @JavascriptInterface
    fun updateChannel(where: String?) = Unit

    @JavascriptInterface
    fun exit() {
        mainHandler.post { onExit() }
    }

    @JavascriptInterface
    fun openLampacSettings() {
        mainHandler.post { onOpenLampacSettings() }
    }

    @JavascriptInterface
    fun openAdBlockSettings() {
        mainHandler.post { onOpenAdBlockSettings() }
    }

    @JavascriptInterface
    fun openByeDpi() {
        mainHandler.post { onOpenByeDpi() }
    }

    @JavascriptInterface
    fun openTorrentLink(rawLink: String?, rawExtra: String?) {
        openExternalLink(rawLink)
    }

    @JavascriptInterface
    fun openYoutube(rawUrl: String?) {
        openExternalLink(rawUrl)
    }

    /**
     * Opens a Lampa stream in Android's system video-app chooser.
     *
     * This method is called on WebView's JavaScript bridge thread. Intent creation and
     * package resolution are safe there; startActivity is posted to the main thread.
     * Returning false lets Lampa keep its built-in HTML5 player when the URL is not
     * eligible or no installed application accepts the video MIME type.
     */
    @JavascriptInterface
    fun openExternalPlayer(rawUrl: String?, rawData: String?): Boolean {
        val parsedUri = rawUrl?.let(::safeVideoUri) ?: run {
            LampacRuntimeState.appendLog(
                "Внешний плеер: Android отклонил URL — поддерживаются только сетевые HTTP(S)/RTSP/RTMP-ссылки."
            )
            return false
        }
        val routedUrl = routeExternalMediaUrl(parsedUri.toString(), ExternalMediaProxy.port)
            ?: if (ExternalMediaProxy.start()) {
                routeExternalMediaUrl(parsedUri.toString(), ExternalMediaProxy.port)
            } else {
                null
            }
        val uri = routedUrl?.let { Uri.parse(it) } ?: run {
            mainHandler.post {
                Toast.makeText(
                    context,
                    "Не удалось запустить прокси внешнего плеера. Перезапустите Lampac.",
                    Toast.LENGTH_LONG
                ).show()
            }
            return false
        }
        val payload = runCatching {
            JSONObject(rawData.orEmpty().ifBlank { "{}" })
        }.getOrDefault(JSONObject())
        val title = payload.optString("title").takeIf { it.isNotBlank() } ?: "Видео"
        val playlistUris = ArrayList<Uri>()
        val playlistTitles = ArrayList<String>()
        val playlistTimelines = ArrayList<JSONObject?>()
        val playlistSourceIndices = ArrayList<Int>()
        payload.optJSONArray("playlist")?.let { playlist ->
            for (index in 0 until playlist.length()) {
                val item = playlist.optJSONObject(index) ?: continue
                val itemUri = safeVideoUri(item.optString("url"))
                    ?.let { parsed ->
                        routeExternalMediaUrl(parsed.toString(), ExternalMediaProxy.port)?.let { Uri.parse(it) }
                    }
                    ?: continue
                playlistUris += itemUri
                playlistSourceIndices += index
                playlistTitles += item.optString("title").takeIf { it.isNotBlank() }
                    ?: "Видео " + playlistUris.size
                playlistTimelines += item.optJSONObject("timeline")?.let { JSONObject(it.toString()) }
            }
        }
        // Lampa identifies the selected file before URL routing. Use that source
        // index first; comparing routed Uri values alone can fail when a stream is
        // rewritten from preload to play or moved behind the local media relay.
        val sourceCurrentIndex = payload.optInt("currentIndex", -1)
        val indexedCurrentItem = playlistSourceIndices.indexOf(sourceCurrentIndex)
        val urlCurrentIndex = playlistUris.indexOfFirst { it == uri }
        val playlistCurrentIndex = when {
            indexedCurrentItem >= 0 -> indexedCurrentItem
            urlCurrentIndex >= 0 -> urlCurrentIndex
            else -> 0
        }
        val payloadTimeline = payload.optJSONObject("timeline")
        val selectedPlaylistTimeline = playlistTimelines.getOrNull(playlistCurrentIndex)
        val payloadHasResumeData = payloadTimeline != null && (
            payloadTimeline.optDouble("time", 0.0) > 0.0 ||
                payloadTimeline.optDouble("percent", 0.0) > 0.0
            )
        val currentTimeline = when {
            payloadHasResumeData -> payloadTimeline
            selectedPlaylistTimeline != null -> selectedPlaylistTimeline
            else -> payloadTimeline
        }
        val timelineHasSavedProgress = currentTimeline?.let {
            it.optDouble("time", 0.0) > 0.0 || it.optDouble("percent", 0.0) > 0.0
        } == true
        val timelinePosition = ExternalPlaybackProgress.resumePositionMillis(currentTimeline)
            .takeIf { it > 0L }
            ?: if (timelineHasSavedProgress) {
                0L
            } else {
                payload.optDouble("position", 0.0)
                    .takeIf { it.isFinite() && it > 0.0 }
                    ?.let { (it * 1000.0).toLong() }
                    ?: 0L
            }
        if (playlistUris.size > 1) {
            LampacRuntimeState.appendLog(
                "Внешний плеер: очередь серий — ${playlistUris.size}, " +
                    "стартовая серия ${playlistCurrentIndex + 1}."
            )
        }
        val sessionItems = JSONArray()
        if (playlistUris.isNotEmpty()) {
            playlistUris.forEachIndexed { index, itemUri ->
                val item = JSONObject().put("url", itemUri.toString())
                playlistTimelines.getOrNull(index)?.let { item.put("timeline", it) }
                sessionItems.put(item)
            }
        } else {
            val item = JSONObject().put("url", uri.toString())
            payload.optJSONObject("timeline")?.let { item.put("timeline", JSONObject(it.toString())) }
            sessionItems.put(item)
        }
        val sessionJson = JSONObject()
            .put("currentIndex", playlistCurrentIndex)
            .put("items", sessionItems)
            .toString()

        val playerIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra("return_result", true)
            // Some Android players inspect EXTRA_STREAM in addition to Intent.data.
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, title)
            putExtra("title", title)

            payload.optJSONObject("headers")?.let { headersObject ->
                val headers = ArrayList<String>()
                val keys = headersObject.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key.equals("content-length", ignoreCase = true)) continue
                    headers += key
                    headers += headersObject.optString(key)
                }
                if (headers.isNotEmpty()) {
                    // Common convention used by Android video players such as MX Player.
                    putExtra("headers", headers.toTypedArray())
                }
            }

            if (timelinePosition > 0L) {
                putExtra("position", timelinePosition)
            }

            if (playlistUris.size > 1) {
                // Official MX Player playlist contract used by Lampa Android.
                putExtra("video_list", playlistUris.toTypedArray())
                putExtra("video_list.name", playlistTitles.toTypedArray())
                putExtra("video_list_is_explicit", true)

                // Retain the legacy ExoPlayer demo contract.
                putExtra("media_uris", playlistUris.map(Uri::toString).toTypedArray())
                putExtra("media_titles", playlistTitles.toTypedArray())
                putExtra("start_index", playlistCurrentIndex)
            }

            payload.optJSONArray("subtitles")?.let { subtitles ->
                val subtitleUrls = ArrayList<String>()
                val subtitleLabels = ArrayList<String>()
                for (index in 0 until subtitles.length()) {
                    val item = subtitles.optJSONObject(index) ?: continue
                    val subtitleUrl = safeVideoUri(item.optString("url")) ?: continue
                    subtitleUrls += subtitleUrl.toString()
                    subtitleLabels += item.optString("label").takeIf { it.isNotBlank() }
                        ?: "Субтитры ${subtitleUrls.size}"
                }
                if (subtitleUrls.isNotEmpty()) {
                    putExtra("subtitle_uris", subtitleUrls.toTypedArray())
                    putExtra("subtitle_labels", subtitleLabels.toTypedArray())
                    putExtra("subtitle_uri", subtitleUrls.first())
                }
            }
        }

        val handlers = runCatching {
            context.packageManager.queryIntentActivities(playerIntent, 0)
        }.getOrDefault(emptyList())

        // MX Player exposes playback progress through its Activity Result API.
        // Use the official ActivityScreen component and return_result contract.
        val mxIntents = handlers.mapNotNull { handler ->
            val packageName = handler.activityInfo.packageName
            if (!packageName.startsWith("com.mxtech.videoplayer.")) return@mapNotNull null
            runCatching {
                Intent(Intent.ACTION_VIEW).apply {
                    component = ComponentName(packageName, "$packageName.ActivityScreen")
                    setDataAndType(uri, "video/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_TITLE, title)
                    putExtra("title", title)
                    putExtra("sticky", false)
                    putExtra("return_result", true)
                    if (timelinePosition > 0L) putExtra("position", timelinePosition.toInt())
                    payload.optJSONObject("headers")?.let { headersObject ->
                        val headers = ArrayList<String>()
                        val keys = headersObject.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (!key.equals("content-length", ignoreCase = true)) {
                                headers += key
                                headers += headersObject.optString(key)
                            }
                        }
                        if (headers.isNotEmpty()) putExtra("headers", headers.toTypedArray())
                    }
                    if (playlistUris.size > 1) {
                        putExtra("video_list", playlistUris.toTypedArray())
                        putExtra("video_list.name", playlistTitles.toTypedArray())
                        putExtra("video_list_is_explicit", true)
                    }
                }
            }.getOrNull()
        }.distinctBy { it.component?.packageName }

        // Use ViMu's documented integration path for both single streams and
        // playlists. A generic video/* chooser intent does not set a target package
        // and omits ViMu-specific start/resume metadata.
        // Resolve ViMu from the generic video/* handlers first. Its playlist
        // integration switches the MIME type to application/vnd.gtvbox.filelist,
        // so querying PackageManager again with that specialized MIME can hide an
        // already-installed ViMu activity even though the official Lampa app found it.
        val availableVimuPackages = handlers.map { it.activityInfo.packageName }.toSet()
        val vimuIntents = listOf(
            "net.gtvbox.videoplayer",
            "net.gtvbox.vimuhd",
            "net.gtvbox.vimu"
        ).mapNotNull { packageName ->
            if (packageName !in availableVimuPackages) return@mapNotNull null
            runCatching {
                val versionCode = context.packageManager
                    .getPackageInfo(packageName, 0).longVersionCode
                val hasPlaylist = playlistUris.size > 1
                val firstItem = if (versionCode >= 799L) 0 else playlistCurrentIndex
                val selectedUrls = if (versionCode >= 799L) {
                    playlistUris
                } else {
                    playlistUris.drop(firstItem)
                }
                val selectedTitles = if (versionCode >= 799L) {
                    playlistTitles
                } else {
                    playlistTitles.drop(firstItem)
                }
                val vimuIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(
                        uri,
                        if (hasPlaylist) "application/vnd.gtvbox.filelist" else "video/*"
                    )
                    setPackage(packageName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra("title", title)
                    putExtra("forcename", title)
                    if (timelinePosition > 0L) {
                        putExtra("position", timelinePosition.toInt())
                        putExtra("startfrom", timelinePosition.toInt())
                    }
                    if (hasPlaylist) {
                        putStringArrayListExtra(
                            "asusfilelist",
                            ArrayList(selectedUrls.map(Uri::toString))
                        )
                        putStringArrayListExtra(
                            "asusnamelist",
                            ArrayList(selectedTitles)
                        )
                        if (versionCode >= 799L) putExtra("startindex", playlistCurrentIndex)
                        putExtra("return_result", true)
                    } else {
                        // ViMu displays this name in its infobar; this is also
                        // the official single-item API path (playlist-less video).
                        putExtra("forcename", title)
                        putExtra("return_result", true)
                        if (timelinePosition > 0L) putExtra("forceresume", true)
                    }
                    payload.optJSONObject("headers")?.let { headerObject ->
                        val headerPairs = ArrayList<String>()
                        val keys = headerObject.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (!key.equals("content-length", ignoreCase = true)) {
                                headerPairs += key
                                headerPairs += headerObject.optString(key)
                            }
                        }
                        if (headerPairs.isNotEmpty()) {
                            putExtra("headers", headerPairs.toTypedArray())
                        }
                    }
                }
                vimuIntent
            }.getOrNull()
        }
        // Just+ Player uses a nested Bundle playlist. Its beta builds may carry
        // a package suffix, so match the package prefixes just like official Lampa.
        val justPlusIntents = handlers
            .filter { handler ->
                val packageName = handler.activityInfo.packageName.lowercase()
                packageName.startsWith("com.justplus.player") ||
                    packageName.startsWith("com.lampaua.player") ||
                    packageName.startsWith("com.syntex.player")
            }
            .map { handler ->
                val packageName = handler.activityInfo.packageName
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/*")
                    setPackage(packageName)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(Intent.EXTRA_TITLE, title)
                    putExtra("title", title)
                    putExtra("playlist", android.os.Bundle().apply {
                        putString("title", title)
                        putInt("start_index", playlistCurrentIndex)
                        putParcelableArray(
                            "items",
                            playlistUris.mapIndexed { index, itemUri ->
                                android.os.Bundle().apply {
                                    putString("uri", itemUri.toString())
                                    putString(
                                        "episode_title",
                                        playlistTitles.getOrNull(index) ?: "Серия ${index + 1}"
                                    )
                                    val saved = playlistTimelines.getOrNull(index)
                                    val positionSeconds = if (index == playlistCurrentIndex) {
                                        timelinePosition / 1000L
                                    } else {
                                        saved?.let {
                                            val percent = it.optDouble("percent", 0.0)
                                            if (percent >= 0.0 && percent < 90.0) {
                                                ExternalPlaybackProgress.resumePositionMillis(it) / 1000L
                                            } else 0L
                                        } ?: 0L
                                    }
                                    if (positionSeconds > 0L) {
                                        putInt("position_sec", positionSeconds.toInt())
                                    }
                                }
                            }.toTypedArray()
                        )
                        payload.optJSONObject("headers")?.let { headerObject ->
                            val pairs = ArrayList<String>()
                            val keys = headerObject.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                if (!key.equals("content-length", ignoreCase = true)) {
                                    pairs += key
                                    pairs += headerObject.optString(key)
                                }
                            }
                            if (pairs.isNotEmpty()) putStringArray("headers", pairs.toTypedArray())
                        }
                    })
                }
            }

        // Additional playlist contracts supported by official Lampa Android:
        // DDD Player accepts Parcelable Uri[]; UPlayer accepts videoList/titleList;
        // Media3 v3 expects indexed uri_N/title_N extras instead of the legacy arrays.
        val dddIntents = if (playlistUris.size > 1) {
            listOf("top.rootu.dddplayer").mapNotNull { packageName ->
                runCatching {
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "video/*")
                        setPackage(packageName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        putExtra(Intent.EXTRA_TITLE, title)
                        putExtra("title", title)
                        putExtra("return_result", true)
                        if (timelinePosition > 0L) putExtra("position", timelinePosition.toInt())
                        putExtra("video_list", playlistUris.toTypedArray())
                        putStringArrayListExtra("video_list.name", ArrayList(playlistTitles))
                        putStringArrayListExtra(
                            "video_list.filename",
                            ArrayList(playlistUris.map { it.lastPathSegment.orEmpty() })
                        )
                    }.takeIf {
                        context.packageManager.queryIntentActivities(it, 0).isNotEmpty()
                    }
                }.getOrNull()
            }
        } else emptyList()

        val uplayerIntents = if (playlistUris.size > 1) {
            listOf(
                "com.uapplication.uplayer",
                "com.uapplication.uplayer.beta"
            ).mapNotNull { packageName ->
                runCatching {
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "video/*")
                        setPackage(packageName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        putExtra(Intent.EXTRA_TITLE, title)
                        putExtra("title", title)
                        if (timelinePosition > 0L) putExtra("resume", timelinePosition)
                        putStringArrayListExtra(
                            "videoList",
                            ArrayList(playlistUris.map(Uri::toString))
                        )
                        putStringArrayListExtra("titleList", ArrayList(playlistTitles))
                        putExtra("playlistPosition", playlistCurrentIndex)
                        payload.optJSONObject("headers")?.let { headerObject ->
                            val pairs = ArrayList<String>()
                            val keys = headerObject.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                if (!key.equals("content-length", ignoreCase = true)) {
                                    pairs += key
                                    pairs += headerObject.optString(key)
                                }
                            }
                            if (pairs.isNotEmpty()) putExtra("headers", pairs.toTypedArray())
                        }
                    }.takeIf {
                        context.packageManager.queryIntentActivities(it, 0).isNotEmpty()
                    }
                }.getOrNull()
            }
        } else emptyList()

        val media3Intents = handlers
            .filter {
                it.activityInfo.packageName == "androidx.media3.demo.main" ||
                    it.activityInfo.packageName == "com.google.android.exoplayer2.demo"
            }
            .map { handler ->
                val packageName = handler.activityInfo.packageName
                Intent(playerIntent).apply {
                    setPackage(packageName)
                    if (packageName == "androidx.media3.demo.main" && playlistUris.size > 1) {
                        playlistUris.forEachIndexed { index, itemUri ->
                            putExtra("uri_$index", itemUri.toString())
                            putExtra(
                                "title_$index",
                                playlistTitles.getOrNull(index) ?: "Серия ${index + 1}"
                            )
                        }
                    }
                }
            }

        // Preserve a selected default when it supports episode queues. For a series,
        // do not silently pick a generic app (for example VLC) that only receives one URL:
        // prefer a player with a documented playlist API and keep playback one-touch.
        val playlistPlayerIntents = (justPlusIntents + vimuIntents + mxIntents +
            dddIntents + uplayerIntents + media3Intents)
            .distinctBy { it.component?.packageName ?: it.getPackage() }

        // Prefer a queue-aware external player when available. If the device only has
        // generic video/* apps, still honor Lampa's explicit Android choice: open the
        // current episode through the Android resolver instead of silently switching
        // to Lampa's WebView player. Such a generic app may not support next/previous.
        val playlistQueueUnavailable = playlistUris.size > 1 && playlistPlayerIntents.isEmpty()
        if (playlistQueueUnavailable) {
            LampacRuntimeState.appendLog(
                "Внешний плеер: нет приложения с API очереди серий; открываем текущую серию через Android chooser."
            )
            mainHandler.post {
                Toast.makeText(
                    context,
                    "Внешний плеер: переключение серий зависит от выбранного приложения",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        val playlistDeferred = payload.optBoolean("playlistDeferred", false)
        if (playlistDeferred) {
            LampacRuntimeState.appendLog(
                "Внешний плеер: источник передал отложенные URL серий; запускаем текущую серию отдельно."
            )
            mainHandler.post {
                Toast.makeText(
                    context,
                    "Источник не передал очередь серий. Запускается текущая серия.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        val availablePackages = (
            handlers.map { it.activityInfo.packageName } +
                playlistPlayerIntents.mapNotNull { it.component?.packageName ?: it.getPackage() }
            ).toSet()
        // Package-visibility queries are not authoritative for launching ACTION_VIEW.
        // If the package manager returned no known apps, still let Android's chooser
        // resolve the video intent instead of silently falling back into Lampa.
        val noKnownHandlers = handlers.isEmpty() && playlistPlayerIntents.isEmpty()
        if (noKnownHandlers) {
            LampacRuntimeState.appendLog(
                "Внешний плеер: PackageManager не перечислил video/*-приложения; передаю ссылку системному chooser Android."
            )
        }

        val resolvedActivity = runCatching {
            context.packageManager.resolveActivity(
                playerIntent,
                PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo
        }.getOrNull()
        val isSystemResolver = resolvedActivity?.let { activity ->
            activity.name.contains("ResolverActivity", ignoreCase = true) ||
                activity.name.contains("ChooserActivity", ignoreCase = true) ||
                activity.packageName.contains("intentresolver", ignoreCase = true) ||
                activity.packageName == "com.android.internal.app"
        } == true
        val preferredPackage = resolvedActivity?.packageName?.takeIf {
            !isSystemResolver && it in availablePackages
        }
        val queueIntentForPreferred = preferredPackage?.let { packageName ->
            playlistPlayerIntents.firstOrNull {
                (it.component?.packageName ?: it.getPackage()) == packageName
            }
        }
        val firstQueueIntent = playlistPlayerIntents.firstOrNull()
        val fallbackPackage = preferredPackage
            ?: handlers.firstOrNull()?.activityInfo?.packageName
            ?: playlistPlayerIntents.firstNotNullOfOrNull {
                it.component?.packageName ?: it.getPackage()
            }
        val selectedIntent = when {
            // Trust Android's resolver even when PackageManager visibility returned no entries.
            noKnownHandlers -> Intent.createChooser(playerIntent, "Выберите видеоплеер")
            // A URL-producing callback cannot be serialized by the Android shell;
            // the JS bridge marks this as a single-current-episode handoff.
            playlistDeferred -> Intent.createChooser(playerIntent, "Выберите видеоплеер")
            playlistUris.size > 1 && playlistQueueUnavailable ->
                Intent.createChooser(playerIntent, "Выберите видеоплеер")
            playlistUris.size > 1 -> queueIntentForPreferred ?: firstQueueIntent
            else -> queueIntentForPreferred
                ?: fallbackPackage?.let { packageName ->
                    playlistPlayerIntents.firstOrNull {
                        (it.component?.packageName ?: it.getPackage()) == packageName
                    } ?: Intent(playerIntent).apply { setPackage(packageName) }
                }
                ?: firstQueueIntent
        }
        if (selectedIntent == null) return false
        val isSystemChooser = selectedIntent.action == Intent.ACTION_CHOOSER
        val selectedPackage = selectedIntent.component?.packageName
            ?: selectedIntent.getPackage()
            ?: fallbackPackage

        if (playlistUris.size > 1) {
            LampacRuntimeState.appendLog(
                "Внешний плеер: передано серий — ${playlistUris.size}, " +
                    "текущая серия — ${playlistCurrentIndex + 1}."
            )
        } else {
            LampacRuntimeState.appendLog(
                "Внешний плеер: Lampa передала одну ссылку; список серий не обнаружен."
            )
        }
        LampacRuntimeState.appendLog(
            if (isSystemChooser) {
                "Внешний плеер: открываю системный выбор приложения video/*."
            } else {
                "Внешний плеер: запускаю " + (selectedPackage ?: "совместимое приложение") +
                    " без меню выбора."
            }
        )
        mainHandler.post {
            try {
                onLaunchExternalPlayer(selectedIntent, sessionJson)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(
                    context,
                    "Не найдено приложение для воспроизведения видео",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(
                    context,
                    "Не удалось открыть внешний видеоплеер",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        return true
    }

    @JavascriptInterface
    fun clearDefaultPlayer() = Unit

    @JavascriptInterface
    fun getAdvertisingId(): String = ""

    private fun openExternalLink(raw: String?) {
        val uri = raw?.let(::safeExternalUri) ?: return
        mainHandler.post { openExternal(context, uri) }
    }
}

private fun Intent.longExtraCompat(name: String): Long =
    when (val value = extras?.get(name)) {
        is Long -> value
        is Int -> value.toLong()
        is Short -> value.toLong()
        is Byte -> value.toLong()
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        else -> 0L
    }

/**
 * Applies external-player results to Lampa's own Timeline records and source
 * callbacks. The original JavaScript object is retained in the WebView so
 * episode callback functions are not lost when its data is sent to Android.
 */
private fun buildExternalPlaybackResultJavascript(report: JSONObject): String =
    EXTERNAL_PLAYBACK_RESULT_SCRIPT.replace("__REPORT_JSON__", report.toString())

private const val EXTERNAL_PLAYBACK_RESULT_SCRIPT = """
    (function (result) {
        var data = window.__lampaAndroidExternalPlaybackData;
        if (!data) return;

        var items = Array.isArray(data.playlist) && data.playlist.length
            ? data.playlist
            : [data];
        var lampa = window.Lampa;
        var timelineApi = lampa && lampa.Timeline;
        var completed = result.completedIndices || [];
        var opened = result.openedIndices || [];

        function itemAt(index) {
            return items[index] || null;
        }

        function updateTimeline(index, isCompleted) {
            var item = itemAt(index);
            if (!item) return;

            var timeline = item.timeline ||
                (index === Number(result.startIndex) ? data.timeline : null);
            if (!timeline || typeof timeline.hash === 'undefined' ||
                String(timeline.hash) === '0' || !timelineApi ||
                typeof timelineApi.update !== 'function') return;

            var duration = isCompleted
                ? (Number(timeline.duration) || 0)
                : (index === result.index
                    ? Number(result.duration) || Number(timeline.duration) || 0
                    : Number(timeline.duration) || 0);
            var time = isCompleted
                ? duration
                : (index === result.index ? Number(result.time) || 0 : Number(timeline.time) || 0);
            var percent = isCompleted
                ? 100
                : (index === result.index ? Number(result.percent) || 0 : Number(timeline.percent) || 0);

            timelineApi.update({
                hash: timeline.hash,
                percent: percent,
                time: time,
                duration: duration,
                profile: timeline.profile,
                card: timeline.card,
                season: timeline.season,
                episode: timeline.episode
            });
        }

        completed.forEach(function (index) {
            updateTimeline(Number(index), true);
        });
        updateTimeline(Number(result.index), Boolean(result.ended));

        opened.forEach(function (index) {
            index = Number(index);
            var item = itemAt(index);
            var callback = item && item.callback;

            if (typeof callback !== 'function' && item && Array.isArray(data.playlist) &&
                lampa && lampa.PlayerPlaylist && typeof lampa.PlayerPlaylist.get === 'function') {
                var playerList = lampa.PlayerPlaylist.get() || [];
                for (var i = 0; i < playerList.length; i++) {
                    if (playerList[i] && playerList[i].url === item.url &&
                        typeof playerList[i].callback === 'function') {
                        callback = playerList[i].callback;
                        break;
                    }
                }
            }

            if (typeof callback === 'function') {
                try { callback(); } catch (error) {
                    console.warn('Lampa Android: episode viewed callback failed', error);
                }
            }
        });

        window.__lampaAndroidExternalPlaybackData = null;
    })(__REPORT_JSON__);
"""

private fun safeExternalUri(raw: String): Uri? = runCatching {
    val uri = Uri.parse(raw.trim())
    when (uri.scheme?.lowercase()) {
        "https" -> require(!uri.host.isNullOrBlank() && uri.userInfo == null)
        "magnet" -> require(
            uri.schemeSpecificPart.contains("urn:btih:", true) ||
                uri.schemeSpecificPart.contains("urn:btmh:", true)
        )
        else -> error("Unsupported external URI scheme")
    }
    uri
}.getOrNull()

/** Only network media URLs are forwarded to a third-party video application. */
private fun safeVideoUri(raw: String): Uri? = runCatching {
    val value = raw.trim()
    require(value.isNotEmpty() && value.length <= 16_384)
    val uri = Uri.parse(value)
    require(uri.userInfo == null)
    require(!uri.host.isNullOrBlank())
    require(uri.scheme?.lowercase() in setOf("http", "https", "rtsp", "rtmp"))
    uri
}.getOrNull()

private fun openExternal(context: Context, uri: Uri) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.onFailure {
        Toast.makeText(context, "Не удалось открыть внешнюю ссылку", Toast.LENGTH_LONG).show()
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private class LampaFullscreenChromeClient(
    private val activity: Activity
) : WebChromeClient() {
    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        val message = consoleMessage.message().orEmpty()
        val level = consoleMessage.messageLevel()
        val startupMessage = message.contains("LoadingProgress") ||
            message.contains("Loader", true) ||
            message.contains("appready", true)
        if (level == ConsoleMessage.MessageLevel.ERROR ||
            level == ConsoleMessage.MessageLevel.WARNING ||
            startupMessage
        ) {
            val source = consoleMessage.sourceId().substringAfterLast('/').take(90)
            LampacRuntimeState.appendLog(
                "Lampa JS ${level.name}: ${message.take(1200)} [$source:${consoleMessage.lineNumber()}]"
            )
        }
        return true
    }

    private var customView: View? = null
    private var customViewCallback: CustomViewCallback? = null
    private var previousSystemUiVisibility: Int = 0

    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        val fullscreenView = view ?: run {
            callback?.onCustomViewHidden()
            return
        }
        val decor = activity.window.decorView as? FrameLayout
        if (decor == null || customView != null) {
            callback?.onCustomViewHidden()
            return
        }

        previousSystemUiVisibility = decor.systemUiVisibility
        customView = fullscreenView
        customViewCallback = callback
        decor.addView(
            fullscreenView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        decor.systemUiVisibility = previousSystemUiVisibility or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        fullscreenView.requestFocus()
    }

    override fun onHideCustomView() {
        hideCustomView()
    }

    fun hideCustomView(): Boolean {
        val fullscreenView = customView ?: return false
        val decor = activity.window.decorView as? FrameLayout
        decor?.removeView(fullscreenView)
        decor?.systemUiVisibility = previousSystemUiVisibility
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        return true
    }
}
