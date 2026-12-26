package dev.eg.box.core

import android.content.Context
import com.elegantgeek.egm.EgmNetworkAddress
import com.elegantgeek.egm.EgmNetworkMode
import com.elegantgeek.egm.EgmNetworks
import com.elegantgeek.egm.EgmServer
import com.elegantgeek.egm.EgmToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * EGBox 本地服务生命周期（契约 §3）。
 *
 * - MCP 走 EGM [EgmServer]；REST 桥走手写 [RestBridge]。
 * - 所有 start/stop/destroy 都在后台单线程 executor 上执行，绝不阻塞主线程。
 * - token 从 SharedPreferences("egbox") 读，首次生成 32 hex 并持久化。
 * - 网络模式：Loopback（仅本机）或 Selected（勾选的 EasyTier 网段 IPv4）。
 */
object EgboxServer {

    private const val PREFS = "egbox"
    private const val K_TOKEN = "bridge.token"
    private const val K_REMOTE_ENABLED = "mcp.remote.enabled"
    private const val K_REMOTE_IPS = "mcp.remote.ips"
    private const val PORT_MIN = 7787
    private const val PORT_MAX = 7889
    private const val SERVER_NAME = "egbox-body"
    private const val SERVER_VERSION = "1.0.3"
    private const val MCP_PATH = "/mcp"

    private const val INSTRUCTIONS =
        "提供本机设备远控（界面树 / 点击 / 截图等）、浏览器控制（browser_status / browser_open / browser_snapshot 等）、" +
            "容器 CLI（cli_list / cli_run / container_exec）等工具组。"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "egbox-server-lifecycle").apply { isDaemon = true }
    }

    @Volatile private var server: EgmServer? = null
    @Volatile private var rest: RestBridge? = null
    @Volatile private var tools: EgboxTools? = null

    @Volatile var running: Boolean = false
        private set
    @Volatile var starting: Boolean = false
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var mcpPort: Int = 0
        private set
    @Volatile var restPort: Int = 0
        private set
    @Volatile var addr: String = "127.0.0.1"
        private set
    @Volatile var token: String = ""
        private set
    @Volatile var clientPrompt: String = ""
        private set

    /** 当前网络模式名："loopback" / "selected"。 */
    @Volatile var modeName: String = "loopback"
        private set
    /** 完整 MCP URL 列表（http://ip:port/path），含回环。 */
    @Volatile var endpoints: List<String> = emptyList()
        private set
    /** SDK 实际绑定的 ip:port 列表（原始）。 */
    @Volatile var boundAddrs: List<String> = emptyList()
        private set

    // ------------------------------------------------------------ 配置读取

    /** 远程访问开关（是否允许同一 EasyTier 网段内的设备连接 MCP）。 */
    fun remoteEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(K_REMOTE_ENABLED, false)

    /** 已勾选的远程网卡 IPv4 列表（原始持久化值，未做合法性过滤）。 */
    fun remoteIps(ctx: Context): List<String> =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(K_REMOTE_IPS, "")
            .orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    // ------------------------------------------------------------ 生命周期

    /** 启动 MCP + REST（后台线程，返回即已排队）。 */
    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        executor.submit {
            synchronized(this) {
                if (running || starting) return@submit
                starting = true
                lastError = ""
            }
            try {
                startInternal(appCtx)
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                EgLog.event(appCtx, "mcp.fail", "fail", lastError, null)
                cleanup()
            } finally {
                starting = false
            }
        }
    }

    private fun startInternal(ctx: Context) {
        token = ensureToken(ctx)
        val freePort = findFreePort(PORT_MIN, PORT_MAX)
        if (freePort < 0) throw IllegalStateException("无可用端口 $PORT_MIN-$PORT_MAX")

        val toolSet = EgboxTools(ctx)
        tools = toolSet

        val requestedMode = resolveMode(ctx)
        val egm = try {
            buildAndStart(ctx, toolSet, requestedMode, freePort)
        } catch (t: Throwable) {
            if (requestedMode is EgmNetworkMode.Selected) {
                EgLog.event(
                    ctx, "mcp.bind.selected.fail", "warn",
                    "Selected 绑定失败，回退 Loopback: ${t.message ?: t.javaClass.simpleName}", null,
                )
                buildAndStart(ctx, toolSet, EgmNetworkMode.Loopback, freePort)
            } else {
                throw t
            }
        }

        server = egm
        mcpPort = egm.port ?: freePort
        val st = runCatching { egm.status() }.getOrNull()

        boundAddrs = st?.addrs?.takeIf { it.isNotEmpty() } ?: listOf("127.0.0.1:$mcpPort")
        val path = st?.path?.takeIf { it.isNotBlank() } ?: MCP_PATH
        endpoints = boundAddrs.map { "http://$it$path" }.distinct()
        addr = boundAddrs.firstOrNull { it.startsWith("127.0.0.1") } ?: egm.addr ?: "127.0.0.1"

        val rawMode = st?.mode.orEmpty().lowercase()
        modeName = when {
            rawMode.contains("selected") -> "selected"
            rawMode.contains("loopback") -> "loopback"
            requestedMode is EgmNetworkMode.Selected -> "selected"
            else -> "loopback"
        }
        egm.bearerToken?.takeIf { it.isNotEmpty() }?.let { token = it }

        val restBridge = RestBridge(ctx, "127.0.0.1", mcpPort + 1, token, toolSet)
        restBridge.start()
        rest = restBridge
        restPort = restBridge.port

        writeBridgeJson(ctx)
        running = true
        EgLog.event(ctx, "mcp.start", "start", "mcp up", JSONObject().put("port", mcpPort))
        EgLog.event(ctx, "rest.start", "start", "rest up", JSONObject().put("port", restPort))
    }

    private fun buildAndStart(ctx: Context, toolSet: EgboxTools, mode: EgmNetworkMode, port: Int): EgmServer {
        val egm = EgmServer.Builder().apply {
            name = SERVER_NAME
            version = SERVER_VERSION
            instructions = INSTRUCTIONS
            networkMode = mode
            this.port = port
            path = MCP_PATH
            token = this@EgboxServer.token
            maxConcurrent = 16
            addTool(toolSet, EgboxBrowserTools(ctx), EgboxCliTools(ctx))
        }.build()
        egm.start() // 阻塞至监听就绪；后台线程调用
        return egm
    }

    /** 停止 MCP + REST（后台线程）。 */
    fun stop(ctx: Context) {
        val appCtx = ctx.applicationContext
        executor.submit {
            synchronized(this) {
                if (!running && server == null && rest == null) return@submit
                running = false
            }
            try {
                rest?.stop()
                rest = null
                val s = server
                if (s != null) {
                    try { s.stop() } catch (_: Throwable) {}
                    try { s.destroy() } catch (_: Throwable) {}
                }
                server = null
                clientPrompt = ""
                EgLog.event(appCtx, "mcp.stop", "end", "mcp stopped", null)
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
    }

    /** 换令牌：生成新 token 持久化并重启服务，返回新 token。 */
    fun rotateToken(ctx: Context): String {
        val appCtx = ctx.applicationContext
        val newToken = EgmToken.generate()
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(K_TOKEN, newToken).apply()
        token = newToken
        executor.submit {
            try {
                rest?.stop(); rest = null
                server?.let { try { it.stop() } catch (_: Throwable) {}; try { it.destroy() } catch (_: Throwable) {} }
                server = null
                running = false
                startInternal(appCtx)
                EgLog.event(appCtx, "mcp.token.rotate", "end", "token rotated", null)
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                EgLog.event(appCtx, "mcp.fail", "fail", lastError, null)
            }
        }
        return newToken
    }

    /**
     * 应用远程网络配置：校验并过滤合法 IPv4，写回 prefs；
     * 服务正在运行/启动时，在后台线程按新配置重启。
     */
    fun applyNetworkConfig(ctx: Context, enabled: Boolean, ips: List<String>) {
        val appCtx = ctx.applicationContext
        val valid = sanitizeIps(ips)
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(K_REMOTE_ENABLED, enabled)
            .putString(K_REMOTE_IPS, valid.joinToString(","))
            .apply()

        if (running || starting) {
            executor.submit {
                synchronized(this) {
                    starting = true
                    lastError = ""
                }
                try {
                    rest?.stop(); rest = null
                    server?.let { try { it.stop() } catch (_: Throwable) {}; try { it.destroy() } catch (_: Throwable) {} }
                    server = null
                    running = false
                    startInternal(appCtx)
                    EgLog.event(appCtx, "mcp.network.reconfigure", "end", "network config applied", null)
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    EgLog.event(appCtx, "mcp.network.reconfigure", "fail", lastError, null)
                    cleanup()
                } finally {
                    starting = false
                }
            }
        }
    }

    fun isRunning(): Boolean = running

    fun getToken(ctx: Context): String {
        if (token.isNotEmpty()) return token
        token = ensureToken(ctx.applicationContext)
        return token
    }

    /** 令牌脱敏（仅用于界面展示，完整令牌只在用户主动复制时提供）。 */
    fun maskToken(token: String): String =
        runCatching { EgmToken.mask(token) }.getOrDefault("")

    /** 枚举本机可用网卡地址（IPv4），回环一并列出。 */
    fun listAddresses(): List<EgmNetworkAddress> =
        runCatching { EgmNetworks.allAddresses() }.getOrDefault(emptyList())

    /** 供引导文案使用的 MCP 端点。 */
    fun endpoint(ctx: Context): String {
        val p = if (mcpPort > 0) mcpPort else PORT_MIN
        return "http://127.0.0.1:$p/mcp"
    }

    // ------------------------------------------------------------ 内部

    private fun cleanup() {
        try { rest?.stop() } catch (_: Throwable) {}
        rest = null
        server?.let { try { it.stop() } catch (_: Throwable) {}; try { it.destroy() } catch (_: Throwable) {} }
        server = null
        running = false
        clientPrompt = ""
        modeName = "loopback"
        endpoints = emptyList()
        boundAddrs = emptyList()
        tools = null
    }

    private fun resolveMode(ctx: Context): EgmNetworkMode {
        val ips = sanitizeIps(remoteIps(ctx))
        return if (remoteEnabled(ctx) && ips.isNotEmpty()) EgmNetworkMode.Selected(ips)
        else EgmNetworkMode.Loopback
    }

    /** 过滤非法 IPv4、回环与 0.0.0.0，去重保序。 */
    private fun sanitizeIps(raw: List<String>): List<String> {
        val out = LinkedHashSet<String>()
        for (entry in raw) {
            val ip = entry.trim()
            if (ip.isEmpty() || ip == "0.0.0.0" || ip == "127.0.0.1") continue
            val norm = runCatching { EgmNetworks.validateIpLiteral(ip) }.getOrNull() ?: continue
            if (norm == "0.0.0.0" || norm == "127.0.0.1") continue
            out.add(norm)
        }
        return out.toList()
    }

    private fun ensureToken(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var t = p.getString(K_TOKEN, "") ?: ""
        if (t.isEmpty() || !t.startsWith("egm_")) {
            t = EgmToken.generate()
            p.edit().putString(K_TOKEN, t).apply()
        }
        return t
    }

    private fun writeBridgeJson(ctx: Context) {
        try {
            val egboxDir = EgLog.egboxDir(ctx)
            egboxDir.mkdirs()
            val f = File(egboxDir, "bridge.json")
            val obj = JSONObject()
                .put("host", "127.0.0.1")
                .put("mcp_port", mcpPort)
                .put("rest_port", restPort)
                .put("mcp", "http://127.0.0.1:$mcpPort/mcp")
                .put("rest", "http://127.0.0.1:$restPort")
                .put("token", token)
                .put("version", SERVER_VERSION)
                .put("mode", modeName)
                .put("endpoints", JSONArray(endpoints))
                .put("pid", android.os.Process.myPid())
            f.writeText(obj.toString())
            // 0600：仅所有者可读写
            f.setReadable(true, true)
            f.setWritable(true, true)
            f.setExecutable(false, true)
        } catch (t: Throwable) {
            EgLog.diag(ctx, "egbox", "warn", "bridge.json 写入失败: ${t.javaClass.simpleName}")
        }
    }

    private fun findFreePort(min: Int, max: Int): Int {
        for (p in min..max) {
            try {
                ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", p)) }
                return p
            } catch (_: Throwable) {
            }
        }
        return -1
    }
}
