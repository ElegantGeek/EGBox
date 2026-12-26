package dev.eg.box.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 轻量 CDP（Chrome DevTools Protocol）客户端，零第三方依赖：
 *
 * - HTTP：[HttpURLConnection] 访问 `http://127.0.0.1:<port>/json/...`；
 * - WebSocket：[Socket] 手写 RFC6455 帧（客户端掩码、分片重组、Ping 自动回 Pong、Close 抛错）；
 * - CDP 会话：自增 id 匹配响应，event 帧丢弃入 [CdpSession.recentEvents]；
 * - 线程安全：所有对外操作在 [lock] 内串行化（EGM 工作线程并发 16 路，浏览器单页面顺序执行最稳）；
 * - 会话缓存：按当前 page target 缓存一条 page WS，断连后惰性重连；浏览器级 WS 单独缓存。
 *
 * 不引入 OkHttp / 任何额外依赖；JSON 解析走 org.json。
 */
object CdpClient {

    private const val HOST = "127.0.0.1"
    private const val HTTP_TIMEOUT_MS = 5_000
    private const val WS_CONNECT_TIMEOUT_MS = 5_000
    private const val DEFAULT_CALL_TIMEOUT_MS = 15_000L
    private const val NAV_TIMEOUT_MS = 20_000L

    private val lock = Any()

    @Volatile private var pageSession: CdpSession? = null
    @Volatile private var browserSession: CdpSession? = null
    @Volatile private var currentTargetId: String? = null

    /** 最近一次 snapshot 的 ref → {x,y,w,h,off} 缓存（导航后可能失效，取不到会回源 DOM 查询）。 */
    private val refCache = ConcurrentHashMap<String, JSONObject>()

    // ============================================================ HTTP /json 接口

    private fun http(method: String, path: String, timeoutMs: Int = HTTP_TIMEOUT_MS): String {
        val url = URL("http://$HOST:${BrowserManager.CDP_PORT}$path")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 405 || code == 404) throw CdpHttpFallback("HTTP $code $path")
            if (code !in 200..299) throw CdpException("CDP HTTP $method $path 返回 $code: ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    /** `/json/version`；不可用返回 null。 */
    fun version(): JSONObject? = try {
        JSONObject(http("GET", "/json/version"))
    } catch (_: Throwable) {
        null
    }

    /** `/json/list` 中 type == page 的目标列表。 */
    fun listTargets(): List<JSONObject> = try {
        val arr = JSONArray(http("GET", "/json/list"))
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("type") == "page") out.add(o)
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }

    private fun browserWsUrl(): String? = version()?.optString("webSocketDebuggerUrl")?.takeIf { it.isNotBlank() }

    private fun ensureBrowserSession(): CdpSession = synchronized(lock) {
        browserSession?.let { if (it.isOpen) return it }
        val ws = browserWsUrl() ?: throw CdpException("取不到浏览器级 webSocketDebuggerUrl")
        val s = CdpSession(ws).apply { connect() }
        browserSession = s
        s
    }

    private fun dropPageSession() {
        runCatching { pageSession?.close() }
        pageSession = null
    }

    /** 当前 page 目标；没有则新建 about:blank 标签。 */
    private fun ensureTarget(): JSONObject = synchronized(lock) {
        listTargets().firstOrNull { it.optString("id") == currentTargetId }?.let { return it }
        listTargets().firstOrNull()?.let {
            currentTargetId = it.optString("id")
            dropPageSession()
            return it
        }
        // 无 page 标签：PUT /json/new，405/404 时兜底 GET
        val created = try {
            JSONObject(http("PUT", "/json/new?about:blank"))
        } catch (_: CdpHttpFallback) {
            JSONObject(http("GET", "/json/new?about:blank"))
        }
        currentTargetId = created.optString("id")
        dropPageSession()
        created
    }

    private fun pageSession(): CdpSession = synchronized(lock) {
        pageSession?.let { if (it.isOpen) return it }
        val target = ensureTarget()
        val ws = target.optString("webSocketDebuggerUrl")
            .ifBlank { throw CdpException("目标缺少 webSocketDebuggerUrl") }
        val s = CdpSession(ws).apply { connect() }
        pageSession = s
        currentTargetId = target.optString("id")
        s
    }

    /** 异常路径下关闭缓存会话，下次调用重连。 */
    private fun invalidateOn(t: Throwable) {
        synchronized(lock) {
            if (pageSession?.isOpen == false) dropPageSession()
            if (browserSession?.isOpen == false) runCatching { browserSession?.close(); browserSession = null }
        }
    }

    // ============================================================ 基础 CDP 调用

    /** 在当前页面会话上调用 CDP 方法。 */
    fun call(method: String, params: JSONObject = JSONObject(), timeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS): JSONObject =
        synchronized(lock) {
            try {
                pageSession().call(method, params, timeoutMs)
            } catch (t: Throwable) {
                invalidateOn(t)
                throw t
            }
        }

    /** 执行 JS 表达式；awaitPromise 控制是否等待 Promise。返回值取自 `result.result.value`。 */
    fun evaluate(expression: String, awaitPromise: Boolean = true): Any? =
        call("Runtime.evaluate", JSONObject().apply {
            put("expression", expression)
            put("returnByValue", true)
            put("awaitPromise", awaitPromise)
            put("userGesture", true)
        }).let { res ->
            val exc = res.optJSONObject("exceptionDetails")
            if (exc != null) {
                val desc = exc.optString("text") + ": " +
                    (exc.optJSONObject("exception")?.optString("description") ?: exc.optString("exceptionDetails") ?: "")
                throw CdpException("JS 异常: ${desc.trim().take(200)}")
            }
            val result = res.optJSONObject("result")
            val value = result?.opt("value")
            if (value == null || value == JSONObject.NULL) null else value
        }

    /** 执行一段返回 JSON 字符串的 JS，并解析成 JSONObject。 */
    private fun evaluateJson(expression: String, awaitPromise: Boolean = true): JSONObject {
        val raw = evaluate(expression, awaitPromise) as? String ?: "{}"
        return try { JSONObject(raw) } catch (_: Throwable) { JSONObject().put("ok", false).put("error", "JS 返回不是 JSON") }
    }

    // ============================================================ 高层能力

    /** 当前页面 url / title（取不到给空串）。 */
    fun pageMeta(): JSONObject = synchronized(lock) {
        return try {
            val url = evaluate("location.href") as? String ?: ""
            val title = evaluate("document.title") as? String ?: ""
            JSONObject().put("url", url).put("title", title)
        } catch (t: Throwable) {
            JSONObject().put("url", "").put("title", "").put("error", t.message ?: "取不到页面信息")
        }
    }

    /** 打开 URL；newTab=true 时新建标签并切换过去。返回 {ok,url,title,tabId}。 */
    fun openUrl(url: String, newTab: Boolean): JSONObject = synchronized(lock) {
        val targetId = if (newTab || currentTargetId == null) {
            createTarget(url)
        } else {
            val t = ensureTarget()
            currentTargetId ?: t.optString("id")
        }
        navigate(url)
        val meta = pageMeta()
        JSONObject().apply {
            put("ok", true)
            put("url", meta.optString("url", url))
            put("title", meta.optString("title", ""))
            put("tabId", targetId)
        }
    }

    /** 浏览器级 Target.createTarget；失败兜底 HTTP /json/new。 */
    private fun createTarget(url: String): String {
        return try {
            val res = ensureBrowserSession().call(
                "Target.createTarget",
                JSONObject().put("url", url.ifBlank { "about:blank" })
            )
            val id = res.optString("targetId")
            if (id.isNullOrBlank()) throw CdpException("Target.createTarget 未返回 targetId")
            currentTargetId = id
            dropPageSession()
            id
        } catch (t: Throwable) {
            val created = try {
                JSONObject(http("PUT", "/json/new?${URLEncoder.encode(url.ifBlank { "about:blank" }, "UTF-8")}"))
            } catch (_: CdpHttpFallback) {
                JSONObject(http("GET", "/json/new?${URLEncoder.encode(url.ifBlank { "about:blank" }, "UTF-8")}"))
            }
            currentTargetId = created.optString("id")
            dropPageSession()
            currentTargetId ?: ""
        }
    }

    /** 导航到 url 并等待 readyState=complete。返回 {ok,url,title}。 */
    fun navigate(url: String): JSONObject = synchronized(lock) {
        call("Page.enable")
        call("Page.navigate", JSONObject().put("url", url))
        waitReady(NAV_TIMEOUT_MS)
        val meta = pageMeta()
        JSONObject().apply {
            put("ok", true)
            put("url", meta.optString("url", url))
            put("title", meta.optString("title", ""))
        }
    }

    private fun waitReady(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = evaluate("document.readyState", false) as? String
            if (state == "complete") return
            Thread.sleep(200)
        }
        throw CdpException("等待页面加载超时（${timeoutMs}ms）")
    }

    /** 历史后退。 */
    fun goBack(): JSONObject = synchronized(lock) {
        val hist = call("Page.getNavigationHistory")
        val entries = hist.optJSONArray("entries") ?: JSONArray()
        val idx = hist.optInt("currentIndex", -1)
        if (idx > 0 && entries.length() > idx) {
            val entry = entries.getJSONObject(idx - 1)
            call("Page.navigateToHistoryEntry", JSONObject().put("entryId", entry.optInt("id")))
            waitReady(NAV_TIMEOUT_MS)
        } else {
            evaluate("history.back()", false)
            Thread.sleep(300)
            waitReady(NAV_TIMEOUT_MS)
        }
        pageMeta().put("ok", true)
    }

    /** 历史前进。 */
    fun goForward(): JSONObject = synchronized(lock) {
        val hist = call("Page.getNavigationHistory")
        val entries = hist.optJSONArray("entries") ?: JSONArray()
        val idx = hist.optInt("currentIndex", -1)
        if (idx >= 0 && idx < entries.length() - 1) {
            val entry = entries.getJSONObject(idx + 1)
            call("Page.navigateToHistoryEntry", JSONObject().put("entryId", entry.optInt("id")))
            waitReady(NAV_TIMEOUT_MS)
        } else {
            evaluate("history.forward()", false)
            Thread.sleep(300)
            waitReady(NAV_TIMEOUT_MS)
        }
        pageMeta().put("ok", true)
    }

    /** 刷新；ignoreCache 控制是否忽略缓存。 */
    fun reload(ignoreCache: Boolean): JSONObject = synchronized(lock) {
        call("Page.reload", JSONObject().put("ignoreCache", ignoreCache))
        waitReady(NAV_TIMEOUT_MS)
        pageMeta().put("ok", true)
    }

    // ------------------------------------------------------------ snapshot

    /** 抓取页面快照：可交互元素 + 正文文本。返回原始 JSONObject。 */
    fun snapshot(maxChars: Int): JSONObject = synchronized(lock) {
        val expr = SNAPSHOT_JS.replace("__MAXCHARS__", maxChars.coerceIn(1000, 60_000).toString())
        val json = evaluateJson(expr)
        // 刷新 ref 缓存
        val els = json.optJSONArray("elements") ?: JSONArray()
        refCache.clear()
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            val ref = el.optString("ref")
            if (ref.isNotBlank()) refCache[ref] = el
        }
        json
    }

    // ------------------------------------------------------------ 点击 / 填值 / 按键 / 滚动

    /**
     * 解析点击目标：ref 优先缓存、回源 DOM；selector 走 querySelector；x,y 直给。
     * 失败返回 {ok:false,reason}。
     */
    private fun resolveTarget(ref: String?, selector: String?, x: Int?, y: Int?): JSONObject {
        if (x != null && y != null) {
            return JSONObject().put("ok", true).put("x", x).put("y", y).put("via", "xy")
        }
        if (!selector.isNullOrBlank()) {
            val expr = coordBySelectorJs(selector)
            val r = evaluateJson(expr, false)
            if (r.optBoolean("ok")) return r.put("via", "selector")
            return r
        }
        if (!ref.isNullOrBlank()) {
            refCache[ref]?.let { cached ->
                return JSONObject().put("ok", true)
                    .put("x", cached.optInt("x")).put("y", cached.optInt("y"))
                    .put("w", cached.optInt("w")).put("h", cached.optInt("h"))
                    .put("via", "ref-cache")
            }
            val expr = coordByRefJs(ref)
            val r = evaluateJson(expr, false)
            if (r.optBoolean("ok")) return r.put("via", "ref")
            return r
        }
        return JSONObject().put("ok", false).put("reason", "缺少 ref / selector / x,y")
    }

    /** 点击：真实鼠标事件序列；坐标无效且有 ref/selector 时回退 JS el.click()。 */
    fun click(ref: String?, selector: String?, x: Int?, y: Int?): JSONObject = synchronized(lock) {
        val target = resolveTarget(ref, selector, x, y)
        if (!target.optBoolean("ok")) {
            return JSONObject().put("ok", false).put("error", target.optString("reason", "目标未找到"))
        }
        val cx = target.optDouble("x").toInt()
        val cy = target.optDouble("y").toInt()
        var usedFallback = false
        if (cx < 0 || cy < 0) {
            // 坐标无效：尝试 JS 点击兜底
            val fallback = evaluateJson(clickFallbackJs(ref, selector), false)
            if (!fallback.optBoolean("ok")) {
                return JSONObject().put("ok", false).put("error", fallback.optString("reason", "坐标无效且元素不可点"))
            }
            usedFallback = true
        } else {
            mouseMove(cx, cy)
            mousePress(cx, cy)
            mouseRelease(cx, cy)
        }
        Thread.sleep(150)
        val meta = pageMeta()
        JSONObject().apply {
            put("ok", true)
            put("clicked", JSONObject().apply {
                ref?.let { put("ref", it) }
                selector?.let { put("selector", it) }
                if (!usedFallback) { put("x", cx); put("y", cy) }
                put("fallbackJs", usedFallback)
                put("via", target.optString("via", ""))
            })
            put("url", meta.optString("url", ""))
            put("title", meta.optString("title", ""))
        }
    }

    /** 向输入框填值：聚焦全选 → Input.insertText 真实输入事件；可选回车提交。 */
    fun fill(ref: String?, selector: String?, text: String, submit: Boolean): JSONObject = synchronized(lock) {
        val target = resolveTarget(ref, selector, null, null)
        if (!target.optBoolean("ok")) {
            return JSONObject().put("ok", false).put("error", target.optString("reason", "目标未找到"))
        }
        val cx = target.optDouble("x").toInt()
        val cy = target.optDouble("y").toInt()
        if (cx >= 0 && cy >= 0) {
            mouseMove(cx, cy)
            mousePress(cx, cy)
            mouseRelease(cx, cy)
        }
        val focus = evaluateJson(focusSelectJs(ref, selector), false)
        if (!focus.optBoolean("ok")) {
            return JSONObject().put("ok", false).put("error", focus.optString("reason", "输入框未找到或不可聚焦"))
        }
        if (text.isNotEmpty()) {
            call("Input.insertText", JSONObject().put("text", text))
        }
        if (submit) {
            dispatchKey(KEY_SPECIAL["Enter"] ?: KeySpec(13, "Enter", "Enter", "\r"), 0)
            dispatchKeyUp(KEY_SPECIAL["Enter"] ?: KeySpec(13, "Enter", "Enter", "\r"), 0)
        }
        Thread.sleep(120)
        val readback = evaluateJson(readValueJs(ref, selector), false)
        JSONObject().apply {
            put("ok", true)
            put("value", readback.optString("value", ""))
            put("submit", submit)
        }
    }

    /** 按键：单键 / 组合键（Ctrl+A、Shift+Tab 等）。 */
    fun press(key: String): JSONObject = synchronized(lock) {
        val parts = key.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return JSONObject().put("ok", false).put("error", "缺少按键")
        val mainRaw = parts.last()
        val mods = parts.dropLast(1)
        var modifiers = 0
        val modDown = ArrayList<KeySpec>()
        for (m in mods) {
            val spec = when (m.lowercase()) {
                "ctrl", "control" -> { modifiers = modifiers or MOD_CTRL; KeySpec(17, "ControlLeft", "Control", "") }
                "alt" -> { modifiers = modifiers or MOD_ALT; KeySpec(18, "AltLeft", "Alt", "") }
                "meta", "cmd", "win" -> { modifiers = modifiers or MOD_META; KeySpec(91, "MetaLeft", "Meta", "") }
                "shift" -> { modifiers = modifiers or MOD_SHIFT; KeySpec(16, "ShiftLeft", "Shift", "") }
                else -> throw CdpException("未知修饰键: $m")
            }
            modDown.add(spec)
        }
        val main = resolveKey(mainRaw)
        for (spec in modDown) dispatchKey(spec, modifiers)
        dispatchKey(main, modifiers)
        dispatchKeyUp(main, modifiers)
        for (spec in modDown.asReversed()) dispatchKeyUp(spec, modifiers)
        Thread.sleep(80)
        JSONObject().put("ok", true).put("key", key)
    }

    /** 滚动：direction up/down/left/right，amount 像素。 */
    fun scroll(direction: String, amount: Int): JSONObject = synchronized(lock) {
        val vw = evaluate("innerWidth", false) as? Double ?: 800.0
        val vh = evaluate("innerHeight", false) as? Double ?: 600.0
        val cx = (vw / 2).toInt()
        val cy = (vh / 2).toInt()
        var dx = 0; var dy = 0
        when (direction.lowercase()) {
            "up" -> dy = -amount
            "down" -> dy = amount
            "left" -> dx = -amount
            "right" -> dx = amount
            else -> return JSONObject().put("ok", false).put("error", "direction 需为 up/down/left/right")
        }
        call("Input.dispatchMouseEvent", JSONObject().apply {
            put("type", "mouseWheel")
            put("x", cx); put("y", cy)
            put("deltaX", dx); put("deltaY", dy)
        })
        Thread.sleep(250)
        val scrollY = evaluate("window.scrollY", false) as? Double ?: 0.0
        val scrollH = evaluate("document.documentElement.scrollHeight", false) as? Double ?: 0.0
        JSONObject().apply {
            put("ok", true)
            put("scrollY", scrollY.toInt())
            put("scrollHeight", scrollH.toInt())
        }
    }

    /** 等待：selector / text / 纯 ms；200ms 轮询。 */
    fun waitFor(selector: String?, text: String?, ms: Int?, timeoutMs: Int): JSONObject = synchronized(lock) {
        if (ms != null && ms > 0) {
            Thread.sleep(ms.coerceIn(0, 60_000).toLong())
            return JSONObject().put("ok", true).put("waitedMs", ms)
        }
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(500, 120_000).toLong()
        val selExpr = if (!selector.isNullOrBlank()) {
            "document.querySelector(${JSONObject.quote(selector)}) !== null"
        } else null
        val textExpr = if (!text.isNullOrBlank()) {
            "(document.body && document.body.innerText.indexOf(${JSONObject.quote(text)}) >= 0)"
        } else null
        if (selExpr == null && textExpr == null) {
            return JSONObject().put("ok", false).put("error", "缺少 selector / text / ms")
        }
        while (System.currentTimeMillis() < deadline) {
            val hit = selExpr?.let { evaluate(it, false) as? Boolean } ?: true
            val hit2 = textExpr?.let { evaluate(it, false) as? Boolean } ?: true
            if (hit && hit2) {
                return JSONObject().put("ok", true).put("waitedMs", (System.currentTimeMillis() - deadline + timeoutMs).toInt().coerceAtLeast(0))
            }
            Thread.sleep(200)
        }
        JSONObject().put("ok", false).put("error", "等待超时（${timeoutMs}ms）")
    }

    /** 截图：base64 → 写 PNG 到 dir。返回 {ok,path,bytes,fullPage}。 */
    fun captureScreenshot(fullPage: Boolean, dir: File): JSONObject = synchronized(lock) {
        call("Page.enable")
        val res = call("Page.captureScreenshot", JSONObject().apply {
            put("format", "png")
            put("captureBeyondViewport", fullPage)
            put("fromSurface", true)
        })
        val b64 = res.optString("data", "")
        if (b64.isBlank()) throw CdpException("截图未返回数据")
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val file = File(dir, "shot-$stamp.png")
        file.writeBytes(bytes)
        JSONObject().apply {
            put("ok", true)
            put("path", file.absolutePath)
            put("bytes", bytes.size)
            put("fullPage", fullPage)
        }
    }

    // ------------------------------------------------------------ 标签页管理

    /** 标签页操作：list / new / switch / close。 */
    fun tabs(action: String, index: Int?, url: String?): JSONObject = synchronized(lock) {
        when (action.lowercase()) {
            "list" -> {
                val targets = listTargets()
                val arr = JSONArray()
                targets.forEachIndexed { i, t ->
                    arr.put(JSONObject().apply {
                        put("index", i)
                        put("id", t.optString("id"))
                        put("title", t.optString("title", ""))
                        put("url", t.optString("url", ""))
                        put("active", t.optString("id") == currentTargetId)
                    })
                }
                JSONObject().apply {
                    put("ok", true)
                    put("tabs", arr)
                    put("current", targets.indexOfFirst { it.optString("id") == currentTargetId })
                }
            }
            "new" -> {
                val id = createTarget(url ?: "about:blank")
                navigate(url ?: "about:blank")
                val meta = pageMeta()
                JSONObject().apply {
                    put("ok", true)
                    put("tabId", id)
                    put("url", meta.optString("url", ""))
                    put("title", meta.optString("title", ""))
                }
            }
            "switch" -> {
                val targets = listTargets()
                val idx = index ?: -1
                if (idx < 0 || idx >= targets.size) {
                    return JSONObject().put("ok", false).put("error", "index 越界：共 ${targets.size} 个标签")
                }
                val target = targets[idx]
                val id = target.optString("id")
                try {
                    ensureBrowserSession().call("Target.activateTarget", JSONObject().put("targetId", id))
                } catch (_: Throwable) {
                    http("GET", "/json/activate/$id")
                }
                currentTargetId = id
                dropPageSession()
                val meta = pageMeta()
                JSONObject().apply {
                    put("ok", true)
                    put("tabId", id)
                    put("url", meta.optString("url", ""))
                    put("title", meta.optString("title", ""))
                }
            }
            "close" -> {
                val targets = listTargets()
                val idx = index ?: -1
                if (idx < 0 || idx >= targets.size) {
                    return JSONObject().put("ok", false).put("error", "index 越界：共 ${targets.size} 个标签")
                }
                if (targets.size <= 1) return JSONObject().put("ok", false).put("error", "只剩一个标签，不能关闭")
                val target = targets[idx]
                val id = target.optString("id")
                try {
                    ensureBrowserSession().call("Target.closeTarget", JSONObject().put("targetId", id))
                } catch (_: Throwable) {
                    http("GET", "/json/close/$id")
                }
                if (currentTargetId == id) {
                    currentTargetId = null
                    dropPageSession()
                }
                JSONObject().put("ok", true).put("closed", id)
            }
            else -> JSONObject().put("ok", false).put("error", "action 需为 list/new/switch/close")
        }
    }

    // ------------------------------------------------------------ 鼠标/按键原语

    private fun mouseMove(x: Int, y: Int) {
        call("Input.dispatchMouseEvent", JSONObject().apply {
            put("type", "mouseMoved"); put("x", x); put("y", y); put("button", "none")
        })
    }

    private fun mousePress(x: Int, y: Int) {
        call("Input.dispatchMouseEvent", JSONObject().apply {
            put("type", "mousePressed"); put("x", x); put("y", y)
            put("button", "left"); put("buttons", 1); put("clickCount", 1)
        })
    }

    private fun mouseRelease(x: Int, y: Int) {
        call("Input.dispatchMouseEvent", JSONObject().apply {
            put("type", "mouseReleased"); put("x", x); put("y", y)
            put("button", "left"); put("buttons", 0); put("clickCount", 1)
        })
    }

    private fun dispatchKey(spec: KeySpec, modifiers: Int) {
        call("Input.dispatchKeyEvent", JSONObject().apply {
            put("type", "keyDown")
            put("modifiers", modifiers)
            put("windowsVirtualKeyCode", spec.vk)
            put("code", spec.code)
            put("key", spec.key)
            if (spec.text.isNotEmpty()) {
                put("text", spec.text)
                put("unmodifiedText", spec.text)
            }
            put("nativeVirtualKeyCode", spec.vk)
        })
    }

    private fun dispatchKeyUp(spec: KeySpec, modifiers: Int) {
        call("Input.dispatchKeyEvent", JSONObject().apply {
            put("type", "keyUp")
            put("modifiers", modifiers)
            put("windowsVirtualKeyCode", spec.vk)
            put("code", spec.code)
            put("key", spec.key)
        })
    }

    private fun resolveKey(raw: String): KeySpec {
        KEY_SPECIAL[raw]?.let { return it }
        if (raw.length == 1) {
            val ch = raw[0]
            val vk = if (ch in 'A'..'Z') ch.code else if (ch in 'a'..'z') ch.uppercaseChar().code else 0
            return KeySpec(vk, if (ch.isLetter()) "Key${ch.uppercaseChar()}" else ch.toString(), ch.toString(), ch.toString())
        }
        throw CdpException("不支持的按键: $raw")
    }

    // ============================================================ JS 片段

    private const val MOD_ALT = 1
    private const val MOD_CTRL = 2
    private const val MOD_META = 4
    private const val MOD_SHIFT = 8

    private data class KeySpec(val vk: Int, val code: String, val key: String, val text: String)

    private val KEY_SPECIAL = mapOf(
        "Enter" to KeySpec(13, "Enter", "Enter", "\r"),
        "Tab" to KeySpec(9, "Tab", "Tab", "\t"),
        "Escape" to KeySpec(27, "Escape", "Escape", ""),
        "Esc" to KeySpec(27, "Escape", "Escape", ""),
        "Backspace" to KeySpec(8, "Backspace", "Backspace", ""),
        "Delete" to KeySpec(46, "Delete", "Delete", ""),
        "ArrowUp" to KeySpec(38, "ArrowUp", "ArrowUp", ""),
        "ArrowDown" to KeySpec(40, "ArrowDown", "ArrowDown", ""),
        "ArrowLeft" to KeySpec(37, "ArrowLeft", "ArrowLeft", ""),
        "ArrowRight" to KeySpec(39, "ArrowRight", "ArrowRight", ""),
        "PageUp" to KeySpec(33, "PageUp", "PageUp", ""),
        "PageDown" to KeySpec(34, "PageDown", "PageDown", ""),
        "Home" to KeySpec(36, "Home", "Home", ""),
        "End" to KeySpec(35, "End", "End", ""),
        "Space" to KeySpec(32, "Space", " ", " ")
    )

    /** snapshot 主脚本；__MAXCHARS__ 运行时替换。JS 内不使用模板字符串，避免 Kotlin 模板冲突。 */
    private val SNAPSHOT_JS = """
(function(){
  var maxChars = __MAXCHARS__;
  var sel = 'a,button,input,select,textarea,[role=button],[role=link],[role=checkbox],[role=radio],[role=tab],[role=menuitem],[onclick],[contenteditable=true]';
  var nodes = document.querySelectorAll(sel);
  var els = [];
  var n = 0;
  var vw = window.innerWidth, vh = window.innerHeight;
  function visible(el, r){
    if (r.width <= 0 || r.height <= 0) return false;
    var cs = window.getComputedStyle(el);
    if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
    if (cs.opacity === '0') return false;
    return true;
  }
  function textOf(el){
    var t = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    if (!t) t = el.getAttribute('aria-label') || el.title || el.placeholder || el.value || '';
    return t.substring(0, 80);
  }
  for (var i = 0; i < nodes.length; i++){
    var el = nodes[i];
    var r = el.getBoundingClientRect();
    if (!visible(el, r)) continue;
    n++;
    var ref = 'e' + n;
    el.setAttribute('data-egref', ref);
    var off = (r.left < 0 || r.top < 0 || r.left > vw || r.top > vh || r.right < 0 || r.bottom < 0);
    els.push({
      ref: ref,
      tag: el.tagName.toLowerCase(),
      type: el.getAttribute('type') || (el.tagName === 'SELECT' ? 'select' : (el.tagName === 'TEXTAREA' ? 'textarea' : '')),
      text: textOf(el),
      href: el.tagName === 'A' ? el.href : '',
      value: (el.value !== undefined ? String(el.value) : ''),
      placeholder: el.placeholder || '',
      checked: !!el.checked,
      disabled: !!el.disabled,
      offscreen: off,
      x: Math.round(r.left + r.width / 2),
      y: Math.round(r.top + r.height / 2),
      w: Math.round(r.width),
      h: Math.round(r.height)
    });
  }
  var bodyText = (document.body && document.body.innerText || '').replace(/\s+/g, ' ').trim();
  var truncated = bodyText.length > maxChars;
  var text = bodyText.substring(0, maxChars);
  return JSON.stringify({url: location.href, title: document.title, text: text, truncated: truncated, viewport: {width: vw, height: vh}, elements: els});
})()
""".trimIndent()

    private fun targetExpr(ref: String?, selector: String?): String {
        if (!selector.isNullOrBlank()) return "document.querySelector(${JSONObject.quote(selector)})"
        if (!ref.isNullOrBlank()) return "document.querySelector('[data-egref=' + ${JSONObject.quote(ref)} + ']')"
        return "null"
    }

    private fun coordByRefJs(ref: String): String = """
(function(){
  var el = document.querySelector('[data-egref=' + ${JSONObject.quote(ref)} + ']');
  if (!el) return JSON.stringify({ok:false, reason:'ref-not-found'});
  el.scrollIntoView({block:'center', inline:'center'});
  var r = el.getBoundingClientRect();
  return JSON.stringify({ok:true, x:Math.round(r.left+r.width/2), y:Math.round(r.top+r.height/2), w:Math.round(r.width), h:Math.round(r.height), off:(r.left<0||r.top<0||r.left>innerWidth||r.top>innerHeight)});
})()
""".trimIndent()

    private fun coordBySelectorJs(selector: String): String = """
(function(){
  var el = document.querySelector(${JSONObject.quote(selector)});
  if (!el) return JSON.stringify({ok:false, reason:'selector-not-found'});
  el.scrollIntoView({block:'center', inline:'center'});
  var r = el.getBoundingClientRect();
  return JSON.stringify({ok:true, x:Math.round(r.left+r.width/2), y:Math.round(r.top+r.height/2), w:Math.round(r.width), h:Math.round(r.height), off:(r.left<0||r.top<0||r.left>innerWidth||r.top>innerHeight)});
})()
""".trimIndent()

    private fun focusSelectJs(ref: String?, selector: String?): String = """
(function(){
  var el = ${targetExpr(ref, selector)};
  if (!el) return JSON.stringify({ok:false, reason:'element-not-found'});
  el.focus();
  if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
    if (el.select) el.select();
    if (el.setSelectionRange) el.setSelectionRange(0, el.value.length);
  } else if (el.isContentEditable) {
    var s = document.getSelection();
    s.selectAllChildren(el);
  }
  return JSON.stringify({ok:true, value: el.value !== undefined ? String(el.value) : ''});
})()
""".trimIndent()

    private fun readValueJs(ref: String?, selector: String?): String = """
(function(){
  var el = ${targetExpr(ref, selector)};
  if (!el) return JSON.stringify({ok:false, value:''});
  return JSON.stringify({ok:true, value: el.value !== undefined ? String(el.value) : ''});
})()
""".trimIndent()

    private fun clickFallbackJs(ref: String?, selector: String?): String = """
(function(){
  var el = ${targetExpr(ref, selector)};
  if (!el) return JSON.stringify({ok:false, reason:'element-not-found'});
  el.click();
  return JSON.stringify({ok:true});
})()
""".trimIndent()
}

/** CDP 调用异常（协议错误 / 超时 / 断连）。 */
class CdpException(message: String) : RuntimeException(message)

/** HTTP 方法不被允许（405）时用于触发兜底方法。 */
private class CdpHttpFallback(message: String) : RuntimeException(message)

/**
 * 单条 WebSocket / CDP 会话。
 *
 * 一条连接对应一个 tab 的 page WS；读写在外部 [CdpClient.lock] 下串行，
 * 内部不再加锁，保证发送与响应读取严格配对。
 */
class CdpSession(private val wsUrl: String) {

    @Volatile private var socket: Socket? = null
    private var out: OutputStream? = null
    private var input: InputStream? = null
    private var nextId = 1
    val recentEvents = ArrayList<JSONObject>()

    val isOpen: Boolean get() = socket?.let { it.isConnected && !it.isClosed } == true

    fun connect() {
        val uri = URI(wsUrl)
        val host = uri.host ?: "127.0.0.1"
        val port = if (uri.port > 0) uri.port else 80
        val path = if (uri.rawPath.isNullOrBlank()) "/" else uri.rawPath + (if (uri.rawQuery.isNullOrBlank()) "" else "?${uri.rawQuery}")

        val s = Socket()
        s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        s.soTimeout = CONNECT_TIMEOUT_MS
        out = s.getOutputStream()
        input = s.getInputStream()

        val key = ByteArray(16).also { CdpRng.nextBytes(it) }
        val keyB64 = Base64.encodeToString(key, Base64.NO_WRAP)
        val req = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $host:$port\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $keyB64\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }
        out!!.write(req.toByteArray(Charsets.UTF_8))
        out!!.flush()

        // 直接在原始 InputStream 上读响应头直到 \r\n\r\n（不能用 BufferedReader，避免预读吞掉帧字节）
        val headerBytes = ArrayList<Byte>()
        while (true) {
            val b = input!!.read()
            if (b < 0) throw CdpException("WebSocket 握手无响应")
            headerBytes.add(b.toByte())
            val n = headerBytes.size
            if (n >= 4 && headerBytes[n - 4] == '\r'.code.toByte() &&
                headerBytes[n - 3] == '\n'.code.toByte() &&
                headerBytes[n - 2] == '\r'.code.toByte() &&
                headerBytes[n - 1] == '\n'.code.toByte()
            ) break
        }
        val headerText = String(ByteArray(headerBytes.size) { headerBytes[it] }, Charsets.UTF_8)
        val statusLine = headerText.lineSequence().firstOrNull() ?: throw CdpException("WebSocket 握手无响应")
        if (!statusLine.contains(" 101 ")) {
            throw CdpException("WebSocket 握手失败: $statusLine")
        }
        socket = s
    }

    /** 调用 CDP 方法，阻塞到同 id 响应；event 帧记入 [recentEvents]。 */
    fun call(method: String, params: JSONObject, timeoutMs: Long = 15_000L): JSONObject {
        val id = nextId++
        val msg = JSONObject().put("id", id).put("method", method)
        if (params.length() > 0) msg.put("params", params)
        sendText(msg.toString())

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            socket?.soTimeout = (deadline - System.currentTimeMillis()).coerceAtLeast(500).toInt()
            val frame = readMessage() ?: throw CdpException("WebSocket 连接已关闭")
            val obj = try { JSONObject(frame) } catch (_: Throwable) { continue }
            if (obj.optInt("id", -1) == id) {
                val err = obj.optJSONObject("error")
                if (err != null) throw CdpException("CDP 错误 ${err.optInt("code")}: ${err.optString("message")}")
                return obj.optJSONObject("result") ?: JSONObject()
            } else {
                synchronized(recentEvents) {
                    if (recentEvents.size > 64) recentEvents.removeAt(0)
                    recentEvents.add(obj)
                }
            }
        }
        throw CdpException("CDP 调用超时: $method")
    }

    fun close() {
        runCatching {
            try { sendClose() } catch (_: Throwable) {}
            socket?.close()
        }
        socket = null
        out = null
        input = null
    }

    // ------------------------------------------------------------ 帧编解码

    private fun sendText(payload: String) {
        val data = payload.toByteArray(Charsets.UTF_8)
        val mask = ByteArray(4).also { CdpRng.nextBytes(it) }
        val header = ArrayList<Byte>()
        header.add(0x81.toByte()) // FIN + text
        val len = data.size
        if (len < 126) {
            header.add((0x80 or len).toByte())
        } else if (len <= 0xFFFF) {
            header.add((0x80 or 126).toByte())
            header.add((len ushr 8).toByte())
            header.add((len and 0xFF).toByte())
        } else {
            header.add((0x80 or 127).toByte())
            for (shift in 56 downTo 0 step 8) header.add(((len.toLong() ushr shift) and 0xFF).toByte())
        }
        header.addAll(mask.toList())
        val masked = ByteArray(len) { i -> (data[i].toInt() xor mask[i % 4].toInt()).toByte() }
        val headerBytes = ByteArray(header.size) { header[it] }
        out!!.apply { write(headerBytes); write(masked); flush() }
    }

    private fun sendClose() {
        val empty = ByteArray(0)
        val header = byteArrayOf(0x88.toByte(), 0x80.toByte(), 0, 0, 0, 0)
        out?.apply { write(header); write(empty); flush() }
    }

    /** 读一条完整消息（处理分片重组；Ping 自动回 Pong；Close 抛错）。 */
    private fun readMessage(): String? {
        val assembled = ByteArrayOutputStream()
        var opcode = -1
        while (true) {
            val b0 = readByte() ?: return null
            val b1 = readByte() ?: return null
            val fin = (b0.toInt() and 0x80) != 0
            val op = b0.toInt() and 0x0F
            val masked = (b1.toInt() and 0x80) != 0
            var len = b1.toInt() and 0x7F
            if (len == 126) len = ((readByte() ?: return null).toInt() shl 8) or (readByte() ?: return null).toInt()
            else if (len == 127) {
                len = 0
                repeat(8) { len = (len shl 8) or (readByte() ?: return null).toInt() }
            }
            val mask = if (masked) ByteArray(4) { (readByte() ?: return null) } else null
            val payload = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = input!!.read(payload, off, len - off)
                if (n < 0) return null
                off += n
            }
            if (mask != null) {
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
            when (op) {
                0x9 -> { // Ping → Pong
                    out?.apply { write(byteArrayOf(0x8A.toByte(), 0x80.toByte(), 0, 0, 0, 0)); write(payload); flush() }
                }
                0xA -> { /* Pong 忽略 */ }
                0x8 -> throw CdpException("WebSocket 被对端关闭")
                else -> {
                    if (opcode < 0) opcode = op
                    assembled.write(payload)
                    if (fin) return assembled.toString(Charsets.UTF_8)
                }
            }
        }
    }

    private fun readByte(): Byte? {
        val b = input!!.read()
        return if (b < 0) null else b.toByte()
    }

    private class ByteArrayOutputStream {
        private val buf = ArrayList<Byte>()
        fun write(b: ByteArray) { buf.addAll(b.toList()) }
        fun toString(charset: Charset): String = String(ByteArray(buf.size) { buf[it] }, charset)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        val CdpRng = SecureRandom()
    }
}
