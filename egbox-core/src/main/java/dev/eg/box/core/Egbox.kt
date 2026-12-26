package dev.eg.box.core

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import io.github.elegantgeek.egk.Egk
import io.github.elegantgeek.egk.EgkConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 网卡枚举条目（供设置页勾选远程访问地址）。 */
data class McpNetAddr(
    val address: String,
    val iface: String,
    val label: String,
    val isLoopback: Boolean,
)

/**
 * EGBox 门面（契约 §5）：UI 唯一入口。所有方法同步返回，耗时操作内部丢后台线程。
 */
object Egbox {

    private const val PKG = "eg.box.app"
    private const val PREFIX = "/data/data/eg.box.app/files/usr"

    @Volatile private var inited = false
    @Volatile private var appContext: Context? = null
    @Volatile private var toastListener: ((String) -> Unit)? = null

    // 快照轮询（UI 每 ~1.5s 一次）的短 TTL 缓存：避免每轮读日志盘 / 重算统计。
    @Volatile private var statsCache: String = ""
    @Volatile private var statsCacheAt: Long = 0

    // ------------------------------------------------------------ 生命周期

    /** Application.onCreate 调用：建目录、打开 EGLC、接 EGK 保活、写初始 event。 */
    fun init(app: Application) {
        if (inited) return
        try {
            appContext = app.applicationContext
            EgLog.open(app)
            // 升级清理：立刻停掉旧版遗留的「EGBox 桥服务」前台通知与渠道，只保留 EGK 保活通知
            cleanupLegacyBridgeNotification(app)
            // Persisted keep-alive switch (default off until the user enables it in Settings).
            val prefs = app.getSharedPreferences("egbox", Context.MODE_PRIVATE)
            val controller = object : EgkConfig.EnabledController {
                override fun isEnabled(): Boolean = prefs.getBoolean("egk.enabled", false)
                override fun setEnabled(enabled: Boolean) {
                    prefs.edit().putBoolean("egk.enabled", enabled).apply()
                }
            }
            val config = EgkConfig.Builder()
                .useBuiltInService()
                .projectName("EGBox")
                .enabledController(controller)
                .build()
            Egk.init(app, config)
            EgLog.open(app)
            // 对账上次进程退出时遗留的安装/登录 busy 状态（后台执行，不阻塞主线程）
            Thread { runCatching { AppInstaller.reconcileStartup(app.applicationContext) } }
                .apply { isDaemon = true; start() }
            // 兜底清理上次进程退出时可能残留的容器内浏览器进程（后台执行，不阻塞主线程）
            Thread { runCatching { BrowserManager.cleanupOrphansAsync(app.applicationContext) } }
                .apply { isDaemon = true; start() }
            EgLog.event(app, "app.start", "start", "EGBox core init", null)
            inited = true
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "Egbox.init failed", t)
        }
    }

    /** 转发 EGK 前台活动回调。 */
    fun onForegroundActivity(activity: Activity) {
        try {
            Egk.onForegroundActivity(activity, Egk.isEnabled())
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "onForegroundActivity failed", t)
        }
    }

    // ------------------------------------------------------------ 服务

    /** 启动桥：直接进程内运行 EGM/REST，不再拉起独立 FGS，不再发第二条常驻通知。 */
    fun startServer(ctx: Context) {
        cleanupLegacyBridgeNotification(ctx)
        EgboxServer.start(ctx)
    }

    fun stopServer(ctx: Context) = EgboxServer.stop(ctx)

    private fun cleanupLegacyBridgeNotification(ctx: Context) {
        try {
            ctx.stopService(Intent().setClassName(ctx.packageName, "dev.eg.box.core.EgboxService"))
        } catch (_: Throwable) {}
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancel(4100)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.deleteNotificationChannel("egbox_bridge")
            }
        } catch (_: Throwable) {}
    }

    fun isServerRunning(ctx: Context): Boolean = EgboxServer.isRunning()

    /** 换令牌并重启服务，返回新 token。 */
    fun rotateToken(ctx: Context): String = EgboxServer.rotateToken(ctx)

    // ------------------------------------------------------------ 远程 MCP 网络

    fun mcpRemoteEnabled(ctx: Context): Boolean = EgboxServer.remoteEnabled(ctx)

    fun mcpRemoteIps(ctx: Context): List<String> = EgboxServer.remoteIps(ctx)

    fun mcpNetAddresses(): List<McpNetAddr> =
        EgboxServer.listAddresses().map { McpNetAddr(it.address, it.interfaceName, it.displayName, it.isLoopback) }

    fun setMcpRemote(ctx: Context, enabled: Boolean, ips: List<String>) =
        EgboxServer.applyNetworkConfig(ctx, enabled, ips)

    fun maskToken(token: String): String = EgboxServer.maskToken(token)

    fun mcpEndpoints(ctx: Context): List<String> = EgboxServer.endpoints

    /** 面向云端 Agent 的接入提示词（含完整令牌，仅用于用户点击复制动作，切勿写日志/打印）。 */
    fun cloudAgentPrompt(ctx: Context): String {
        val endpoints = EgboxServer.endpoints
        val remote = endpoints.firstOrNull { !it.startsWith("http://127.0.0.1") }
        val preferred = remote ?: endpoints.firstOrNull()
            ?: "http://127.0.0.1:${if (EgboxServer.mcpPort > 0) EgboxServer.mcpPort else 7787}/mcp"
        val token = EgboxServer.getToken(ctx)
        return buildString {
            append("MCP 名称: EGBox\n")
            append("MCP 地址: $preferred\n")
            append("鉴权令牌: $token\n")
            append("传输方式: Streamable HTTP（请求头 Authorization: Bearer 令牌）\n")
            append("可用工具组: 设备远控（ui_tree / tap / screenshot 等）、浏览器控制（browser_status / browser_open / browser_snapshot 等）、容器 CLI（cli_list / cli_run / container_exec）\n")
            append("说明: 仅同一 EasyTier 网络内可访问，请妥善保管令牌。")
        }
    }

    // ------------------------------------------------------------ 浏览器（BrowserManager 由浏览器模块实现）

    fun browserStatus(ctx: Context): JSONObject = BrowserManager.status(ctx)

    fun browserRefresh(ctx: Context): JSONObject = BrowserManager.refreshStatus(ctx)

    fun browserInstall(ctx: Context) = BrowserManager.install(ctx)

    fun browserUninstall(ctx: Context) = BrowserManager.uninstall(ctx)

    fun browserStartHeadless(ctx: Context) = BrowserManager.startHeadless(ctx)

    fun browserStartHeaded(ctx: Context) = BrowserManager.startHeaded(ctx)

    fun browserStop(ctx: Context) = BrowserManager.stop(ctx)

    /** 阻塞启动有头模式（供登录弹层等待结果）；返回 `{ok, mode?, error?}`。 */
    fun browserStartHeadedSync(ctx: Context): JSONObject = BrowserManager.startHeadedSync(ctx)

    /** 阻塞启动无头模式；返回 `{ok, mode?, error?}`。 */
    fun browserStartHeadlessSync(ctx: Context): JSONObject = BrowserManager.startHeadlessSync(ctx)

    /** 阻塞停止浏览器；返回 `{ok, error?}`。 */
    fun browserStopSync(ctx: Context): JSONObject = BrowserManager.stopSync(ctx)

    /** 在容器内 Chromium 中打开指定链接（CDP）；返回 `{ok, url?, title?, error?}`。 */
    fun browserOpenUrl(url: String, newTab: Boolean = true): JSONObject = BrowserManager.openUrlSync(url, newTab)

    /** 给 AI 的连接提示词：端点、令牌、自查顺序、权限引导。 */
    fun aiPrompt(ctx: Context): String {
        val token = EgboxServer.getToken(ctx)
        val loopback = "http://127.0.0.1:${if (EgboxServer.mcpPort > 0) EgboxServer.mcpPort else 7787}/mcp"
        val rest = "http://127.0.0.1:${if (EgboxServer.restPort > 0) EgboxServer.restPort else 7788}"
        val allEndpoints = EgboxServer.endpoints.ifEmpty { listOf(loopback) }
        return buildString {
            append("你正在通过 EGBox 本地桥控制这台 Android 设备。\n")
            append("MCP 端点：\n")
            allEndpoints.forEach { append("· ").append(it).append("\n") }
            append("REST 端点：$rest\n")
            append("鉴权：Authorization: Bearer $token\n")
            append("首次接入顺序：tools/list → guide → body_state → ui_tree。\n")
            append("每次点击/滑动/输入后，调 body_state 或 events_since 自查前台应用与结果。\n")
            append("无障碍是基础权限：未开启时调 perm_open 传 a11y 拉起系统页让用户开启，再重试界面操作。\n")
            append("root / shell 工具在未授权时会返回不可用提示，不要反复重试。\n")
            append("除设备远控外，还提供浏览器控制（browser_*）与容器 CLI（cli_* / container_exec）工具。\n")
            append("日志：triage / query_logs / sessions / stats / export_logs 直接读本机 EGLC 目录。")
        }
    }

    fun setKeepAlive(ctx: Context, enabled: Boolean) {
        try {
            Egk.setEnabled(enabled)
            EgLog.event(
                ctx, if (enabled) "keepalive.enabled" else "keepalive.disabled",
                "none", "keepAlive=$enabled", null
            )
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "setKeepAlive failed", t)
        }
    }

    fun openPermissionPage(ctx: Context, target: String) = Gate.openPermissionPage(ctx, target)

    // ------------------------------------------------------------ 日志直通

    fun logQuery(ctx: Context, queryJson: String): String = EgLog.query(ctx, queryJson)

    fun logExport(ctx: Context): String = EgLog.export(ctx, null)

    fun logStats(ctx: Context): String = EgLog.stats(ctx)

    fun logTriage(ctx: Context): String = EgLog.triage(ctx)

    fun logClear(ctx: Context): String = EgLog.clear(ctx, 0)

    /** 3 参：action / message / fieldsJson。 */
    fun logEvent(ctx: Context, action: String, message: String, fieldsJson: String = "{}") {
        EgLog.event(ctx, action, "none", message, parseFields(fieldsJson))
    }

    /** 4 参：action / phase / message / fieldsJson（MainActivity 使用）。 */
    fun logEvent(ctx: Context, action: String, phase: String, message: String, fieldsJson: String = "{}") {
        EgLog.event(ctx, action, phase, message, parseFields(fieldsJson))
    }

    fun logDiag(ctx: Context, level: String, tag: String, message: String) {
        EgLog.diag(ctx, tag, level, message, null)
    }

    // ------------------------------------------------------------ 容器（子代理 I 实现）

    fun containerInstall(ctx: Context) = ContainerManager.install(ctx)

    fun containerRebuild(ctx: Context) = ContainerManager.rebuild(ctx)

    fun containerDelete(ctx: Context) = ContainerManager.delete(ctx)

    fun containerEnterCommand(): String = ContainerManager.enterCommand(appContext ?: ctxFallback())

    fun containerExec(ctx: Context, script: String): String = ContainerManager.exec(ctx, script)

    // ------------------------------------------------------------ 应用安装器（子代理 I 实现）

    fun installApp(ctx: Context, id: String) = AppInstaller.install(ctx, id)

    fun updateApp(ctx: Context, id: String) = AppInstaller.update(ctx, id)

    fun uninstallApp(ctx: Context, id: String) = AppInstaller.uninstall(ctx, id)

    fun loginApp(ctx: Context, id: String, force: Boolean = false) = AppInstaller.login(ctx, id, force)

    fun cancelLoginApp(ctx: Context, id: String) = AppInstaller.cancelLogin(ctx, id)

    fun loginState(ctx: Context, id: String): JSONObject = AppInstaller.loginState(ctx, id)

    /** 无头后台运行应用（不打开 TermuxActivity），必要时通过 [onNeedLogin] 回调通知 UI 打开登录弹窗。 */
    fun runApp(ctx: Context, id: String, onNeedLogin: (() -> Unit)? = null) =
        AppInstaller.runApp(ctx, id, onNeedLogin)

    /** 停止该应用的后台无头运行（回收保活 proot 与后台守护），不影响扫码登录与 MCP 桥服务。 */
    fun stopApp(ctx: Context, id: String) = AppInstaller.stopApp(ctx, id)

    fun saveQrToPictures(ctx: Context, srcPath: String, fileName: String): String =
        QrStore.saveToPictures(ctx, srcPath, fileName)

    fun runAppCommand(ctx: Context, id: String): String = AppInstaller.runCommand(ctx, id)

    fun addCustomApp(ctx: Context, name: String, installCmd: String, runCmd: String, loginCmd: String): String =
        AppInstaller.addCustom(ctx, name, installCmd, runCmd, loginCmd)

    fun refreshCatalog(ctx: Context): String = AppInstaller.refresh(ctx)

    // ------------------------------------------------------------ 宿主 Shell 入口

    /**
     * 打开宿主交互 Shell；command 非空时经 TermuxService 在新会话内执行 `-lc <command>`。
     * TermuxService 的 session_action=0 内部已负责拉起 TermuxActivity，这里不再重复 startActivity。
     */
    fun openTerminal(ctx: Context, command: String = "") {
        val home = File(ctx.filesDir, "home").absolutePath
        if (command.isNotBlank()) {
            try {
                val svc = Intent("eg.box.app.service_execute").apply {
                    setClassName(PKG, "com.termux.app.TermuxService")
                    setData(Uri.parse("eg.box.app.file://$PREFIX/bin/bash"))
                    putExtra(
                        "eg.box.app.execute.arguments",
                        arrayOf("-lc", command)
                    )
                    putExtra("eg.box.app.execute.cwd", home)
                    // TermuxService 以 getStringExtra 读取 session_action；0 = 新开会话并打开 Activity。
                    putExtra("eg.box.app.execute.session_action", "0")
                }
                ContextCompatStartForeground(ctx, svc)
                return
            } catch (t: Throwable) {
                android.util.Log.e("EGBox", "terminal service exec failed", t)
            }
        }
        try {
            val act = Intent(Intent.ACTION_MAIN).apply {
                setClassName(PKG, "com.termux.app.TermuxActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(act)
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "terminal activity open failed", t)
        }
    }

    // ------------------------------------------------------------ 应用内 PTY 面板启动参数

    /**
     * 本地真 PTY 会话启动参数（供 TerminalSession 构造）。
     *
     * @param shellPath 宿主侧 shell 绝对路径
     * @param cwd       子进程工作目录
     * @param args      argv（`args[0]` 为 shell 名）
     * @param env       `"KEY=VALUE"` 环境变量数组
     */
    data class PtyLaunchSpec(
        val shellPath: String,
        val cwd: String,
        val args: Array<String>,
        val env: Array<String>,
    )

    /** 容器是否已初始化就绪（UI 在未就绪时 Toast 提示而不弹空面板）。 */
    fun isContainerReady(ctx: Context): Boolean = ContainerManager.isReady(ctx)

    /**
     * 构造本地真 PTY 中运行「容器内 innerCommand」的启动参数（供 TerminalSession 使用）。
     * innerCommand 为容器内 shell 命令串（如 "codebuddy login"）。
     */
    fun buildContainerPtyLaunch(ctx: Context, innerCommand: String): PtyLaunchSpec {
        val prefix = RecipeRunner.prefix(ctx).absolutePath
        val egbox = RecipeRunner.egboxDir(ctx).absolutePath
        val home = RecipeRunner.home(ctx).absolutePath
        val bin = RecipeRunner.binDir(ctx).absolutePath
        val bind = "--bind ${ShellRunner.shQuote("$egbox:/mnt/egbox")} --bind ${ShellRunner.shQuote("$home:/root")}"
        val pd = ShellRunner.shQuote("$bin/proot-distro")
        // bash -l 会经 /etc/profile 重置 PATH，显式补齐容器内 npm/opencode/本地 bin 目录确保命令可达。
        val innerWithPath =
            "export PATH=/usr/local/bin:/opt/egnode/bin:/opt/egbox-npm/bin:/root/.opencode/bin:/root/.local/bin:\$PATH; $innerCommand"
        var outerCmd = "$pd login debian $bind -- bash -lc ${ShellRunner.shQuote(innerWithPath)}"
        if (ShellRunner.rootMode(ctx)) {
            // 与 ShellRunner.run 一致：先 export 环境变量再以 su -c 执行目标命令串。
            val env = ShellRunner.buildEnvironmentMap(ctx)
            val exports = env.entries.joinToString(" ") { (k, v) ->
                "export ${k}=${ShellRunner.shQuote(v)}"
            }
            outerCmd = "su -c ${ShellRunner.shQuote("$exports; $outerCmd")}"
        }
        val shellPath = File(prefix, "bin/bash").absolutePath
        val homeDir = File(ctx.filesDir, "home").apply { mkdirs() }
        val cwd = if (homeDir.exists()) homeDir.absolutePath else ctx.filesDir.absolutePath
        val env = ShellRunner.buildEnvironmentMap(ctx)
            .entries.sortedBy { it.key }
            .map { "${it.key}=${it.value}" }
            .toTypedArray()
        return PtyLaunchSpec(
            shellPath = shellPath,
            cwd = cwd,
            args = arrayOf("bash", "-l", "-c", outerCmd),
            env = env,
        )
    }

    /** 应用在容器内登录时应执行的内部命令串（不含 proot-distro 包装）。 */
    fun containerAppLoginInnerCommand(ctx: Context, id: String): String {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: return ""
        val login = recipe.optJSONObject("login") ?: JSONObject()
        login.optString("cmd").trim().takeIf { it.isNotEmpty() }?.let { return it }
        login.optString("url").trim().takeIf { it.isNotEmpty() }?.let { return it }
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        return if (bins.length() > 0) bins.optString(0) else ""
    }

    /** 应用在容器内运行（「运行」面板）时应执行的内部命令串（不含 proot-distro 包装）。 */
    fun containerAppRunInnerCommand(ctx: Context, id: String): String {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: return ""
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        val bins0 = if (bins.length() > 0) bins.optString(0) else ""
        if (recipe.optString("type") == "custom") {
            return recipe.optString("runCmd").ifBlank { bins0 }
        }
        val rec = RecipeRunner.readApps(ctx).optJSONObject("apps")?.optJSONObject(id)
        rec?.optString("run")?.takeIf { it.isNotBlank() }?.let { return it }
        recipe.optString("runCmd").takeIf { it.isNotBlank() }?.let { return it }
        return bins0
    }

    /** 持久化写入该应用的 loggedIn 状态到 apps.json（加锁原子写），供 UI 卡片显示「已登录」。 */
    fun markAppLoggedIn(ctx: Context, id: String, loggedIn: Boolean) =
        AppInstaller.markLoggedIn(ctx, id, loggedIn)

    // ------------------------------------------------------------ 快照

    /** 组装契约 §5 的 snapshot JSON。 */
    fun snapshotJson(ctx: Context): String {
        val root = JSONObject()
        val versionName = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "1.0.3-egbox"
        root.put("version", versionName)
        root.put("pkg", PKG)
        root.put("prefix", PREFIX)

        val device = JSONObject()
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
        root.put("device", device)

        val prefixDir = File(ctx.filesDir, "usr")
        root.put("bootstrap", JSONObject().put("installed", prefixDir.exists()))

        val keepAlive = JSONObject()
        var kaActive = false
        try {
            keepAlive.put("enabled", Egk.isEnabled())
            kaActive = Egk.diagnostics().active
        } catch (_: Throwable) {
            keepAlive.put("enabled", false)
        }
        keepAlive.put("running", kaActive)
        root.put("keepAlive", keepAlive)

        val mcpUrl = "http://127.0.0.1:${EgboxServer.mcpPort.coerceAtLeast(7787)}/mcp"
        val restUrl = "http://127.0.0.1:${EgboxServer.restPort.coerceAtLeast(7788)}"
        val server = JSONObject()
            .put("running", EgboxServer.isRunning())
            .put("starting", EgboxServer.starting)
            .put("error", EgboxServer.lastError)
            .put("mcpPort", EgboxServer.mcpPort)
            .put("restPort", EgboxServer.restPort)
            .put("mcpUrl", mcpUrl)
            .put("restUrl", restUrl)
            .put("token", EgboxServer.getToken(ctx))
            .put("prompt", aiPrompt(ctx))
            .put("tools", EgboxTools.TOTAL_TOOLS)
            .put("a11y", EgBodyA11y.connected())
            .put("remoteEnabled", EgboxServer.remoteEnabled(ctx))
            .put("remoteIps", JSONArray(EgboxServer.remoteIps(ctx)))
            .put("mode", EgboxServer.modeName)
            .put("endpoints", JSONArray(EgboxServer.endpoints.ifEmpty { listOf(mcpUrl) }))
            .put("tokenMasked", maskToken(EgboxServer.getToken(ctx)))
            .put("cloudPrompt", cloudAgentPrompt(ctx))
        root.put("server", server)

        root.put("browser", runCatching { BrowserManager.status(ctx) }.getOrElse { JSONObject() })

        val perms = JSONObject()
            .put("a11y", EgBodyA11y.connected())
            .put("root", JSONObject()
                .put("granted", Gate.rootCachedOrProbe())
                .put("detail", Gate.rootDetailCached(ctx)))
            .put("shizuku", ShizukuGate.isGranted())
            .put("notif", Gate.notifEnabled(ctx))
            .put("batteryIgnored", Gate.batteryIgnored(ctx))
            .put("usage", Gate.usageGranted(ctx))
            .put("installedApps", Gate.appCount(ctx) > 10)
        root.put("perms", perms)

        root.put("logs", logsSnapshot(ctx))

        root.put("container", ContainerManager.state(ctx))

        val apps: JSONArray = AppInstaller.installed(ctx)
        root.put("apps", apps)
        val catalog: JSONArray = AppInstaller.catalog(ctx)
        root.put("catalog", catalog)

        return root.toString()
    }

    fun toastEvent(msg: String) {
        try {
            val l = toastListener
            if (l != null) {
                l.invoke(msg)
                return
            }
            val ctx = appContext ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    fun setToastListener(listener: ((String) -> Unit)?) {
        toastListener = listener
    }

    // ------------------------------------------------------------ 内部

    private fun logsSnapshot(ctx: Context): JSONObject {
        val now = System.currentTimeMillis()
        val statsRaw = if (statsCache.isNotEmpty() && now - statsCacheAt < 3_000L) statsCache
        else EgLog.stats(ctx).also { statsCache = it; statsCacheAt = now }
        val stats = try { JSONObject(statsRaw) } catch (_: Throwable) { JSONObject() }
        val st = if (stats.has("stats")) stats.optJSONObject("stats") ?: JSONObject() else stats
        return JSONObject()
            .put("dir", EgLog.logsDir(ctx).absolutePath)
            .put("records", st.optLong("records", 0))
            .put("bytes", st.optLong("bytes", 0))
            .put("segments", st.optLong("segments", 0))
            .put("from_ns", st.optLong("oldest_ns", st.optLong("from_ns", 0)))
            .put("to_ns", st.optLong("newest_ns", st.optLong("to_ns", 0)))
            .put("dropped", st.optLong("dropped", 0))
            .put("level", "info")
    }

    private fun ctxFallback(): Context =
        appContext ?: throw IllegalStateException("Egbox.init 尚未调用")

    private fun parseFields(fieldsJson: String?): JSONObject? {
        if (fieldsJson.isNullOrBlank()) return null
        return try { JSONObject(fieldsJson) } catch (_: Throwable) { null }
    }

    private fun ContextCompatStartForeground(ctx: Context, intent: Intent) {
        androidx.core.content.ContextCompat.startForegroundService(ctx, intent)
    }
}
