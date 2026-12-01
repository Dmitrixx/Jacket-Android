package app.jacket.mobile.ui

import android.util.Base64
import android.webkit.WebView
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native HTTP methods expected by the upstream Lampa Android JavaScript runtime.
 *
 * Lampa calls httpReq(json, requestId), then calls getResp(requestId) from
 * Lampa.Android.httpCall(). Keeping this bridge in a superclass lets the
 * existing AndroidJS interface expose these methods without changing its
 * player/navigation API.
 */
internal class LampaNativeHttpBridge(
    private val webView: WebView
) {
    private val responses = ConcurrentHashMap<String, String>()
    private val defaultUserAgent = runCatching { webView.settings.userAgentString }.getOrNull()

    fun httpReq(requestJson: String, returnId: Int) {
        val request = runCatching { JSONObject(requestJson) }.getOrElse { error ->
            completeRequest(
                returnId,
                errorResponse(400, "Invalid request JSON: ${error.message ?: "unknown error"}"),
                "error"
            )
            return
        }

        try {
            HTTP_EXECUTOR.execute {
                val result = try {
                    val body = executeHttpRequest(request)
                    body to "complite"
                } catch (error: NativeHttpRequestException) {
                    errorResponse(error.statusCode, error.message ?: "request error") to "error"
                } catch (error: Exception) {
                    errorResponse(0, error.message ?: error.javaClass.simpleName) to "error"
                }

                completeRequest(returnId, result.first, result.second)
            }
        } catch (_: Exception) {
            completeRequest(
                returnId,
                errorResponse(503, "Native HTTP request queue is full"),
                "error"
            )
        }
    }

    fun getResp(requestId: String): String = responses.remove(requestId).orEmpty()

    fun supportsHttpBodyEncoding(encoding: String): Boolean =
        encoding.equals("base64", ignoreCase = true)

    private fun executeHttpRequest(request: JSONObject): String {
        val url = request.optString("url").trim()
        if (url.isEmpty()) {
            throw NativeHttpRequestException(400, "URL cannot be empty")
        }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            throw NativeHttpRequestException(400, "Invalid protocol; use http or https")
        }

        val rawData = request.opt("post_data")
        // Lampa.Reguest.native(..., false, options) uses false as its GET/no-body sentinel.
        // Do not serialize Boolean.FALSE as the string "false" and accidentally turn every
        // source lookup into POST (Lampac /lite/* routes accept GET).
        val hasData = hasNativeHttpRequestBody(request.has("post_data"), rawData)
        val bodyEncoding = request.optString("bodyEncoding").takeIf { it.isNotBlank() }
        if (bodyEncoding != null && !bodyEncoding.equals("base64", ignoreCase = true)) {
            throw NativeHttpRequestException(400, "Unsupported HTTP body encoding")
        }
        if (bodyEncoding != null && rawData !is String) {
            throw NativeHttpRequestException(400, "An encoded HTTP body must be a string")
        }

        val requestText = when {
            !hasData -> ""
            rawData is JSONObject || rawData is JSONArray -> rawData.toString()
            else -> rawData.toString()
        }
        val requestBytes = try {
            if (bodyEncoding.equals("base64", ignoreCase = true)) {
                Base64.decode(requestText, Base64.DEFAULT)
            } else {
                requestText.toByteArray(StandardCharsets.UTF_8)
            }
        } catch (_: IllegalArgumentException) {
            throw NativeHttpRequestException(400, "Invalid Base64 HTTP body")
        }

        val methodCandidates = listOf(
            request.optString("method").trim().uppercase(Locale.ROOT),
            request.optString("type").trim().uppercase(Locale.ROOT)
        )
        val allowedMethods = setOf("DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT")
        val method = methodCandidates.firstOrNull { it in allowedMethods }
            ?: if (requestText.isEmpty()) "GET" else "POST"

        val headers = request.optJSONObject("headers")
        val headerBuilder = okhttp3.Headers.Builder()
        if (headers != null) {
            val keys = headers.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.equals("content-length", ignoreCase = true)) continue
                val value = headers.optString(key)
                if (value.isNotEmpty()) {
                    runCatching { headerBuilder.set(key, value) }
                }
            }
        }

        if (headerBuilder.build()["User-Agent"].isNullOrBlank()) {
            val userAgent = defaultUserAgent
            if (!userAgent.isNullOrBlank()) {
                runCatching { headerBuilder.set("User-Agent", userAgent) }
            }
        }

        var contentType = request.optString("contentType").trim()
        if (contentType.isEmpty()) {
            contentType = when {
                bodyEncoding != null -> "application/octet-stream"
                rawData is JSONObject || rawData is JSONArray -> "application/json"
                rawData is String && looksLikeJson(rawData) -> "application/json"
                hasData -> "application/x-www-form-urlencoded"
                else -> ""
            }
        }
        if ((requestBytes.isNotEmpty() || bodyEncoding != null) &&
            headerBuilder.build()["Content-Type"].isNullOrBlank() &&
            contentType.isNotBlank()
        ) {
            runCatching { headerBuilder.set("Content-Type", contentType) }
        }

        val timeoutMillis = request.optInt("timeout", 15_000)
            .coerceIn(1_000, 120_000)
            .toLong()
        val disableHttp2 = request.optBoolean("disableH2", false)
        val clientBuilder = BASE_CLIENT.newBuilder()
            .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        if (disableHttp2) {
            clientBuilder.protocols(listOf(Protocol.HTTP_1_1))
        }

        val finalHeaders = headerBuilder.build()
        val mediaType = finalHeaders["Content-Type"]?.toMediaTypeOrNull()
        val requestBody = if (
            method != "GET" && method != "HEAD" &&
            (requestBytes.isNotEmpty() || method == "POST" || method == "PUT" || method == "PATCH")
        ) {
            requestBytes.toRequestBody(mediaType)
        } else {
            null
        }

        val nativeRequest = try {
            Request.Builder()
                .url(url)
                .headers(finalHeaders)
                .method(method, requestBody)
                .build()
        } catch (error: Exception) {
            throw NativeHttpRequestException(400, error.message ?: "Invalid HTTP request")
        }

        val returnHeaders = request.optBoolean("returnHeaders", false)
        val dataType = request.optString("dataType")
        try {
            clientBuilder.build().newCall(nativeRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    throw NativeHttpRequestException(
                        response.code,
                        "Invalid response from server: ${response.code} ${response.message}; " +
                            "method=$method; Allow=${response.header("Allow") ?: "-"}; " +
                            "Server=${response.header("Server") ?: "-"}"
                    )
                }

                val responseJson = JSONObject()
                responseJson.put("headers", responseHeadersJson(response.headers))
                responseJson.put("currentUrl", response.request.url.toString())

                val responseBody = response.body
                val contentLength = responseBody?.contentLength() ?: 0L
                val bytes = if (contentLength > MAX_RESPONSE_BYTES) {
                    null
                } else {
                    responseBody?.byteStream()?.use(::readBoundedResponse) ?: ByteArray(0)
                }

                val bodyText = when {
                    bytes == null -> "[Response too large, skipped]"
                    dataType.equals("base64", ignoreCase = true) ->
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    else -> String(
                        bytes,
                        responseCharset(responseBody?.contentType()?.toString())
                    )
                }
                responseJson.put("body", bodyText)
                if (bytes != null && dataType.equals("base64", ignoreCase = true)) {
                    responseJson.put("encoding", "base64")
                }

                return if (returnHeaders) responseJson.toString()
                else responseJson.optString("body", "")
            }
        } catch (error: NativeHttpRequestException) {
            throw error
        } catch (error: Exception) {
            throw NativeHttpRequestException(0, error.message ?: error.javaClass.simpleName)
        }
    }

    private fun responseHeadersJson(headers: okhttp3.Headers): JSONObject {
        val result = JSONObject()
        for (index in 0 until headers.size) {
            val name = headers.name(index).lowercase(Locale.ROOT)
            val value = headers.value(index)
            if (name == "set-cookie") {
                val values = result.optJSONArray(name) ?: JSONArray().also { result.put(name, it) }
                values.put(value)
            } else if (result.has(name)) {
                result.put(name, result.optString(name) + ", " + value)
            } else {
                result.put(name, value)
            }
        }
        return result
    }

    private fun responseCharset(contentType: String?): Charset {
        val charsetName = Regex("(?i)charset\\s*=\\s*[\"']?([^\"';\\s]+)")
            .find(contentType.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
        return runCatching {
            if (charsetName.isNullOrBlank()) StandardCharsets.UTF_8
            else Charset.forName(charsetName)
        }.getOrDefault(StandardCharsets.UTF_8)
    }

    private fun readBoundedResponse(input: InputStream): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total.toLong() > MAX_RESPONSE_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun looksLikeJson(value: String): Boolean =
        runCatching { JSONObject(value) }.isSuccess ||
            runCatching { JSONArray(value) }.isSuccess

    private fun errorResponse(statusCode: Int, message: String): String =
        JSONObject()
            .put("status", statusCode)
            .put("message", "request error: $message")
            .toString()

    private fun completeRequest(returnId: Int, response: String, state: String) {
        responses[returnId.toString()] = response
        if (responses.size > MAX_PENDING_RESPONSES) {
            val oldestKey = responses.keys.firstOrNull()
            if (oldestKey != null && oldestKey != returnId.toString()) {
                responses.remove(oldestKey)
            }
        }

        val script =
            "if (window.Lampa && window.Lampa.Android && " +
                "typeof window.Lampa.Android.httpCall === 'function') {" +
                "window.Lampa.Android.httpCall($returnId, ${JSONObject.quote(state)});" +
                "}"
        runCatching {
            webView.post {
                runCatching { webView.evaluateJavascript(script, null) }
            }
        }
    }

    private class NativeHttpRequestException(
        val statusCode: Int,
        message: String
    ) : IOException(message)

    private companion object {
        private const val MAX_RESPONSE_BYTES = 2L * 1024L * 1024L
        private const val MAX_PENDING_RESPONSES = 128

        private val BASE_CLIENT = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        private val THREAD_COUNTER = AtomicInteger(0)
        private val HTTP_EXECUTOR = ThreadPoolExecutor(
            2,
            4,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(64),
            ThreadFactory { runnable ->
                Thread(runnable, "Lampa-native-http-${THREAD_COUNTER.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy()
        )
    }
}


/** Returns whether Lampa supplied an actual HTTP body rather than its false/empty sentinel. */
internal fun hasNativeHttpRequestBody(hasPostData: Boolean, rawData: Any?): Boolean =
    hasPostData && rawData != null && rawData != JSONObject.NULL && rawData != false
