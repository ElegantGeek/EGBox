package dev.eg.box.core

import android.content.Context
import com.elegantgeek.egm.EgmClientPrompt
import com.elegantgeek.egm.EgmNetworkMode
import com.elegantgeek.egm.EgmServer
import com.elegantgeek.egm.EgmToken
import org.json.JSONObject
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * EGBox 本地服务生命周期（契约 §3）。
 *
 * - MCP 走 EGM [EgmServer]；REST 桥走手写 [RestBridge]。
 * - 所有 start/stop/destroy 都在后台单线程 executor 上执行，绝不阻塞主线程。
 * - token 从 SharedPreferences("egbox") 读，首次生成 32 hex 并持久化。
 */
object EgboxServer {

    private const val PREFS = "egbox"
    private const val K_TOKEN = "bridge.token"
    private const val PORT_MIN = 7787
    private const val PORT_MAX = 7889
    private const val SERVER_NAME = "egbox-body"
    private const val SERVER_VERSION = "1.0.3"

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

        val egboxDir = EgLog.egboxDir(ctx)
        egboxDir.mkdirs()
        val auditPath = File(egboxDir, "mcp-audit.jsonl").absolutePath

        val toolSet = EgboxTools(ctx)
        tools = toolSet

        val egm = EgmServer.Builder().apply {
            name = SERVER_NAME
            version = SERVER_VERSION
            networkMode = EgmNetworkMode.Loopback
            port = freePort
            path = "/mcp"
            token = this@EgboxServer.token
            auditRingSize = 1024
            auditPersistPath = auditPath
            maxConcurrent = 16
            addTool(toolSet)
        }.build()

        egm.start() // 阻塞至监听就绪；后台线程调用
        server = egm
        addr = egm.addr ?: "127.0.0.1"
        mcpPort = egm.port ?: freePort
        egm.bearerToken?.let { token = it }
        clientPrompt = try { EgmClientPrompt.build(egm) } catch (_: Throwable) { "" }

        val restBridge = RestBridge(ctx, "127.0.0.1", mcpPort + 1, token, toolSet)
        restBridge.start()
        rest = restBridge
        restPort = restBridge.port

        writeBridgeJson(ctx)
        running = true
        EgLog.event(ctx, "mcp.start", "start", "mcp up", JSONObject().put("port", mcpPort))
        EgLog.event(ctx, "rest.start", "start", "rest up", JSONObject().put("port", restPort))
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

    fun isRunning(): Boolean = running

    fun getToken(ctx: Context): String {
        if (token.isNotEmpty()) return token
        token = ensureToken(ctx.applicationContext)
        return token
    }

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
        tools = null
    }

    private fun ensureToken(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var t = p.getString(K_TOKEN, "") ?: ""
        if (t.isEmpty() || !t.startsWith("egm_")) {
            // EGM 0.2.0 统一由 EgmToken 生成 egm_ 前缀高熵 Bearer token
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

    private fun randomHex(len: Int): String {
        val rnd = SecureRandom()
        val bytes = ByteArray(len / 2)
        rnd.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
