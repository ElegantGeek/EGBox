package dev.eg.box.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import com.elegantgeek.egm.EgmTool
import com.elegantgeek.egm.EgmToolParam
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeSet

/**
 * EGBox MCP 工具集（契约 §4，共 61 个：原有 43 + 浏览器 15 + 容器 CLI 3）。
 *
 * 常驻 14 + 无障碍 12 + shell 11 + root 6；日志类 5 个直接走 [EgLog]（EGLC）。
 * 浏览器 15 个见 [EgboxBrowserTools]，容器 CLI 3 个见 [EgboxCliTools]。
 * 回调在 EGM tokio 工作线程触发，实现必须线程安全；无障碍静态方法已在 main handler 上派发。
 */
class EgboxTools(private val ctx: Context) {

    // ============================================================ 常驻 14

    @EgmTool(name = "ping", description = "连通性检查，返回能力级与工具数。", readOnly = true)
    fun ping(): String = measure("ping") {
        "ok · ${levelName()} · ${TOTAL_TOOLS} tools"
    }

    @EgmTool(name = "guide", description = "按主题返回这台设备该走的操作步骤：wireless / root / mcp / all / a11y。", readOnly = true)
    fun guide(
        @EgmToolParam(description = "主题，可空") topic: String? = null
    ): String = measure("guide") { guideText(topic ?: "all") }

    @EgmTool(name = "device_info", description = "机型、系统版本、分辨率、电量。", readOnly = true)
    fun deviceInfo(): String = measure("device_info") { deviceInfoText() }

    @EgmTool(name = "perm_open", description = "从 MCP 内部直接拉起系统权限页。target：a11y / battery / notification / usage / appinfo / wireless。", readOnly = false)
    fun permOpen(
        @EgmToolParam(description = "权限页名") target: String? = null
    ): String = measure("perm_open") { Gate.openPermissionPage(ctx, target ?: "a11y") }

    @EgmTool(name = "root_status", description = "探 root：su 是否可用、管理器、SELinux。没 root 也返回结论。", readOnly = true)
    fun rootStatus(): String = measure("root_status") { Gate.rootDetail(ctx) }

    @EgmTool(name = "apps", description = "列出已安装应用：label 与包名，可按关键词过滤。", readOnly = true)
    fun apps(
        @EgmToolParam(description = "名称或包名关键词，可空") q: String? = null,
        @EgmToolParam(description = "返回条数，默认 40") limit: Int? = null
    ): String = measure("apps") { listApps(q ?: "", limit ?: 40) }

    @EgmTool(name = "recent_apps", description = "最近打开过的应用：时间、名称、包名。需要「使用情况访问」权限。", readOnly = true)
    fun recentApps(
        @EgmToolParam(description = "回看分钟数，默认 120") minutes: Int? = null,
        @EgmToolParam(description = "条数，默认 30") limit: Int? = null
    ): String = measure("recent_apps") { recentApps(minutes ?: 120, limit ?: 30) }

    @EgmTool(name = "launch", description = "按包名或应用名直接启动应用。", readOnly = false)
    fun launch(
        @EgmToolParam(description = "包名或应用名") target: String
    ): String = measure("launch") { launchApp(target) }

    @EgmTool(name = "open", description = "用系统打开链接（浏览器 / 对应 App 的深链）。", readOnly = false)
    fun open(
        @EgmToolParam(description = "http(s) 链接") url: String
    ): String = measure("open") { openUrl(url) }

    // ------------------------------------------------------------ 日志 5（走 EGLC）

    @EgmTool(name = "triage", description = "日志现场结论：最近的 fatal/error、所属 session、日志覆盖时间。", readOnly = true)
    fun triage(): String = measure("triage") { EgLog.triage(ctx) }

    @EgmTool(name = "query_logs", description = "按条件读日志（EGLC Query）。kind=event|diag，级别 trace..fatal，时间用纳秒，order=oldest|newest。", readOnly = true)
    fun queryLogs(
        @EgmToolParam(description = "流：event / diag") kind: String? = null,
        @EgmToolParam(description = "最低级别") minLevel: String? = null,
        @EgmToolParam(description = "最高级别") maxLevel: String? = null,
        @EgmToolParam(description = "起始纳秒，0 不限") fromNs: Long? = null,
        @EgmToolParam(description = "结束纳秒，0 不限") toNs: Long? = null,
        @EgmToolParam(description = "action 前缀") actionPrefix: String? = null,
        @EgmToolParam(description = "关键字") keyword: String? = null,
        @EgmToolParam(description = "会话 id") session: String? = null,
        @EgmToolParam(description = "每页条数，默认 30 最多 200") limit: Int? = null,
        @EgmToolParam(description = "游标") cursor: String? = null,
        @EgmToolParam(description = "oldest / newest") order: String? = null
    ): String = measure("query_logs") {
        val q = JSONObject()
        kind?.let { if (it.isNotBlank()) q.put("kind", it) }
        minLevel?.let { if (it.isNotBlank()) q.put("min_level", it) }
        maxLevel?.let { if (it.isNotBlank()) q.put("max_level", it) }
        fromNs?.let { if (it > 0) q.put("from_ns", it) }
        toNs?.let { if (it > 0) q.put("to_ns", it) }
        actionPrefix?.let { if (it.isNotBlank()) q.put("action_prefix", it) }
        keyword?.let { if (it.isNotBlank()) q.put("keyword", it) }
        session?.let { if (it.isNotBlank()) q.put("session", it) }
        cursor?.let { if (it.isNotBlank()) q.put("cursor", it) }
        q.put("limit", (limit ?: 30).coerceIn(1, 200))
        order?.let { if (it.isNotBlank()) q.put("order", it) }
        EgLog.query(ctx, q.toString())
    }

    @EgmTool(name = "sessions", description = "最近的日志会话列表：session id、记录数、错误数、最后时间。", readOnly = true)
    fun sessions(
        @EgmToolParam(description = "扫描的最近记录数，默认 1000") limit: Int? = null
    ): Map<String, Any?> = measure("sessions") { sessionsLogs(limit ?: 1000) }

    @EgmTool(name = "stats", description = "日志规模：记录数、字节、分段数、丢弃数、时间范围。", readOnly = true)
    fun stats(): String = measure("stats") { EgLog.stats(ctx) }

    @EgmTool(name = "export_logs", description = "把日志导出成 JSONL 到 exports（可按 host 分子目录），返回绝对路径与条数。", readOnly = false)
    fun exportLogs(
        @EgmToolParam(description = "可选子目录名（按项目区分），默认 exports 根目录") host: String? = null
    ): Map<String, Any?> = measure("export_logs") {
        val dir = if (host.isNullOrBlank()) null else {
            val safe = host.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.').take(64)
            if (safe.isEmpty()) null
            else java.io.File(RecipeRunner.logsDir(ctx), "exports/$safe").apply { mkdirs() }.absolutePath
        }
        val raw = EgLog.export(ctx, dir)
        try {
            JSONObject(raw).let {
                mapOf(
                    "ok" to it.optBoolean("ok", false),
                    "path" to it.optString("path", ""),
                    "count" to it.optInt("count", 0),
                    "error" to it.optString("error", "")
                )
            }
        } catch (_: Throwable) {
            mapOf("ok" to false, "error" to raw)
        }
    }

    // ============================================================ 无障碍 12

    @EgmTool(name = "ui_tree", description = "读当前屏幕的控件树。每行一个语义节点，带短 id、文本、屏幕坐标、可点击等标记。id 只在本次读取内有效。", readOnly = true)
    fun uiTree(
        @EgmToolParam(description = "节点上限，默认 300") max: Int? = null,
        @EgmToolParam(description = "层级上限，默认 40") depth: Int? = null
    ): String = measure("ui_tree") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.tree(max ?: 300, depth ?: 40)
    }

    @EgmTool(name = "find", description = "在控件树里按文本 / 描述 / 类名模糊查找，返回命中的节点行。", readOnly = true)
    fun find(
        @EgmToolParam(description = "关键词") q: String
    ): String = measure("find") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.find(q)
    }

    @EgmTool(name = "tap", description = "点一个节点或坐标。给 id 走节点点击（最稳），没 id 走坐标手势。", readOnly = false)
    fun tap(
        @EgmToolParam(description = "ui_tree 里的节点 id") id: String? = null,
        @EgmToolParam(description = "横坐标") x: Int? = null,
        @EgmToolParam(description = "纵坐标") y: Int? = null
    ): String = measure("tap") {
        requireUi()?.let { return@measure it }
        val r = if (!id.isNullOrEmpty()) EgBodyA11y.tapNode(id) else EgBodyA11y.tapXY(x ?: 0, y ?: 0)
        observe(r)
    }

    @EgmTool(name = "long_press", description = "长按节点或坐标。", readOnly = false)
    fun longPress(
        @EgmToolParam(description = "节点 id") id: String? = null,
        @EgmToolParam(description = "横坐标") x: Int? = null,
        @EgmToolParam(description = "纵坐标") y: Int? = null
    ): String = measure("long_press") {
        requireUi()?.let { return@measure it }
        val r = if (!id.isNullOrEmpty()) EgBodyA11y.longPressNode(id) else EgBodyA11y.longPressXY(x ?: 0, y ?: 0)
        observe(r)
    }

    @EgmTool(name = "swipe", description = "滑动。", readOnly = false)
    fun swipe(
        @EgmToolParam(description = "起点 x") x1: Int,
        @EgmToolParam(description = "起点 y") y1: Int,
        @EgmToolParam(description = "终点 x") x2: Int,
        @EgmToolParam(description = "终点 y") y2: Int,
        @EgmToolParam(description = "时长毫秒") ms: Int? = null
    ): String = measure("swipe") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.swipeXY(x1, y1, x2, y2, ms ?: 300)
    }

    @EgmTool(name = "type_text", description = "往输入框写入文本（ACTION_SET_TEXT，不经过输入法）。id 省略时自动找当前焦点输入框。", readOnly = false)
    fun typeText(
        @EgmToolParam(description = "要写入的文字") text: String,
        @EgmToolParam(description = "输入框节点 id，可省略") id: String? = null
    ): String = measure("type_text") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.typeInto(id, text)
    }

    @EgmTool(name = "key", description = "全局动作：back / home / recents / notifications / quick / lock。", readOnly = false)
    fun key(
        @EgmToolParam(description = "动作名") action: String? = null
    ): String = measure("key") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.global(action ?: "back")
    }

    @EgmTool(name = "screenshot", description = "截当前屏幕，返回 JPEG（免系统授权弹窗）。max_width 默认 720。", readOnly = true)
    fun screenshot(
        @EgmToolParam(description = "最大宽度") maxWidth: Int? = null
    ): Map<String, Any?> = measure("screenshot") {
        requireUi()?.let { return@measure mapOf("ok" to false, "error" to it) }
        parseImg(EgBodyA11y.screenshot(maxWidth ?: 720, 72))
    }

    @EgmTool(name = "screenshot_node", description = "只截某个节点的区域，用于读图里的字或验证渲染。", readOnly = true)
    fun screenshotNode(
        @EgmToolParam(description = "节点 id") id: String
    ): Map<String, Any?> = measure("screenshot_node") {
        requireUi()?.let { return@measure mapOf("ok" to false, "error" to it) }
        parseImg(EgBodyA11y.screenshotNode(id, 78))
    }

    @EgmTool(name = "wait_for", description = "等某段文字出现在屏幕上。", readOnly = true)
    fun waitFor(
        @EgmToolParam(description = "要等的文字") q: String,
        @EgmToolParam(description = "超时毫秒，默认 5000") timeoutMs: Int? = null
    ): String = measure("wait_for") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.waitFor(q, timeoutMs ?: 5000)
    }

    @EgmTool(name = "body_state", description = "本体感：屏幕亮灭、锁屏、前台应用、电量、网络、音量、亮度、能力。", readOnly = true)
    fun bodyState(): String = measure("body_state") { bodyStateText() }

    @EgmTool(name = "events_since", description = "自从某个游标之后发生的事（窗口切换等）。首次传 0。", readOnly = true)
    fun eventsSince(
        @EgmToolParam(description = "上次返回的 cursor") cursor: Long? = null
    ): String = measure("events_since") {
        requireUi()?.let { return@measure it }
        EgBodyA11y.eventsSince(cursor ?: 0L)
    }

    // ============================================================ shell 11

    @EgmTool(name = "shell", description = "以 shell 身份执行一条命令，返回 stdout+stderr。", readOnly = false)
    fun shell(
        @EgmToolParam(description = "要执行的命令") cmd: String
    ): String = measure("shell") {
        requireShell()?.let { return@measure it }
        run(cmd)
    }

    @EgmTool(name = "input_tap", description = "点击屏幕坐标。", readOnly = false)
    fun inputTap(
        @EgmToolParam(description = "横坐标") x: Int,
        @EgmToolParam(description = "纵坐标") y: Int
    ): String = measure("input_tap") {
        requireShell()?.let { return@measure it }
        run("input tap $x $y && echo ok")
    }

    @EgmTool(name = "input_swipe", description = "滑动。", readOnly = false)
    fun inputSwipe(
        @EgmToolParam(description = "起点x") x1: Int,
        @EgmToolParam(description = "起点y") y1: Int,
        @EgmToolParam(description = "终点x") x2: Int,
        @EgmToolParam(description = "终点y") y2: Int,
        @EgmToolParam(description = "时长毫秒") ms: Int? = null
    ): String = measure("input_swipe") {
        requireShell()?.let { return@measure it }
        run("input swipe $x1 $y1 $x2 $y2 ${(ms ?: 300).coerceAtLeast(50)} && echo ok")
    }

    @EgmTool(name = "input_text", description = "输入文本（自动转义空格）。", readOnly = false)
    fun inputText(
        @EgmToolParam(description = "要输入的文字") text: String
    ): String = measure("input_text") {
        requireShell()?.let { return@measure it }
        // input text 约定：空格用 %s 占位；整体用单引号包好，内部单引号转义。
        run("input text ${shq(text.replace(" ", "%s"))} && echo ok")
    }

    @EgmTool(name = "input_key", description = "按键，如 3=HOME、4=BACK、26=POWER。", readOnly = false)
    fun inputKey(
        @EgmToolParam(description = "keycode 数字") key: Int? = null
    ): String = measure("input_key") {
        requireShell()?.let { return@measure it }
        run("input keyevent ${key ?: 3} && echo ok")
    }

    @EgmTool(name = "ui_dump", description = "导出当前界面的 UI 树 XML。", readOnly = true)
    fun uiDump(): String = measure("ui_dump") {
        requireShell()?.let { return@measure it }
        run("uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1; cat /data/local/tmp/ui.xml")
    }

    @EgmTool(name = "pkg_list", description = "列出已安装包，可按关键字过滤。", readOnly = true)
    fun pkgList(
        @EgmToolParam(description = "过滤词，可空") filter: String? = null
    ): String = measure("pkg_list") {
        requireShell()?.let { return@measure it }
        val f = filter ?: ""
        run(if (f.isEmpty()) "pm list packages" else "pm list packages | grep -i ${shq(f)}")
    }

    @EgmTool(name = "pkg_stop", description = "强制停止一个应用。", readOnly = false)
    fun pkgStop(
        @EgmToolParam(description = "包名") pkg: String
    ): String = measure("pkg_stop") {
        requireShell()?.let { return@measure it }
        run("am force-stop ${shq(pkg)} && echo ok")
    }

    @EgmTool(name = "settings_get", description = "读系统设置。", readOnly = true)
    fun settingsGet(
        @EgmToolParam(description = "命名空间 global/system/secure") ns: String? = null,
        @EgmToolParam(description = "键") key: String
    ): String = measure("settings_get") {
        requireShell()?.let { return@measure it }
        run("settings get ${ns ?: "global"} ${shq(key)}")
    }

    @EgmTool(name = "settings_put", description = "写系统设置。", readOnly = false)
    fun settingsPut(
        @EgmToolParam(description = "命名空间") ns: String? = null,
        @EgmToolParam(description = "键") key: String,
        @EgmToolParam(description = "值") value: String
    ): String = measure("settings_put") {
        requireShell()?.let { return@measure it }
        run("settings put ${ns ?: "global"} ${shq(key)} ${shq(value)} && echo ok")
    }

    @EgmTool(name = "screencap", description = "截一张 PNG，返回 base64（需 root）。", readOnly = true)
    fun screencap(): Map<String, Any?> = measure("screencap") {
        requireShell()?.let { return@measure mapOf("ok" to false, "error" to it) }
        val tmpName = "/data/local/tmp/egbox_cap_${android.os.Process.myPid()}_${System.nanoTime()}.png"
        val r = Gate.exec(ctx, "screencap -p $tmpName && base64 $tmpName | tr -d '\\n'; rc=\$?; rm -f $tmpName; exit \$rc")
        val b64 = r.all().trim()
        if (!r.ok() || b64.isEmpty()) {
            return@measure mapOf("ok" to false, "error" to (b64.ifBlank { "screencap 失败 (exit ${r.code})" }))
        }
        // 校验确为有效 PNG 魔数，杜绝把混入的错误文本当图片返回给 AI
        val isPng = runCatching {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            bytes.size > 8 && (bytes[0].toInt() and 0xFF) == 0x89 &&
                bytes[1] == 'P'.code.toByte() && bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        }.getOrDefault(false)
        if (!isPng) {
            return@measure mapOf("ok" to false, "error" to "screencap 输出不是有效 PNG")
        }
        mapOf("ok" to true, "mime" to "image/png", "base64" to b64)
    }

    // ============================================================ root 6

    @EgmTool(name = "adb_open", description = "拉起 adbd，把 persist.adb.tcp.port 固定成 5555。", readOnly = false)
    fun adbOpen(): String = measure("adb_open") {
        requireRoot()?.let { return@measure it }
        Gate.adbOpen(ctx)
    }

    @EgmTool(name = "adb_close", description = "关闭 ADB TCP 端口，清除 persist 端口。", readOnly = false)
    fun adbClose(): String = measure("adb_close") {
        requireRoot()?.let { return@measure it }
        Gate.adbClose(ctx)
    }

    @EgmTool(name = "adb_status", description = "端口、模式、密钥数、身份。", readOnly = true)
    fun adbStatus(): String = measure("adb_status") {
        requireRoot()?.let { return@measure it }
        adbStatusText()
    }

    @EgmTool(name = "port_fix", description = "只固定 persist.adb.tcp.port，不重启 adbd。", readOnly = false)
    fun portFix(): String = measure("port_fix") {
        requireRoot()?.let { return@measure it }
        Gate.portFix(ctx)
    }

    @EgmTool(name = "submit_key", description = "把客户端 adbkey.pub 写进 adb_keys 并重启 adbd。", readOnly = false)
    fun submitKey(
        @EgmToolParam(description = "ssh-rsa 公钥行，或裸 base64 体") key: String
    ): String = measure("submit_key") {
        requireRoot()?.let { return@measure it }
        Gate.addKey(ctx, key)
    }

    @EgmTool(name = "key_list", description = "列出已导入的 adb 密钥指纹。", readOnly = true)
    fun keyList(): List<String> = measure("key_list") {
        requireRoot()?.let { return@measure listOf(it) }
        Gate.listKeys(ctx)
    }

    // ============================================================ 复用给 REST 桥的公开方法

    internal fun restTap(id: String?, x: Int?, y: Int?): String {
        requireUi()?.let { return it }
        return if (!id.isNullOrEmpty()) EgBodyA11y.tapNode(id) else EgBodyA11y.tapXY(x ?: 0, y ?: 0)
    }

    internal fun restLongPress(id: String?, x: Int?, y: Int?): String {
        requireUi()?.let { return it }
        return if (!id.isNullOrEmpty()) EgBodyA11y.longPressNode(id) else EgBodyA11y.longPressXY(x ?: 0, y ?: 0)
    }

    internal fun restSwipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): String {
        requireUi()?.let { return it }
        return EgBodyA11y.swipeXY(x1, y1, x2, y2, ms)
    }

    internal fun restTypeText(text: String, id: String?): String {
        requireUi()?.let { return it }
        return EgBodyA11y.typeInto(id, text)
    }

    internal fun restKey(action: String): String {
        requireUi()?.let { return it }
        return EgBodyA11y.global(action)
    }

    internal fun restScreenshot(maxWidth: Int): Map<String, Any?> {
        requireUi()?.let { return mapOf("ok" to false, "error" to it) }
        return parseImg(EgBodyA11y.screenshot(maxWidth, 72))
    }

    internal fun restUi(max: Int, depth: Int): String {
        requireUi()?.let { return it }
        return EgBodyA11y.tree(max, depth)
    }

    internal fun restApps(q: String): String = listApps(q, 40)

    internal fun restLaunch(target: String): String = launchApp(target)

    internal fun restState(): String = bodyStateText()

    // ============================================================ 内部实现

    private fun requireUi(): String? =
        if (EgBodyA11y.connected()) null else "无障碍未开启：调 perm_open 传 a11y 拉起系统页，让用户开启。"

    private fun requireShell(): String? =
        if (Gate.isRoot()) null
        else "当前没有 shell 执行权限（该工具需要 root；仅开启无障碍不会获得 shell 权限。免 root 请改用无障碍系列工具）。"

    private fun requireRoot(): String? =
        if (Gate.isRoot()) null else "没有 root，该工具不可用。"

    /** sh 单参数单引号转义：包裹在 `'...'` 内，内部单引号 `'\\''` 替换。 */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun levelName(): StringBuilder {
        val sb = StringBuilder()
        val c = Gate.caps()
        if (c and Gate.CAP_ROOT != 0) sb.append("root+")
        if (c and Gate.CAP_SHELL != 0) sb.append("shell+")
        if (c and Gate.CAP_UI != 0) sb.append("ui+")
        if (sb.isEmpty()) sb.append("只读") else sb.setLength(sb.length - 1)
        return sb
    }

    private fun deviceInfoText(): String {
        if (Gate.isRoot()) {
            return run(
                "echo 机型 \$(getprop ro.product.model); " +
                    "echo 品牌 \$(getprop ro.product.brand); " +
                    "echo 系统 Android \$(getprop ro.build.version.release) SDK \$(getprop ro.build.version.sdk); " +
                    "echo 分辨率 \$(wm size | tr -d '\\n'); " +
                    "echo 电量 \$(dumpsys battery | grep -m1 level)"
            )
        }
        val dm: DisplayMetrics = ctx.resources.displayMetrics
        return "机型 ${Build.MODEL}\n品牌 ${Build.BRAND}" +
            "\n系统 Android ${Build.VERSION.RELEASE} SDK ${Build.VERSION.SDK_INT}" +
            "\n分辨率 ${dm.widthPixels}x${dm.heightPixels}" +
            "\n无障碍 ${if (EgBodyA11y.connected()) "已开启" else "未开启"}" +
            "\n能力 ${levelName()}"
    }

    /** 反射弧：动作之后等一小会儿，把当下的前台一起回给 AI。 */
    private fun observe(head: String): String {
        try { Thread.sleep(280) } catch (_: InterruptedException) {}
        val pkg = EgBodyA11y.activePkg()
        val cls = EgBodyA11y.cls()
        return head + "\n前台 " + (if (pkg.isEmpty()) "未知" else pkg) +
            (if (cls.isEmpty()) "" else " · " + shortCls(cls))
    }

    private fun bodyStateText(): String {
        val sb = StringBuilder()
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager?
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager?
        sb.append("屏幕 ").append(if (pm != null && pm.isInteractive()) "亮" else "灭").append('\n')
        sb.append("锁屏 ").append(if (km != null && km.isKeyguardLocked()) "锁定" else "未锁").append('\n')
        val fg = EgBodyA11y.activePkg()
        sb.append("前台 ").append(if (fg.isEmpty()) "未知" else fg)
            .append(' ').append(shortCls(EgBodyA11y.cls())).append('\n')

        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager?
        if (bm != null) {
            sb.append("电量 ").append(bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)).append('%')
                .append(if (bm.isCharging) " 充电中" else "").append('\n')
        }
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager?
            val n = cm?.activeNetwork
            val cap = if (n == null) null else cm?.getNetworkCapabilities(n)
            var net = "无"
            if (cap != null) {
                net = when {
                    cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                    cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                    else -> "无"
                }
            }
            sb.append("网络 ").append(net).append(" · ").append(Gate.lanIp()).append('\n')
        } catch (_: Throwable) {
        }
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager?
            if (am != null) {
                sb.append("媒体音量 ").append(am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC))
                    .append('/').append(am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)).append('\n')
            }
            sb.append("亮度 ").append(
                Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            ).append('\n')
        } catch (_: Throwable) {
        }
        val dm = ctx.resources.displayMetrics
        sb.append("分辨率 ").append(dm.widthPixels).append('x').append(dm.heightPixels).append('\n')
        sb.append("能力 ").append(levelName()).append(" · 工具 ").append(TOTAL_TOOLS)
        return sb.toString()
    }

    private fun recentApps(minutes: Int, limit: Int): String {
        if (!Gate.usageGranted(ctx)) {
            return "没有「使用情况访问」权限：调 perm_open 传 usage 拉起系统页，给 EGBox 打开后我再读。"
        }
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager?
            ?: return "系统没有 UsageStats 服务"
        val now = System.currentTimeMillis()
        val from = now - minutes.coerceAtLeast(1) * 60_000L
        val list = usm.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_DAILY, from, now)
        if (list.isNullOrEmpty()) return "这段时间没有使用记录"
        val sorted = list.filter { it.lastTimeUsed >= from }
            .sortedByDescending { it.lastTimeUsed }
        val pm = ctx.packageManager
        val sb = StringBuilder()
        var n = 0
        for (u in sorted) {
            if (n++ >= limit.coerceAtLeast(1)) break
            val pkg = u.packageName
            val label = try {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            } catch (_: Throwable) {
                pkg
            }
            sb.append(tsOf(u.lastTimeUsed * 1_000_000L)).append("  ")
                .append(label).append("  ").append(pkg).append('\n')
        }
        return if (sb.isEmpty()) "这段时间没有前台记录" else sb.toString()
    }

    private fun listApps(q: String, limit: Int): String {
        val pm = ctx.packageManager
        val visible = Gate.appCount(ctx)
        if (visible <= 10) {
            return "只看到 $visible 个应用，被 ROM 的「应用列表」权限拦住了。" +
                "调 perm_open 传 apps 拉起系统弹窗，让用户点允许；已拒绝过的要去 权限 → 应用列表 手动开。"
        }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val list = pm.queryIntentActivities(main, PackageManager.MATCH_ALL)
        val key = q.trim().lowercase()
        val lines = TreeSet<String>()
        for (ri in list) {
            val pkg = ri.activityInfo.packageName
            val label = ri.loadLabel(pm).toString()
            if (key.isNotEmpty() && !label.lowercase().contains(key) && !pkg.lowercase().contains(key)) continue
            lines.add("$label  $pkg")
            if (lines.size >= limit.coerceAtLeast(1) * 3) break
        }
        val sb = StringBuilder()
        var n = 0
        for (l in lines) {
            if (n++ >= limit.coerceAtLeast(1)) break
            sb.append(l).append('\n')
        }
        return if (sb.isEmpty()) "没有匹配的应用" else sb.toString()
    }

    private fun launchApp(target: String): String {
        val t = target.trim()
        if (t.isEmpty()) return "缺少包名或应用名"
        val pm = ctx.packageManager
        var i: Intent? = if (t.contains(".")) pm.getLaunchIntentForPackage(t) else null
        if (i == null) i = byLabel(pm, t)
        if (i == null) return "找不到可启动的应用：$t"
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(i)
            "已启动 ${i.component?.flattenToShortString()}"
        } catch (e: Throwable) {
            "启动失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun byLabel(pm: PackageManager, label: String): Intent? {
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (ri in pm.queryIntentActivities(main, PackageManager.MATCH_ALL)) {
            if (ri.loadLabel(pm).toString().equals(label, ignoreCase = true)) {
                return Intent().apply {
                    setClassName(ri.activityInfo.packageName, ri.activityInfo.name)
                }
            }
        }
        return null
    }

    private fun openUrl(url: String): String {
        if (url.isEmpty()) return "缺少 url"
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            "已打开 $url"
        } catch (e: Throwable) {
            "打开失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun sessionsLogs(limit: Int): Map<String, Any?> {
        val eff = limit.coerceIn(50, 200)
        val q = JSONObject().put("limit", eff).put("order", "newest")
        val page = try { JSONObject(EgLog.query(ctx, q.toString())) } catch (_: Throwable) { JSONObject() }
        val items = page.optJSONArray("items") ?: JSONArray()
        val agg = LinkedHashMap<String, IntArray>()
        val lastTs = LinkedHashMap<String, Long>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val sid = o.optString("session", "")
            if (sid.isEmpty()) continue
            val c = agg.getOrPut(sid) { IntArray(2) }
            c[0]++
            val lv = o.optString("level", "")
            if (lv == "error" || lv == "fatal") c[1]++
            val ts = o.optLong("ts_ns")
            val old = lastTs[sid]
            if (old == null || ts > old) lastTs[sid] = ts
        }
        val out = ArrayList<Map<String, Any?>>()
        for ((sid, c) in agg) {
            out.add(
                mapOf(
                    "session" to sid,
                    "count" to c[0],
                    "errors" to c[1],
                    "last_ns" to (lastTs[sid] ?: 0L)
                )
            )
        }
        return mapOf("sessions" to out, "scanned" to items.length())
    }

    private fun adbStatusText(): String {
        val p = Gate.port(ctx)
        return "端口 $p${if (Gate.portOpen(p)) " 监听中" else " 未监听"}" +
            "\n模式 ${if (Gate.adbAuto(ctx)) "auto（进出前台自动开关）" else "manual"}" +
            "\n密钥 ${Gate.listKeys(ctx).size} 条" +
            "\nroot ${if (Gate.isRoot()) "可用" else "不可用"}" +
            "\n局域网 ${Gate.lanIp()}"
    }

    private fun run(cmd: String): String {
        EgLog.diag(ctx, "egbox", "debug", "shell exec", JSONObject().put("cmdLen", cmd.length))
        val r = Gate.exec(ctx, cmd)
        val out = r.all().trim()
        if (!r.ok()) {
            return "[exit ${r.code}] ${out.ifBlank { "命令执行失败" }}"
        }
        return out.ifEmpty { "ok" }
    }

    private fun guideText(topic: String): String {
        val t = topic.trim().lowercase()
        val ui = EgBodyA11y.connected()
        val root = Gate.isRoot()
        val dm: DisplayMetrics = ctx.resources.displayMetrics
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager?

        val sb = StringBuilder()
        sb.append("我是 ${Build.MODEL}，Android ${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}），屏幕 ")
            .append(dm.widthPixels).append('x').append(dm.heightPixels).append("。\n")
        sb.append("现在：屏幕").append(if (pm != null && pm.isInteractive()) "亮着" else "灭着")
            .append("，前台 ").append(if (EgBodyA11y.activePkg().isEmpty()) "未知" else EgBodyA11y.activePkg())
            .append("，无障碍").append(if (ui) "已开" else "未开")
            .append("，root").append(if (root) "可用" else "不可用")
            .append("，能力 ").append(levelName()).append("。\n")

        if (t == "a11y" || t == "ui" || t == "all") {
            sb.append("\n## 无障碍：身体的手和眼\n")
                .append("它是唯一必需的基础权限，没有它我只能读 MCP 状态，碰不到屏幕。\n")
                .append("拿不到时：调 perm_open 传 \"a11y\"，直接从 MCP 内部拉起系统无障碍页，不用模拟点击。\n")
                .append("然后告诉用户：在列表里找到 EGBox，打开开关。开完不用重启，我立刻就能用。\n之后所有权限都由我自己点，不需要用户再动手。\n")
                .append("开了之后：ui_tree 读控件树，find 按文字找，tap 传节点 id 最稳，")
                .append("type_text 写输入框，key 做返回/主页，screenshot 免授权截图。\n")
            if (!ui) sb.append("\n现在无障碍是关的，先做上面这一步。\n")
        }
        if (t == "root" || t == "all") {
            sb.append("\n## root 通道：固定 5555\n")
                .append(if (root) "su 可用。\n" else "当前没有 su，需要用户在 root 管理器里给 EGBox 授权。\n")
                .append("root_status  看 su / 管理器 / SELinux\n")
                .append("adb_open     拉起 adbd 并把 persist.adb.tcp.port 固定成 5555\n")
                .append("adb_status   端口、模式、密钥数\n")
                .append("submit_key   把客户端的 adbkey.pub 整行写进 adb_keys\n")
                .append("key_list     看已导入的密钥指纹\n")
                .append("adb_close    关端口；port_fix 只固定端口不重启 adbd\n")
        }
        if (t == "wireless" || t == "all") {
            sb.append("\n## 免 root 说明\n")
                .append("当前未内置无线调试配对通道，shell/input/settings/screencap 命令工具均需 root。\n")
                .append("免 root 请直接使用无障碍工具（ui_tree / tap / swipe / type_text / key / screenshot，topic=a11y 查看说明）。\n")
        }
        if (t == "mcp" || t == "all") {
            sb.append("\n## 日志（EGLC 内核）\n")
                .append("triage / query_logs / sessions / stats / export_logs 直接读本机日志目录，不需要另跑 eglc-mcp。\n")
                .append("query_logs 支持 kind、级别区间、纳秒时间、action_prefix、keyword、session、limit、cursor、order。\n")
            val ep = EgboxServer.endpoint(ctx)
            sb.append("\n## 接入\n")
                .append("POST $ep\n")
                .append("Authorization: Bearer <令牌> · Content-Type: application/json\n")
                .append("首次按 tools/list → guide → body_state → ui_tree 走一遍。\n")
            sb.append("\n## 浏览器与容器 CLI（免 root）\n")
                .append("browser_status / browser_mode / browser_open / browser_snapshot / browser_click / browser_fill / browser_press / browser_scroll / browser_wait / browser_eval / browser_tabs / browser_screenshot：控制 EGBox 容器内的 Chromium（需先在 EGBox 的「应用」页 Chromium 浏览器条目安装并运行；有头登录由用户在该条目的「登录」弹层完成）。\n")
                .append("cli_list / cli_run / container_exec：在 Debian 容器内免 root 调用内置 CLI 或执行任意 shell 命令。\n")
        }
        return sb.toString()
    }

    private fun parseImg(encoded: String): Map<String, Any?> {
        if (encoded.startsWith("截图失败") || encoded.startsWith("IMG|").not()) {
            return mapOf("ok" to false, "error" to encoded)
        }
        val p = encoded.split("|", limit = 3)
        return mapOf(
            "ok" to true,
            "mime" to (if (p.size > 1) p[1] else "image/jpeg"),
            "base64" to (if (p.size > 2) p[2] else "")
        )
    }

    private fun tsOf(ns: Long): String {
        if (ns <= 0) return "-"
        val f = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        f.timeZone = java.util.TimeZone.getDefault()
        return f.format(Date(ns / 1_000_000L))
    }

    private fun shortCls(cls: String?): String {
        if (cls == null) return ""
        val i = cls.lastIndexOf('.')
        return if (i >= 0) cls.substring(i + 1) else cls
    }

    private inline fun <T> measure(name: String, block: () -> T): T {
        val start = System.currentTimeMillis()
        return try {
            val r = block()
            val ms = System.currentTimeMillis() - start
            EgLog.event(ctx, "tool.call", "none", name, JSONObject().put("tool", name).put("ok", true).put("ms", ms))
            r
        } catch (t: Throwable) {
            val ms = System.currentTimeMillis() - start
            EgLog.event(
                ctx, "tool.error", "fail", name,
                JSONObject().put("tool", name).put("ok", false).put("ms", ms)
                    .put("errorType", t.javaClass.simpleName)
            )
            throw t
        }
    }

    companion object {
        /** 契约 §4：61 个工具（原有 43 + 浏览器 15 + 容器 CLI 3）。 */
        const val TOTAL_TOOLS = 61
    }
}
