package dev.eg.box.core

import android.content.Context
import com.elegantgeek.egm.EgmTool
import com.elegantgeek.egm.EgmToolParam
import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置 Chromium 浏览器控制工具组（15 个 `@EgmTool`）。
 *
 * 协议层在 [CdpClient]；本类只做参数校验、浏览器就绪预检、结果整形与错误兜底。
 * 回调在 EGM 工作线程触发，所有 CDP 操作由 [CdpClient] 内部锁串行化；实现必须线程安全。
 */
class EgboxBrowserTools(private val ctx: Context) {

    // ============================================================ 状态 / 模式

    @EgmTool(
        name = "browser_status",
        description = "查看内置 Chromium 浏览器状态：是否已安装、版本、模式(stopped/headless/headed)、CDP 端口、当前页面 url 与标题、标签页数量、最近错误。",
        readOnly = true
    )
    fun browserStatus(): String = safe {
        val st = try { BrowserManager.status(ctx) } catch (_: Throwable) { JSONObject() }
        val version = CdpClient.version()
        val cdpReady = version != null
        var url = ""
        var title = ""
        var tabs = 0
        try {
            val meta = CdpClient.pageMeta()
            url = meta.optString("url", "")
            title = meta.optString("title", "")
            tabs = CdpClient.listTargets().size
        } catch (_: Throwable) {
        }
        JSONObject().apply {
            put("ok", true)
            put("installed", st.optBoolean("installed", false))
            put("version", st.optString("version", version?.optString("Browser", "") ?: ""))
            put("mode", st.optString("mode", BrowserManager.MODE_STOPPED))
            put("cdpPort", BrowserManager.CDP_PORT)
            put("cdpReady", cdpReady)
            put("url", url)
            put("title", title)
            put("tabs", tabs)
            put("lastError", st.optString("lastError", ""))
        }.toString()
    }

    @EgmTool(
        name = "browser_mode",
        description = "切换浏览器模式：headless 无头后台运行（Agent 控制用，等同应用页 Chromium 条目的「运行」）、headed 有头可视化（等同应用页 Chromium 条目「登录」打开的浏览器画面，用户在弹层内操作登录，完成后调用 headless 切回）、stop 停止浏览器（等同「停止」）。",
        readOnly = false
    )
    fun browserMode(
        @EgmToolParam(description = "headless / headed / stop") mode: String
    ): String = safe {
        when (mode.trim().lowercase()) {
            "headless" -> {
                val r = BrowserManager.startHeadlessSync(ctx)
                r.put("note", "")
                r
            }
            "headed" -> {
                val r = BrowserManager.startHeadedSync(ctx)
                r.put(
                    "note",
                    "有头模式已启动，请用户在 EGBox 的「应用」页 Chromium 浏览器条目点「登录」打开浏览器画面完成登录，完成后调用 browser_mode(headless) 切回无头模式（同一份登录数据会保留）。"
                )
                r
            }
            "stop" -> {
                val r = BrowserManager.stopSync(ctx)
                r.put("note", "")
                r
            }
            else -> return@safe err("mode 需为 headless / headed / stop")
        }.toString()
    }

    // ============================================================ 导航

    @EgmTool(
        name = "browser_open",
        description = "在浏览器中打开 URL；newTab=true 时新建标签打开并切换。等待加载完成后返回最终 url 与标题。",
        readOnly = false
    )
    fun browserOpen(
        @EgmToolParam(description = "要打开的 http(s) 链接或 about:blank") url: String,
        @EgmToolParam(description = "是否新建标签页，默认 false") newTab: Boolean? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        val target = normalizeUrl(url) ?: return@safe err("缺少 url")
        CdpClient.openUrl(target, newTab ?: false).toString()
    }

    @EgmTool(name = "browser_back", description = "浏览器后退一步，返回当前页面 url 与标题。", readOnly = true)
    fun browserBack(): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.goBack().toString()
    }

    @EgmTool(name = "browser_forward", description = "浏览器前进一步，返回当前页面 url 与标题。", readOnly = true)
    fun browserForward(): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.goForward().toString()
    }

    @EgmTool(
        name = "browser_reload",
        description = "刷新当前页面；ignoreCache=true 时忽略缓存。",
        readOnly = false
    )
    fun browserReload(
        @EgmToolParam(description = "是否忽略缓存，默认 false") ignoreCache: Boolean? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.reload(ignoreCache ?: false).toString()
    }

    // ============================================================ 读取 / 交互

    @EgmTool(
        name = "browser_snapshot",
        description = "读取当前页面快照：可交互元素（带 e1/e2… 引用、标签、文字、链接、坐标）与正文文本。后续点击/填值用这里给出的 ref。",
        readOnly = true
    )
    fun browserSnapshot(
        @EgmToolParam(description = "正文文本最大字符数，默认 12000") maxChars: Int? = null
    ): Map<String, Any?> = safeMap {
        preflight() ?: return@safeMap mapOf("ok" to false, "error" to "浏览器尚未就绪")
        val json = CdpClient.snapshot(maxChars ?: 12_000)
        val els = json.optJSONArray("elements") ?: JSONArray()
        val elementList = ArrayList<Map<String, Any?>>()
        for (i in 0 until els.length()) {
            val el = els.optJSONObject(i) ?: continue
            val m = LinkedHashMap<String, Any?>()
            val it = el.keys()
            while (it.hasNext()) {
                val k = it.next()
                m[k] = toKotlin(el.opt(k))
            }
            elementList.add(m)
        }
        mapOf(
            "ok" to true,
            "url" to json.optString("url", ""),
            "title" to json.optString("title", ""),
            "viewport" to toKotlin(json.optJSONObject("viewport")) as? Map<String, Any?>,
            "truncated" to json.optBoolean("truncated", false),
            "elements" to elementList,
            "text" to json.optString("text", "")
        )
    }

    @EgmTool(
        name = "browser_click",
        description = "点击页面元素：给 ref（来自 browser_snapshot 的 e1/e2…）最稳；也可给 CSS selector 或视口坐标 x,y。",
        readOnly = false
    )
    fun browserClick(
        @EgmToolParam(description = "快照引用，如 e1") ref: String? = null,
        @EgmToolParam(description = "CSS selector") selector: String? = null,
        @EgmToolParam(description = "横坐标") x: Int? = null,
        @EgmToolParam(description = "纵坐标") y: Int? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.click(ref, selector, x, y).toString()
    }

    @EgmTool(
        name = "browser_fill",
        description = "向输入框/文本域填入文本（真实键盘输入事件），submit=true 时填完按回车。",
        readOnly = false
    )
    fun browserFill(
        @EgmToolParam(description = "快照引用，如 e1") ref: String? = null,
        @EgmToolParam(description = "CSS selector") selector: String? = null,
        @EgmToolParam(description = "要填入的文字") text: String,
        @EgmToolParam(description = "填完是否回车提交，默认 false") submit: Boolean? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.fill(ref, selector, text, submit ?: false).toString()
    }

    @EgmTool(
        name = "browser_press",
        description = "按键：Enter / Tab / Escape / Backspace / Delete / ArrowUp / ArrowDown / ArrowLeft / ArrowRight / PageUp / PageDown / Home / End / Space / 单个字符，或组合键如 Ctrl+A、Ctrl+C、Ctrl+V、Shift+Tab。",
        readOnly = false
    )
    fun browserPress(
        @EgmToolParam(description = "按键名或组合键") key: String
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.press(key.trim()).toString()
    }

    @EgmTool(
        name = "browser_scroll",
        description = "滚动页面：direction=up/down/left/right，amount 像素（默认 600）。",
        readOnly = false
    )
    fun browserScroll(
        @EgmToolParam(description = "up / down / left / right，默认 down") direction: String? = null,
        @EgmToolParam(description = "滚动像素，默认 600") amount: Int? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.scroll(direction ?: "down", amount ?: 600).toString()
    }

    @EgmTool(
        name = "browser_wait",
        description = "等待元素出现 / 文本出现 / 指定毫秒：selector 与 text 二选一或都给；ms 为纯等待毫秒；timeoutMs 为轮询超时（默认 10000）。",
        readOnly = true
    )
    fun browserWait(
        @EgmToolParam(description = "CSS selector") selector: String? = null,
        @EgmToolParam(description = "要等待出现的文本") text: String? = null,
        @EgmToolParam(description = "纯等待毫秒") ms: Int? = null,
        @EgmToolParam(description = "轮询超时毫秒，默认 10000") timeoutMs: Int? = null
    ): String = safe {
        preflight() ?: return@safe err("浏览器尚未就绪")
        CdpClient.waitFor(selector, text, ms, timeoutMs ?: 10_000).toString()
    }

    @EgmTool(
        name = "browser_eval",
        description = "在当前页面执行 JavaScript 表达式并返回结果（可 await Promise）。",
        readOnly = false
    )
    fun browserEval(
        @EgmToolParam(description = "JS 表达式") expression: String,
        @EgmToolParam(description = "是否等待 Promise，默认 true") awaitPromise: Boolean? = null
    ): Map<String, Any?> = safeMap {
        preflight() ?: return@safeMap mapOf("ok" to false, "error" to "浏览器尚未就绪")
        val result = CdpClient.evaluate(expression, awaitPromise ?: true)
        mapOf("ok" to true, "result" to toKotlin(result))
    }

    @EgmTool(
        name = "browser_tabs",
        description = "标签页操作：action=list|new|switch|close；list 返回全部标签与当前序号；new 可选 url；switch/close 按 index（0 起）。",
        readOnly = false
    )
    fun browserTabs(
        @EgmToolParam(description = "list / new / switch / close") action: String,
        @EgmToolParam(description = "标签序号（switch/close）") index: Int? = null,
        @EgmToolParam(description = "new 时打开的 url，默认 about:blank") url: String? = null
    ): Map<String, Any?> = safeMap {
        preflight() ?: return@safeMap mapOf("ok" to false, "error" to "浏览器尚未就绪")
        val json = CdpClient.tabs(action.trim(), index, url)
        val out = LinkedHashMap<String, Any?>()
        val it = json.keys()
        while (it.hasNext()) {
            val k = it.next()
            out[k] = toKotlin(json.opt(k))
        }
        out
    }

    @EgmTool(
        name = "browser_screenshot",
        description = "截取当前页面为 PNG 并保存到本机文件，返回宿主机绝对路径与容器内等价路径。",
        readOnly = true
    )
    fun browserScreenshot(
        @EgmToolParam(description = "是否整页截图，默认 false") fullPage: Boolean? = null
    ): Map<String, Any?> = safeMap {
        preflight() ?: return@safeMap mapOf("ok" to false, "error" to "浏览器尚未就绪")
        val dir = BrowserManager.shotsDir(ctx)
        val json = CdpClient.captureScreenshot(fullPage ?: false, dir)
        val path = json.optString("path", "")
        val name = if (path.isNotBlank()) java.io.File(path).name else ""
        mapOf(
            "ok" to json.optBoolean("ok", false),
            "path" to path,
            "containerPath" to if (name.isNotBlank()) "/mnt/egbox/browser/shots/$name" else "",
            "bytes" to json.optInt("bytes", 0),
            "fullPage" to json.optBoolean("fullPage", false)
        )
    }

    // ============================================================ 内部辅助

    /** 调用 CDP 前预检：未装提示安装；stopped 自动拉起无头；headed 直接复用同端口。 */
    private fun preflight(): JSONObject? {
        val st = try { BrowserManager.status(ctx) } catch (_: Throwable) { JSONObject() }
        if (!st.optBoolean("installed", false)) {
            return JSONObject().put("ok", false)
                .put("error", "Chromium 尚未安装：请先在 EGBox 的「应用」页 Chromium 浏览器条目点「安装」，再调用浏览器工具。")
        }
        if (st.optString("mode", BrowserManager.MODE_STOPPED) == BrowserManager.MODE_STOPPED) {
            val r = try { BrowserManager.ensureHeadless(ctx) } catch (t: Throwable) {
                JSONObject().put("ok", false).put("error", t.message ?: "浏览器启动失败")
            }
            if (!r.optBoolean("ok")) {
                return JSONObject().put("ok", false)
                    .put("error", r.optString("error", "浏览器未能启动，请先在 EGBox 的「应用」页 Chromium 浏览器条目检查安装状态或重试。"))
            }
        }
        return null
    }

    private fun normalizeUrl(raw: String): String? {
        val u = raw.trim()
        if (u.isEmpty()) return null
        if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("about:") ||
            u.startsWith("file://") || u.startsWith("chrome://")
        ) return u
        return "https://$u"
    }

    private fun err(msg: String): String = JSONObject().put("ok", false).put("error", msg).toString()

    private inline fun safe(block: () -> String): String = try {
        block()
    } catch (t: Throwable) {
        EgLog.event(ctx, "tool.browser", "fail", t.javaClass.simpleName, JSONObject().put("error", t.message ?: ""))
        err(t.message ?: t.javaClass.simpleName)
    }

    private inline fun safeMap(block: () -> Map<String, Any?>): Map<String, Any?> = try {
        block()
    } catch (t: Throwable) {
        EgLog.event(ctx, "tool.browser", "fail", t.javaClass.simpleName, JSONObject().put("error", t.message ?: ""))
        mapOf("ok" to false, "error" to (t.message ?: t.javaClass.simpleName))
    }

    /** org.json → JSON 兼容 Kotlin 类型（Map / List / 标量 / null）。 */
    private fun toKotlin(v: Any?): Any? = when (v) {
        is JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            val it = v.keys()
            while (it.hasNext()) {
                val k = it.next()
                m[k] = toKotlin(v.opt(k))
            }
            m
        }
        is JSONArray -> {
            val l = ArrayList<Any?>(v.length())
            for (i in 0 until v.length()) l.add(toKotlin(v.opt(i)))
            l
        }
        JSONObject.NULL -> null
        is Double -> if (v == v.toInt().toDouble()) v.toInt() else v
        else -> v
    }
}
