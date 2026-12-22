package dev.eg.box.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 手写最小 HTTP/1.1 REST 桥（契约 §3）。
 *
 * 不用 com.sun.net.httpserver（Android 没有）；纯 [ServerSocket] 循环，线程池处理连接。
 * 仅绑 127.0.0.1；所有接口要求 `Authorization: Bearer <token>`，常量时间比较。
 */
class RestBridge(
    private val ctx: Context,
    private val host: String,
    private val requestedPort: Int,
    private val token: String,
    private val tools: EgboxTools,
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var stopped = false
    private val pool = Executors.newFixedThreadPool(8) { r ->
        Thread(r, "egbox-rest-conn").apply { isDaemon = true }
    }

    var port: Int = requestedPort
        private set

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        val p = findFreePort(requestedPort, requestedPort + 20)
        ss.bind(InetSocketAddress(host, p))
        port = p
        server = ss
        Thread({ acceptLoop(ss) }, "egbox-rest-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        stopped = true
        try { server?.close() } catch (_: Throwable) {}
        server = null
        pool.shutdownNow()
        try { pool.awaitTermination(1, TimeUnit.SECONDS) } catch (_: Throwable) {}
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!stopped) {
            try {
                val s = ss.accept()
                pool.submit {
                    try { s.use { handle(it) } } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
                if (stopped) return
                try { Thread.sleep(50) } catch (_: Throwable) { return }
            }
        }
    }

    // ------------------------------------------------------------ HTTP 解析

    private fun handle(s: Socket) {
        try {
            s.soTimeout = 30_000
            val raw = s.getInputStream()
            val head = readHead(raw) ?: return
            val headerText = String(head, StandardCharsets.UTF_8)

            var requestLine = ""
            var contentLength = -1
            var auth = ""
            for (line in headerText.split("\r\n")) {
                if (line.isEmpty()) continue
                if (requestLine.isEmpty()) { requestLine = line; continue }
                val lower = line.lowercase()
                when {
                    lower.startsWith("content-length:") ->
                        contentLength = line.substring(15).trim().toIntOrNull() ?: -1
                    lower.startsWith("authorization:") ->
                        auth = line.substring(14).trim()
                }
            }

            var payload = ""
            if (contentLength > 0) {
                if (contentLength > MAX_BODY) { respond(s, 413, err("too_large", "请求体过大")); return }
                payload = String(readN(raw, contentLength), StandardCharsets.UTF_8)
            }

            if (!authOk(auth)) { respond(s, 401, err("BAD_TOKEN", "令牌无效")); return }

            val parts = requestLine.split(" ")
            if (parts.size < 2) { respond(s, 400, err("BAD_REQUEST", "请求行非法")); return }
            val method = parts[0]
            val target = parts[1]
            val qIdx = target.indexOf('?')
            val path = if (qIdx >= 0) target.substring(0, qIdx) else target
            val query = if (qIdx >= 0) parseQuery(target.substring(qIdx + 1)) else emptyMap()

            val body = try { if (payload.isBlank()) JSONObject() else JSONObject(payload) }
            catch (_: Throwable) { JSONObject() }

            val result = dispatch(method, path, query, body)
            respond(s, result.code, result.body)
        } catch (_: Throwable) {
            try { respond(s, 500, err("INTERNAL", "内部错误")) } catch (_: Throwable) {}
        }
    }

    private fun dispatch(method: String, path: String, query: Map<String, String>, body: JSONObject): RestResult {
        return try {
            when (path) {
                "/health" -> ok(health())
                "/tap" -> requireUi() ?: run {
                    val id = body.optString("id", "")
                    if (id.isNotEmpty()) okText(tools.restTap(id, null, null))
                    else okText(tools.restTap(null, body.optInt("x", 0), body.optInt("y", 0)))
                }
                "/long_press" -> requireUi() ?: run {
                    val id = body.optString("id", "")
                    if (id.isNotEmpty()) okText(tools.restLongPress(id, null, null))
                    else okText(tools.restLongPress(null, body.optInt("x", 0), body.optInt("y", 0)))
                }
                "/swipe" -> requireUi() ?: okText(
                    tools.restSwipe(
                        body.optInt("x1", 0), body.optInt("y1", 0),
                        body.optInt("x2", 0), body.optInt("y2", 0), body.optInt("ms", 300)
                    )
                )
                "/type_text" -> requireUi() ?: okText(tools.restTypeText(body.optString("text", ""), body.optString("id", "")))
                "/key" -> requireUi() ?: okText(tools.restKey(body.optString("action", "back")))
                "/screenshot" -> requireUi() ?: RestResult(200, JSONObject(tools.restScreenshot(query["max_width"]?.toIntOrNull() ?: 720)).toString())
                "/ocr" -> RestResult(501, err("NOT_IMPLEMENTED", "OCR 尚未实现"))
                "/ui" -> requireUi() ?: okText(tools.restUi(query["max"]?.toIntOrNull() ?: 300, query["depth"]?.toIntOrNull() ?: 40))
                "/apps" -> okText(tools.restApps(query["q"] ?: ""))
                "/launch" -> okText(tools.restLaunch(body.optString("target", "")))
                "/state" -> okText(tools.restState())
                "/logs" -> logsQuery(query)
                "/logs/triage" -> RestResult(200, EgLog.triage(ctx))
                "/logs/stats" -> RestResult(200, EgLog.stats(ctx))
                "/logs/export" -> {
                    val raw = EgLog.export(ctx, null)
                    RestResult(200, raw)
                }
                else -> RestResult(404, err("NOT_FOUND", "未知路由 $path"))
            }
        } catch (t: Throwable) {
            RestResult(500, err("INTERNAL", t.javaClass.simpleName))
        }
    }

    private fun requireUi(): RestResult? =
        if (EgBodyA11y.connected()) null else RestResult(503, err("A11Y_OFF", "无障碍未开启"))

    private fun logsQuery(query: Map<String, String>): RestResult {
        val q = JSONObject()
        query["kind"]?.let { if (it.isNotBlank()) q.put("kind", it) }
        query["level"]?.let { if (it.isNotBlank()) q.put("min_level", it) }
        query["keyword"]?.let { if (it.isNotBlank()) q.put("keyword", it) }
        q.put("limit", query["limit"]?.toIntOrNull() ?: 50)
        q.put("order", "newest")
        return RestResult(200, EgLog.query(ctx, q.toString()))
    }

    private fun health(): JSONObject = JSONObject()
        .put("ok", true)
        .put("version", "1.0.0")
        .put("caps", JSONObject()
            .put("a11y", EgBodyA11y.connected())
            .put("root", Gate.isRoot())
            .put("shell", Gate.isRoot() || EgBodyA11y.connected())
        )

    // ------------------------------------------------------------ 响应 / 工具

    private fun ok(obj: JSONObject) = RestResult(200, obj.toString())
    private fun okText(text: String) = RestResult(200, JSONObject().put("ok", true).put("text", text).toString())

    private fun err(code: String, message: String): String =
        JSONObject().put("error", code).put("message", message).toString()

    private fun authOk(auth: String): Boolean {
        val expected = "Bearer $token"
        if (auth.isEmpty()) return false
        return MessageDigest.isEqual(expected.toByteArray(StandardCharsets.UTF_8), auth.toByteArray(StandardCharsets.UTF_8))
    }

    private fun respond(s: Socket, code: Int, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val reason = if (code == 200) " OK" else " ERR"
        val head = "HTTP/1.1 $code$reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(head.toByteArray(StandardCharsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun readHead(inStream: InputStream): ByteArray? {
        val bo = ByteArrayOutputStream()
        var b: Int
        while (inStream.read().also { b = it } >= 0) {
            bo.write(b)
            val sz = bo.size()
            if (sz >= 4) {
                val a = bo.toByteArray()
                if (a[sz - 4] == 0x0D.toByte() && a[sz - 3] == 0x0A.toByte() &&
                    a[sz - 2] == 0x0D.toByte() && a[sz - 1] == 0x0A.toByte()
                ) break
            }
            if (sz > 65536) return null
        }
        return if (bo.size() == 0) null else bo.toByteArray()
    }

    private fun readN(inStream: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var read = 0
        while (read < n) {
            val k = inStream.read(buf, read, n - read)
            if (k < 0) break
            read += k
        }
        return if (read == n) buf else buf.copyOf(read)
    }

    private fun parseQuery(s: String): Map<String, String> {
        val out = HashMap<String, String>()
        if (s.isEmpty()) return out
        for (pair in s.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            out[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
        }
        return out
    }

    private fun findFreePort(start: Int, end: Int): Int {
        for (p in start..end) {
            try {
                ServerSocket().use { it.bind(InetSocketAddress(host, p)) }
                return p
            } catch (_: Throwable) {
            }
        }
        throw IllegalStateException("REST 端口区间 $start-$end 均被占用，无法绑定")
    }

    private data class RestResult(val code: Int, val body: String)

    private companion object {
        const val MAX_BODY = 4 * 1024 * 1024
    }
}
