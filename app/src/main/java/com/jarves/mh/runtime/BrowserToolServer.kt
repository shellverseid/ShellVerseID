package com.jarves.mh.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * Lightweight agent browser: an offscreen Android WebView exposed to the
 * sandbox agents through a loopback-only, token-authenticated HTTP bridge.
 * The stdio MCP shim (assets/browser/browser-mcp.cjs) forwards tool calls
 * here, so no extra browser engine ships in the APK.
 */
internal class BrowserToolServer(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    val url: String = "http://127.0.0.1:${server.localPort}"
    val authToken: String get() = token

    @Volatile private var webView: WebView? = null
    @Volatile private var pageFinished: CountDownLatch? = null
    @Volatile private var lastError: String? = null
    private val operationLock = Any()

    fun start(): BrowserToolServer = apply {
        Thread({ acceptLoop() }, "mh-browser-bridge").apply { isDaemon = true; start() }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        main.post {
            webView?.let { view ->
                runCatching { view.stopLoading(); view.destroy() }
            }
            webView = null
        }
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            Thread({ socket.use(::handle) }, "mh-browser-request").apply { isDaemon = true; start() }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val split = line.indexOf(':')
            if (split > 0) headers[line.substring(0, split).lowercase()] = line.substring(split + 1).trim()
        }
        val output = BufferedOutputStream(socket.getOutputStream())
        val supplied = headers["x-browser-token"].orEmpty()
        if (!MessageDigest.isEqual(supplied.toByteArray(), token.toByteArray())) {
            writeJson(output, 401, JSONObject().put("error", "Missing or invalid browser token."))
            return
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..MAX_REQUEST_BYTES) {
            writeJson(output, 413, JSONObject().put("error", "Request body is too large."))
            return
        }
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
        if (path != "/browser") {
            writeJson(output, 404, JSONObject().put("error", "Unsupported browser endpoint."))
            return
        }
        val result = runCatching {
            synchronized(operationLock) { dispatch(JSONObject(body.decodeToString())) }
        }
        result.onSuccess { writeJson(output, 200, it) }
            .onFailure { writeJson(output, 200, JSONObject().put("error", it.message ?: "Browser operation failed.")) }
    }

    private fun dispatch(request: JSONObject): JSONObject = when (val action = request.optString("action")) {
        "open" -> open(request.optString("url"))
        "read" -> read(request.optInt("maxChars", DEFAULT_TEXT_CHARS))
        "click" -> click(request.optString("text"), request.optString("selector"))
        "fill" -> fill(
            request.optString("selector"), request.optString("label"),
            request.optString("text"), request.optBoolean("submit", false),
        )
        "screenshot" -> screenshot()
        else -> JSONObject().put("error", "Unknown browser action: $action")
    }

    private fun open(rawUrl: String): JSONObject {
        val target = normalizeBrowserUrl(rawUrl)
            ?: return JSONObject().put("error", "Only http and https URLs can be opened.")
        val view = ensureWebView()
        val latch = CountDownLatch(1)
        pageFinished = latch
        lastError = null
        main.post { view.loadUrl(target) }
        val finished = latch.await(PAGE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        Thread.sleep(SETTLE_MS)
        val page = read(DEFAULT_TEXT_CHARS)
        page.put("loaded", finished)
        lastError?.let { page.put("loadError", it) }
        return page
    }

    private fun read(maxChars: Int): JSONObject {
        val view = webView ?: return JSONObject().put("error", "No page is open yet. Use browser_open first.")
        val limit = maxChars.coerceIn(500, MAX_TEXT_CHARS)
        val script = """
            (function() {
              var text = (document.body && document.body.innerText) || '';
              var links = Array.prototype.slice.call(document.querySelectorAll('a[href]'), 0, 40)
                .map(function(a) { return (a.innerText || '').trim().slice(0, 80) + ' -> ' + a.href; })
                .filter(function(s) { return s.length > 4; });
              return JSON.stringify({ title: document.title || '', url: location.href,
                text: text.slice(0, $limit), links: links });
            })()
        """.trimIndent()
        val raw = evaluate(view, script)
            ?: return JSONObject().put("error", "The page did not return readable text.")
        return runCatching { JSONObject(raw) }
            .getOrElse { JSONObject().put("error", "The page returned unreadable text.") }
    }

    private fun click(text: String, selector: String): JSONObject {
        val view = webView ?: return JSONObject().put("error", "No page is open yet. Use browser_open first.")
        if (text.isBlank() && selector.isBlank()) {
            return JSONObject().put("error", "Provide the visible text or a CSS selector to click.")
        }
        val latch = CountDownLatch(1)
        pageFinished = latch
        val script = """
            (function() {
              var el = null;
              var selector = ${JSONObject.quote(selector)};
              var wanted = ${JSONObject.quote(text)}.trim().toLowerCase();
              if (selector) el = document.querySelector(selector);
              if (!el && wanted) {
                var candidates = document.querySelectorAll('a, button, [role="button"], input[type="submit"], input[type="button"]');
                for (var i = 0; i < candidates.length; i++) {
                  var label = (candidates[i].innerText || candidates[i].value || '').trim().toLowerCase();
                  if (label === wanted) { el = candidates[i]; break; }
                  if (!el && label.indexOf(wanted) >= 0) el = candidates[i];
                }
              }
              if (!el) return JSON.stringify({ error: 'No matching clickable element was found.' });
              el.scrollIntoView({ block: 'center' });
              el.click();
              return JSON.stringify({ clicked: (el.innerText || el.value || el.tagName).trim().slice(0, 120) });
            })()
        """.trimIndent()
        val raw = evaluate(view, script)
            ?: return JSONObject().put("error", "The click did not complete.")
        val result = runCatching { JSONObject(raw) }.getOrElse {
            return JSONObject().put("error", "The click returned an unreadable result.")
        }
        if (result.has("error")) return result
        latch.await(CLICK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        Thread.sleep(SETTLE_MS)
        val page = read(DEFAULT_TEXT_CHARS)
        page.put("clicked", result.optString("clicked"))
        return page
    }

    private fun fill(selector: String, label: String, text: String, submit: Boolean): JSONObject {
        val view = webView ?: return JSONObject().put("error", "No page is open yet. Use browser_open first.")
        if (selector.isBlank() && label.isBlank()) {
            return JSONObject().put("error", "Provide a CSS selector or the field label/placeholder.")
        }
        val latch = CountDownLatch(1)
        pageFinished = latch
        val script = """
            (function() {
              var el = null;
              var selector = ${JSONObject.quote(selector)};
              var wanted = ${JSONObject.quote(label)}.trim().toLowerCase();
              if (selector) el = document.querySelector(selector);
              if (!el && wanted) {
                var fields = document.querySelectorAll('input, textarea, select');
                for (var i = 0; i < fields.length; i++) {
                  var f = fields[i];
                  var hints = [f.placeholder, f.name, f.id, f.getAttribute('aria-label')].join(' ').toLowerCase();
                  if (hints.indexOf(wanted) >= 0) { el = f; break; }
                }
              }
              if (!el) return JSON.stringify({ error: 'No matching form field was found.' });
              el.scrollIntoView({ block: 'center' });
              el.focus();
              var setter = Object.getOwnPropertyDescriptor(
                el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value');
              if (setter && setter.set) setter.set.call(el, ${JSONObject.quote(text)});
              else el.value = ${JSONObject.quote(text)};
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
              if ($submit) {
                if (el.form) el.form.requestSubmit ? el.form.requestSubmit() : el.form.submit();
                else el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
              }
              return JSON.stringify({ filled: el.name || el.id || el.placeholder || el.tagName });
            })()
        """.trimIndent()
        val raw = evaluate(view, script)
            ?: return JSONObject().put("error", "Filling the field did not complete.")
        val result = runCatching { JSONObject(raw) }.getOrElse {
            return JSONObject().put("error", "Filling the field returned an unreadable result.")
        }
        if (result.has("error")) return result
        if (submit) {
            latch.await(CLICK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            Thread.sleep(SETTLE_MS)
            val page = read(DEFAULT_TEXT_CHARS)
            page.put("filled", result.optString("filled"))
            return page
        }
        return result.put("url", currentUrl(view))
    }

    private fun screenshot(): JSONObject {
        val view = webView ?: return JSONObject().put("error", "No page is open yet. Use browser_open first.")
        val latch = CountDownLatch(1)
        var encoded: String? = null
        main.post {
            runCatching {
                val bitmap = Bitmap.createBitmap(VIEW_WIDTH, VIEW_HEIGHT, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                val bytes = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 70, bytes)
                bitmap.recycle()
                encoded = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS) || encoded == null) {
            return JSONObject().put("error", "The screenshot did not complete.")
        }
        return JSONObject()
            .put("imageBase64", encoded)
            .put("mimeType", "image/jpeg")
            .put("url", currentUrl(view))
    }

    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val latch = CountDownLatch(1)
        main.post {
            if (webView == null) {
                webView = WebView(appContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.setSupportMultipleWindows(false)
                    settings.userAgentString = settings.userAgentString + " ShellVerseID-Browser/1.0"
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val scheme = request?.url?.scheme?.lowercase()
                            return scheme != "http" && scheme != "https"
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            pageFinished?.countDown()
                        }

                        override fun onReceivedError(
                            view: WebView?, request: WebResourceRequest?,
                            error: android.webkit.WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                lastError = error?.description?.toString()
                                pageFinished?.countDown()
                            }
                        }
                    }
                    measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(VIEW_WIDTH, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(VIEW_HEIGHT, android.view.View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, VIEW_WIDTH, VIEW_HEIGHT)
                }
            }
            latch.countDown()
        }
        check(latch.await(10, TimeUnit.SECONDS)) { "The browser could not start." }
        return checkNotNull(webView)
    }

    private fun evaluate(view: WebView, script: String): String? {
        val latch = CountDownLatch(1)
        var value: String? = null
        main.post {
            view.evaluateJavascript(script) { raw ->
                value = decodeJsString(raw)
                latch.countDown()
            }
        }
        return if (latch.await(15, TimeUnit.SECONDS)) value else null
    }

    private fun currentUrl(view: WebView): String {
        val latch = CountDownLatch(1)
        var value = ""
        main.post {
            value = view.url.orEmpty()
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        return value
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (next == '\n'.code) break
            if (next != '\r'.code) bytes.write(next)
            if (bytes.size() > 16_384) return null
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun writeJson(output: BufferedOutputStream, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    companion object {
        private const val VIEW_WIDTH = 720
        private const val VIEW_HEIGHT = 1280
        private const val PAGE_TIMEOUT_MS = 30_000L
        private const val CLICK_TIMEOUT_MS = 15_000L
        private const val SETTLE_MS = 800L
        private const val SOCKET_TIMEOUT_MS = 90_000
        private const val MAX_REQUEST_BYTES = 256 * 1024
        internal const val DEFAULT_TEXT_CHARS = 12_000
        internal const val MAX_TEXT_CHARS = 30_000
    }
}

internal fun normalizeBrowserUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return candidate
}

/** evaluateJavascript returns a JSON-encoded string, or "null". */
internal fun decodeJsString(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrNull()
}
