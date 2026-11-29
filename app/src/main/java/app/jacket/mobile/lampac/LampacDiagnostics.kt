package app.jacket.mobile.lampac

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlin.system.measureTimeMillis

data class LampacDiagnosticResult(
    val title: String,
    val path: String,
    val available: Boolean,
    val httpCode: Int?,
    val elapsedMillis: Long,
    val details: String
)

/**
 * Read-only health checks for the private Lampac listener.
 * Request bodies are intentionally not exposed: some module endpoints can
 * contain tokens, cookies or other user-specific configuration.
 */
object LampacDiagnostics {
    private const val BASE_URL = LampacEmbeddedConfig.BASE_URL
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 4_000

    private val endpoints = listOf(
        "Lampac Core" to "/version?type=hash",
        "Плагин Online" to "/online.js",
        "GStreamer" to "/gst.js",
        "Chromium / Playwright" to "/api/chromium/ping",
        "JacRed API" to "/api/v1.0/conf",
        "Плагин TorrServer" to "/ts.js",
        "TorrServer UI" to "/ts/"
    )

    suspend fun runChecks(torrServerPort: Int = 9085): List<LampacDiagnosticResult> = coroutineScope {
        val routeChecks = endpoints.map { (title, path) ->
            async(Dispatchers.IO) { checkEndpoint(title, path) }
        }
        (routeChecks + async(Dispatchers.IO) { checkTorrServerProcess(torrServerPort) }).awaitAll()
    }

    private fun checkTorrServerProcess(port: Int): LampacDiagnosticResult {
        val startedAt = System.nanoTime()
        val available = runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
            }
            true
        }.getOrDefault(false)
        val elapsed = (System.nanoTime() - startedAt) / 1_000_000L
        return LampacDiagnosticResult(
            title = "Процесс TorrServer",
            path = "127.0.0.1:" + port,
            available = available,
            httpCode = null,
            elapsedMillis = elapsed,
            details = if (available) {
                "Порт открыт: TorrServer принимает TCP-подключения"
            } else {
                "Порт закрыт: дочерний TorrServer не запущен, завершился или использует другой порт"
            }
        )
    }

    private fun checkEndpoint(title: String, path: String): LampacDiagnosticResult {
        var code: Int? = null
        var elapsed = 0L
        var details = "Нет ответа"
        var available = false

        try {
            val connection = URL(BASE_URL + path).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("User-Agent", "Lampa-Android-Diagnostics/1.0")

            try {
                elapsed = measureTimeMillis {
                    code = connection.responseCode
                }
                val status = code ?: -1
                available = status in 200..399 || status == 401 || status == 403
                details = when {
                    status in 200..299 -> "Отвечает"
                    status == 401 || status == 403 -> "Маршрут существует, требуется авторизация"
                    status in 300..399 -> "Маршрут перенаправляет на другой адрес"
                    status == 404 -> "Маршрут не найден: модуль может быть выключен"
                    status in 500..599 && title == "TorrServer UI" ->
                        "HTTP 500: прокси Lampac не получил корректный ответ от TorrServer. Смотрите отдельную проверку процесса ниже."
                    status in 500..599 -> "Внутренняя ошибка сервера"
                    else -> "HTTP $status"
                }
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            details = when (error) {
                is java.net.ConnectException,
                is java.net.UnknownHostException -> "Lampac недоступен по локальному адресу"
                is java.net.SocketTimeoutException -> "Превышено время ожидания"
                else -> error.javaClass.simpleName
            }
        }

        return LampacDiagnosticResult(
            title = title,
            path = path,
            available = available,
            httpCode = code,
            elapsedMillis = elapsed,
            details = details
        )
    }
}
