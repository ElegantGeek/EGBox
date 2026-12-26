package dev.eg.box.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 容器内 Chromium 浏览器（同一用户数据目录，无头 / 有头两种模式）管理门面。
 *
 * - 单线程 daemon executor 串行化所有异步操作；状态变更在 [lock] 内完成，
 *   [status] 为无锁快速读取，供 UI 快照每 1.5s 轮询；
 * - 无头模式供 Agent 通过 CDP（127.0.0.1:19222）控制；有头模式经 Xvfb + x11vnc +
 *   noVNC（127.0.0.1:6080）在 WebView 弹层中可视化登录，两种模式共用同一份 profile；
 * - 长驻进程由 [ShellRunner.startProcess] 持有，drain 线程读取输出并检测进程意外退出；
 * - 安装状态持久化到 `browser-state.json`；容器未就绪时直接按未安装 / 已停止返回。
 *
 * 本类不持有任何目标 App 业务残留；不直接操作手机，所有容器内动作经 `browser.sh` 完成。
 */
object BrowserManager {

    const val CDP_PORT = 19222
    const val NOVNC_PORT = 6080
    const val VNC_PORT = 5900
    const val DISPLAY = ":99"

    const val MODE_STOPPED = "stopped"
    const val MODE_HEADLESS = "headless"
    const val MODE_HEADED = "headed"

    private const val MODE_INSTALLING = "installing"
    private const val MODE_UNINSTALLING = "uninstalling"
    private const val MODE_STARTING = "starting"
    private const val MODE_STOPPING = "stopping"
    private const val MODE_ERROR = "error"

    private const val LOG_MAX_BYTES = 65536

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "egbox-browser").apply { isDaemon = true }
    }
    private val probing = AtomicBoolean(false)
    private val restored = AtomicBoolean(false)

    @Volatile private var mode: String = MODE_STOPPED
    @Volatile private var installed: Boolean = false
    @Volatile private var version: String = ""
    @Volatile private var cdpReady: Boolean = false
    @Volatile private var busy: Boolean = false
    @Volatile private var lastError: String = ""
    @Volatile private var lastProbeAt: Long = 0L
    @Volatile private var stopping: Boolean = false
    @Volatile private var proc: Process? = null
    @Volatile private var hostLog: File? = null

    // ------------------------------------------------------------ 路径

    private fun stateFile(ctx: Context): File = File(RecipeRunner.egboxDir(ctx), "browser-state.json")
    private fun scriptFile(ctx: Context): File = File(RecipeRunner.binDir(ctx), "browser.sh")
    private fun hostLogFile(ctx: Context): File = File(RecipeRunner.egboxDir(ctx), "browser/headless-host.log")

    // ------------------------------------------------------------ 状态快照

    /** 轻量状态快照（供 snapshot 每 1.5s 调用；不做 shell / 网络阻塞）。 */
    fun status(ctx: Context): JSONObject {
        if (!ContainerManager.isReady(ctx)) {
            return buildSnapshot(false, "", MODE_STOPPED, false, false, "")
        }
        restoreState(ctx)
        if (lastProbeAt == 0L && !busy && probing.compareAndSet(false, true)) {
            executor.submit {
                try { refreshStatus(ctx) } catch (_: Throwable) { } finally { probing.set(false) }
            }
        }
        val busyNow = busy
        val m = mode
        val alive = proc?.isAlive == true
        // 任务态（安装/卸载/启动/停止）期间不能按“宿主进程是否存活”改写成 stopped：
        // 这些阶段本来就还没有常驻进程（proc == null），强行改写会让 UI 显示「已停止 + 全部按钮变灰」。
        val effectiveMode = when {
            busyNow || isTransitional(m) -> m
            (m == MODE_HEADLESS || m == MODE_HEADED) && !alive -> MODE_STOPPED
            else -> m
        }
        return buildSnapshot(installed, version, effectiveMode, busyNow, cdpReady && alive && !busyNow, lastError)
    }

    private fun buildSnapshot(
        isInstalled: Boolean,
        ver: String,
        currentMode: String,
        isBusy: Boolean,
        ready: Boolean,
        error: String
    ): JSONObject = JSONObject().apply {
        put("installed", isInstalled)
        put("version", ver)
        put("mode", currentMode)
        put("busy", isBusy)
        put("cdpPort", CDP_PORT)
        put("novncPort", NOVNC_PORT)
        put("vncPort", VNC_PORT)
        put("novncUrl", "http://127.0.0.1:$NOVNC_PORT/vnc.html?autoconnect=1&resize=scale")
        put("cdpReady", ready)
        put("lastError", error)
        put("logFile", hostLog?.absolutePath ?: "")
    }

    /** 后台 / 同步探测容器内真实状态（解析 `##EGBOX##` 行），更新内存与持久化标记。 */
    fun refreshStatus(ctx: Context): JSONObject {
        RecipeRunner.ensureScripts(ctx)
        val res = ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} status", 60_000L)
        val payload = res.out.lineSequence()
            .mapNotNull { parseStatusLine(it) }
            .firstOrNull()
        synchronized(lock) {
            lastProbeAt = System.currentTimeMillis()
            // 任务进行中（安装/卸载/启动/停止）禁止覆盖状态：并发探测会把状态改回 stopped 而 busy 仍为 true。
            // 探测无结果（脚本失败 / 超时 / 容器未就绪）时也不覆盖，避免瞬时失败把已装状态抹成未安装。
            if (!busy && !isTransitional(mode) && payload != null) {
                installed = payload.optBoolean("installed", false)
                version = payload.optString("version", "")
                cdpReady = payload.optBoolean("cdpReady", false)
                mode = when (payload.optString("running", "none")) {
                    "headless" -> MODE_HEADLESS
                    "headed" -> MODE_HEADED
                    else -> MODE_STOPPED
                }
                persistState(ctx)
            }
        }
        return status(ctx)
    }

    // ------------------------------------------------------------ 异步入口

    /** 异步安装（后台线程；安装耗时较长，脚本侧给 20~30 分钟窗口）。 */
    fun install(ctx: Context) {
        executor.submit {
            synchronized(lock) { busy = true; mode = MODE_INSTALLING; lastError = "" }
            EgLog.event(ctx, "browser.install", "start", "开始安装 Chromium 浏览器", null)
            var rc = -1
            var detail = ""
            try {
                RecipeRunner.ensureScripts(ctx)
                val res = ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} install", 30 * 60_000L)
                rc = res.rc
                detail = tail(res.out, 400)
            } catch (t: Throwable) {
                detail = "异常：${t.message ?: t.javaClass.simpleName}"
            }
            // 先落 busy=false，再做刷新 / 落错，保证 UI 不会卡在「正在安装…」且状态不被 busy 挡住。
            synchronized(lock) { busy = false }
            if (rc == 0) {
                runCatching { refreshStatus(ctx) }
                EgLog.event(ctx, "browser.install", "end", "Chromium 安装完成", null)
            } else {
                failLocked(ctx, "Chromium 安装失败（rc=$rc）：$detail")
                EgLog.event(ctx, "browser.install", "fail", lastError, null)
            }
        }
    }

    /** 异步卸载：先停掉浏览器，再清理容器内包与 profile。 */
    fun uninstall(ctx: Context) {
        executor.submit {
            synchronized(lock) { busy = true; mode = MODE_UNINSTALLING; lastError = "" }
            var rc = -1
            var detail = ""
            try {
                stopInternalLocked(ctx)
                val res = ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} uninstall", 10 * 60_000L)
                rc = res.rc
                detail = tail(res.out, 400)
            } catch (t: Throwable) {
                detail = "异常：${t.message ?: t.javaClass.simpleName}"
            }
            if (rc == 0) {
                synchronized(lock) {
                    installed = false; version = ""; mode = MODE_STOPPED; cdpReady = false
                    lastError = ""
                    persistState(ctx)
                    busy = false
                }
                EgLog.event(ctx, "browser.uninstall", "end", "Chromium 已卸载", null)
            } else {
                synchronized(lock) { busy = false }
                failLocked(ctx, "Chromium 卸载失败（rc=$rc）：$detail")
                EgLog.event(ctx, "browser.uninstall", "fail", lastError, null)
            }
        }
    }

    /** 异步启动无头模式。 */
    fun startHeadless(ctx: Context) {
        executor.submit { startHeadlessSync(ctx) }
    }

    /** 异步启动有头模式。 */
    fun startHeaded(ctx: Context) {
        executor.submit { startHeadedSync(ctx) }
    }

    /** 异步停止浏览器。 */
    fun stop(ctx: Context) {
        executor.submit { stopSync(ctx) }
    }

    // ------------------------------------------------------------ 同步入口（供 MCP 工具直接调用）

    /** 阻塞启动无头模式；返回 `{ok:Boolean, mode?:String, error?:String}`。 */
    fun startHeadlessSync(ctx: Context, timeoutSec: Int = 45): JSONObject =
        startSync(ctx, MODE_HEADLESS, "start-headless", timeoutSec, headed = false)

    /** 阻塞启动有头模式；等待 noVNC 端口与 CDP 同时就绪。 */
    fun startHeadedSync(ctx: Context, timeoutSec: Int = 75): JSONObject =
        startSync(ctx, MODE_HEADED, "start-headed", timeoutSec, headed = true)

    /** 阻塞停止浏览器，确保容器内 chromium / Xvfb / x11vnc / websockify 无残留。 */
    fun stopSync(ctx: Context): JSONObject {
        synchronized(lock) {
            if (busy) return JSONObject().put("ok", false).put("error", "浏览器正在处理中，请稍候")
            busy = true; stopping = true; mode = MODE_STOPPING; lastError = ""
        }
        try {
            stopInternalLocked(ctx)
            runCatching {
                ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} stop", 20_000L)
            }
            synchronized(lock) {
                proc = null; mode = MODE_STOPPED; cdpReady = false; stopping = false
            }
            EgLog.event(ctx, "browser.stop", "end", "浏览器已停止", null)
            return JSONObject().put("ok", true).put("mode", MODE_STOPPED)
        } catch (t: Throwable) {
            val msg = "停止浏览器异常：${t.message ?: t.javaClass.simpleName}"
            synchronized(lock) { proc = null; mode = MODE_STOPPED; cdpReady = false; stopping = false; lastError = msg }
            EgLog.event(ctx, "browser.stop", "fail", msg, null)
            return JSONObject().put("ok", false).put("error", msg)
        } finally {
            synchronized(lock) { busy = false; stopping = false }
        }
    }

    /** 在容器内 Chromium 中打开指定链接（有头 / 无头均可，经 CDP）；供「在容器浏览器打开」使用。 */
    fun openUrlSync(url: String, newTab: Boolean = true): JSONObject {
        if (url.isBlank()) return JSONObject().put("ok", false).put("error", "链接为空")
        return try {
            CdpClient.openUrl(url, newTab).put("ok", true)
        } catch (t: Throwable) {
            JSONObject().put("ok", false)
                .put("error", "在容器浏览器打开链接失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 无头已存活且 CDP 可通则直接复用；否则拉起无头；未安装返回错误。 */
    fun ensureHeadless(ctx: Context): JSONObject {
        if (!isInstalled()) {
            return JSONObject().put("ok", false)
                .put("error", "Chromium 尚未安装：请先在「应用」页安装 Chromium，再调用浏览器工具。")
        }
        if (mode == MODE_HEADLESS && proc?.isAlive == true && cdpReady) {
            return JSONObject().put("ok", true)
        }
        return startHeadlessSync(ctx)
    }

    fun isInstalled(): Boolean = installed

    fun currentMode(): String = mode

    /** 应用启动时后台清理上次可能残留的容器内进程；不影响仍在运行的浏览器。 */
    fun cleanupOrphansAsync(ctx: Context) {
        executor.submit {
            if (mode == MODE_HEADLESS || mode == MODE_HEADED) return@submit
            if (!ContainerManager.isReady(ctx)) return@submit
            runCatching {
                ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} stop", 10_000L)
            }
        }
    }

    /** 宿主机截图目录（容器内对应 /mnt/egbox/browser/shots）。 */
    fun shotsDir(ctx: Context): File =
        File(RecipeRunner.egboxDir(ctx), "browser/shots").apply { mkdirs() }

    // ------------------------------------------------------------ 内部实现

    private fun startSync(
        ctx: Context,
        targetMode: String,
        subCommand: String,
        timeoutSec: Int,
        headed: Boolean
    ): JSONObject {
        synchronized(lock) {
            if (busy) return JSONObject().put("ok", false).put("error", "浏览器正在处理中，请稍候")
            if (!installed) {
                return JSONObject().put("ok", false)
                    .put("error", "Chromium 尚未安装：请先在「应用」页安装 Chromium，再启动浏览器。")
            }
            busy = true; lastError = ""; stopping = false; mode = MODE_STARTING
        }
        try {
            RecipeRunner.ensureScripts(ctx)
            stopInternalLocked(ctx)
            runCatching {
                ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} stop", 20_000L)
            }
            // 新一次启动前清空宿主日志，避免上一次的日志尾巴污染本次失败原因（appendLog 是追加写）。
            runCatching {
                hostLogFile(ctx).apply { parentFile?.mkdirs() }.writeText("")
            }
            val cmd = "bash ${ShellRunner.shQuote(scriptFile(ctx).absolutePath)} $subCommand"
            val p = ShellRunner.startProcess(ctx, cmd)
            proc = p
            startDrain(ctx, p)

            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            var ready = false
            while (System.currentTimeMillis() < deadline) {
                if (!p.isAlive) break
                ready = if (headed) tcpConnect(NOVNC_PORT) && cdpProbe() else cdpProbe()
                if (ready) break
                Thread.sleep(500)
            }

            if (ready) {
                synchronized(lock) { mode = targetMode; cdpReady = true; lastError = "" }
                EgLog.event(ctx, "browser.start", "end", "浏览器已启动（$targetMode）", null)
                return JSONObject().put("ok", true).put("mode", targetMode)
            }

            // 进程刚退出时 drain 线程可能还没读完管道里最后几行原因，稍等再取日志尾巴。
            if (!p.isAlive) runCatching { Thread.sleep(350) }
            val tailText = hostLogTail(ctx, 900)
            val why = if (!p.isAlive) {
                "浏览器进程已退出(rc=${exitCode(p)})"
            } else if (headed && !tcpConnect(NOVNC_PORT)) {
                "启动超时（${timeoutSec}s 内 noVNC 端口 $NOVNC_PORT 未就绪）"
            } else if (!cdpProbe()) {
                "启动超时（${timeoutSec}s 内 CDP 端口 $CDP_PORT 未就绪）"
            } else {
                "启动超时（${timeoutSec}s）"
            }
            destroyProc(p)
            val msg = if (tailText.isBlank()) "$why（无更多输出）" else "$why：$tailText"
            synchronized(lock) {
                proc = null; mode = MODE_STOPPED; cdpReady = false
                lastError = msg
            }
            EgLog.event(ctx, "browser.start", "fail", msg, null)
            return JSONObject().put("ok", false).put("error", msg)
        } catch (t: Throwable) {
            val msg = "启动异常：${t.message ?: t.javaClass.simpleName}"
            synchronized(lock) {
                mode = MODE_ERROR
                lastError = msg
            }
            EgLog.event(ctx, "browser.start", "fail", msg, null)
            return JSONObject().put("ok", false).put("error", msg)
        } finally {
            synchronized(lock) { busy = false }
        }
    }

    /** 杀掉当前宿主侧进程并释放句柄（调用方持有 [lock]）；容器内残留由脚本 stop 兜底。 */
    private fun stopInternalLocked(ctx: Context) {
        proc?.let { destroyProc(it); proc = null }
    }

    private fun startDrain(ctx: Context, p: Process) {
        val log = hostLogFile(ctx).apply { parentFile?.mkdirs() }
        hostLog = log
        val t = Thread {
            try {
                p.inputStream.use { ins ->
                    val b = ByteArray(4096)
                    while (true) {
                        val n = ins.read(b)
                        if (n < 0) break
                        appendLog(log, String(b, 0, n, Charsets.UTF_8))
                    }
                }
            } catch (_: Throwable) { }
            val exit = runCatching { p.exitValue() }.getOrDefault(-1)
            synchronized(lock) {
                if (proc === p && !stopping && (mode == MODE_HEADLESS || mode == MODE_HEADED)) {
                    mode = MODE_STOPPED; cdpReady = false; proc = null
                    val t = hostLogTail(ctx, 600)
                    lastError = if (t.isBlank()) "浏览器进程已退出(rc=$exit)" else "浏览器进程已退出(rc=$exit)：$t"
                }
            }
        }.apply { isDaemon = true; name = "egbox-browser-drain" }
        t.start()
    }

    private fun cdpProbe(): Boolean = try {
        val c = URL("http://127.0.0.1:$CDP_PORT/json/version").openConnection() as HttpURLConnection
        c.connectTimeout = 800
        c.readTimeout = 800
        val ok = c.responseCode == HttpURLConnection.HTTP_OK
        c.disconnect()
        ok
    } catch (_: Throwable) { false }

    private fun tcpConnect(port: Int): Boolean = try {
        val s = java.net.Socket()
        s.connect(java.net.InetSocketAddress("127.0.0.1", port), 800)
        s.close()
        true
    } catch (_: Throwable) { false }

    private fun destroyProc(p: Process) {
        runCatching { p.destroy() }
        runCatching { p.waitFor(1500, TimeUnit.MILLISECONDS) }
        if (p.isAlive) runCatching { p.destroyForcibly() }
    }

    private fun exitCode(p: Process): Int = runCatching { p.exitValue() }.getOrDefault(-1)

    private fun appendLog(f: File, chunk: String) = runCatching {
        f.parentFile?.mkdirs()
        if (f.exists() && f.length() > LOG_MAX_BYTES) f.writeText(chunk) else f.appendText(chunk)
    }

    private fun hostLogTail(ctx: Context, max: Int = 600): String {
        val f = hostLogFile(ctx)
        return runCatching {
            if (f.exists()) tail(f.readText(Charsets.UTF_8), max) else ""
        }.getOrDefault("")
    }

    private fun isTransitional(m: String): Boolean =
        m == MODE_INSTALLING || m == MODE_UNINSTALLING || m == MODE_STARTING || m == MODE_STOPPING

    private fun failLocked(ctx: Context, msg: String) {
        synchronized(lock) {
            mode = MODE_ERROR
            lastError = msg
        }
    }

    private fun parseStatusLine(line: String): JSONObject? = try {
        if (!line.startsWith("##EGBOX## ")) null
        else JSONObject(line.removePrefix("##EGBOX## ").trim())
    } catch (_: Throwable) { null }

    private fun persistState(ctx: Context) {
        val f = stateFile(ctx)
        runCatching {
            RecipeRunner.writeJsonAtomic(
                f,
                JSONObject().put("installed", installed).put("version", version)
                    .put("updatedAt", System.currentTimeMillis())
            )
        }
    }

    private fun restoreState(ctx: Context) {
        if (!restored.compareAndSet(false, true)) return
        runCatching {
            val f = stateFile(ctx)
            if (f.exists()) {
                val j = JSONObject(f.readText(Charsets.UTF_8))
                installed = j.optBoolean("installed", false)
                version = j.optString("version", "")
            }
        }
    }

    private fun tail(s: String, max: Int): String {
        val t = s.trimEnd()
        return if (t.length <= max) t else t.substring(t.length - max)
    }
}
