package dev.eg.box.core

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 宿主侧 shell 执行器（契约 §5/§6）。
 *
 * - 以 `$prefix/bin/bash -l -c <cmd>` 起进程，注入 Termux 运行所需环境变量；
 * - stderr 合并进 stdout；超时强杀；行输出回调供 Kotlin 解析 `##EGBOX## {...}` 进度行；
 * - root 模式（state.json `rootContainer=true`）时用 `su -c '...'` 包装，环境变量 export 进命令串。
 *
 * 不新增依赖；org.json 走 Android 框架。
 */
object ShellRunner {

    data class Result(val rc: Int, val out: String)

    /** 单引号转义（用于把参数包进 sh -c 命令串）。 */
    fun shQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"

    private fun prefix(ctx: Context): File = File(ctx.filesDir, "usr")
    private fun home(ctx: Context): File = File(ctx.filesDir, "home")
    private fun egboxDir(ctx: Context): File = File(home(ctx), ".egbox")

    /** 读取 state.json 的 rootContainer 开关（读不到按 false）。 */
    fun rootMode(ctx: Context): Boolean = try {
        val f = File(egboxDir(ctx), "state.json")
        if (!f.exists()) false
        else org.json.JSONObject(f.readText()).optBoolean("rootContainer", false)
    } catch (t: Throwable) { false }

    private fun buildEnv(ctx: Context): MutableMap<String, String> {
        val prefix = prefix(ctx).absolutePath
        val home = home(ctx).absolutePath
        val egbox = egboxDir(ctx).absolutePath
        val env = HashMap<String, String>()
        env["PREFIX"] = prefix
        env["HOME"] = home
        env["TMPDIR"] = "$prefix/tmp"
        env["PATH"] = "$prefix/bin:$home/.egbox/bin:/system/bin:/system/xbin"
        env["LD_LIBRARY_PATH"] = "$prefix/lib"
        val preload = File(prefix, "lib/libtermux-exec.so")
        if (preload.exists()) env["LD_PRELOAD"] = preload.absolutePath
        env["TERM"] = "xterm-256color"
        env["LANG"] = "en_US.UTF-8"
        env["EGBOX_DIR"] = egbox
        // 继承 Android 运行时关键变量
        System.getenv("ANDROID_ROOT")?.let { env["ANDROID_ROOT"] = it }
        System.getenv("ANDROID_DATA")?.let { env["ANDROID_DATA"] = it }
        System.getenv("ANDROID_RUNTIME_ROOT")?.let { env["ANDROID_RUNTIME_ROOT"] = it }
        return env
    }

    /**
     * 对外暴露环境变量快照（供 PTY 启动参数构造）：补充 TUI 配色变量，并确保临时目录存在。
     * 返回独立副本，调用方修改不会影响内部默认环境。
     */
    fun buildEnvironmentMap(ctx: Context): Map<String, String> {
        val env = buildEnv(ctx)
        env["COLORTERM"] = "truecolor"
        runCatching { File(env["TMPDIR"] ?: "").mkdirs() }
        return HashMap(env)
    }

    /**
     * 同步执行命令。调用方必须在后台线程（异步方法内部丢 Thread）。
     *
     * @param cmd        完整命令串（在 bash -c 下执行）
     * @param timeoutMs  超时（默认 30 分钟，安装类操作）
     * @param onProcess  进程启动后回调（可空，用于外部取消/超时前登记句柄以便回收）
     * @param onLine     逐行输出回调（可空，保持最后一个参数以兼容尾随 lambda 调用）
     */
    fun run(
        ctx: Context,
        cmd: String,
        timeoutMs: Long = 30 * 60_000L,
        onProcess: ((Process) -> Unit)? = null,
        onLine: ((String) -> Unit)? = null
    ): Result {
        val prefix = prefix(ctx).absolutePath
        val bash = File(prefix, "bin/bash").absolutePath
        val env = buildEnv(ctx)

        val finalCmd = if (rootMode(ctx)) {
            // su -c 单命令串：先 export 环境再执行目标命令
            val exports = env.entries.joinToString(" ") { (k, v) ->
                "export ${k}=${shQuote(v)}"
            }
            "su -c ${shQuote("$exports; $cmd")}"
        } else {
            cmd
        }

        val pb = ProcessBuilder(bash, "-l", "-c", finalCmd)
        pb.redirectErrorStream(true)
        env.forEach { (k, v) -> pb.environment()[k] = v }

        val proc = pb.start()
        runCatching { onProcess?.invoke(proc) }
        val out = StringBuilder()
        val gobbler = Thread {
            try {
                val stream: InputStream = proc.inputStream
                val buf = ByteArray(4096)
                val lineBuf = StringBuilder()
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    val chunk = String(buf, 0, n)
                    synchronized(out) { out.append(chunk) }
                    for (ch in chunk) {
                        if (ch == '\n') {
                            val line = lineBuf.toString()
                            lineBuf.setLength(0)
                            if (line.isNotBlank()) onLine?.invoke(line)
                        } else if (ch != '\r') {
                            lineBuf.append(ch)
                        }
                    }
                }
                if (lineBuf.isNotBlank()) onLine?.invoke(lineBuf.toString())
            } catch (t: Throwable) {
                EgLog.diag(ctx, "shell", "warn", "输出读取异常: ${t.message}")
            }
        }
        gobbler.isDaemon = true
        gobbler.start()

        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            // 先 SIGTERM：给 proot --kill-on-exit 触发钩子、apt/dpkg 释放锁的机会；1.5s 后再 SIGKILL 兜底。
            runCatching { proc.destroy() }
            val graceful = runCatching { proc.waitFor(1500, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!graceful && proc.isAlive) {
                runCatching { proc.destroyForcibly() }
                runCatching { proc.waitFor(1000, TimeUnit.MILLISECONDS) }
            }
            gobbler.join(1500)
            val tail = synchronized(out) { out.toString().trimEnd() }
            EgLog.diag(ctx, "shell", "warn", "命令超时（${timeoutMs}ms）已终止: ${cmd.take(120)}")
            return Result(-1, (tail + "\n[egbox] 执行超时或被取消（>${timeoutMs / 1000}s）").trim())
        }
        gobbler.join(2000)
        val tail = synchronized(out) { out.toString().trimEnd() }
        return Result(proc.exitValue(), tail)
    }

    /**
     * 启动长驻后台进程（不等待退出，调用方负责持续 drain inputStream 并管理生命周期）。
     * 环境变量与 [run] 完全一致；用于无头运行 App，绝不打开 TermuxActivity。
     */
    fun startProcess(ctx: Context, cmd: String): Process {
        val prefix = prefix(ctx).absolutePath
        val bash = File(prefix, "bin/bash").absolutePath
        val env = buildEnv(ctx)
        val finalCmd = if (rootMode(ctx)) {
            val exports = env.entries.joinToString(" ") { (k, v) ->
                "export ${k}=${shQuote(v)}"
            }
            "su -c ${shQuote("$exports; $cmd")}"
        } else {
            cmd
        }
        val pb = ProcessBuilder(bash, "-l", "-c", finalCmd)
        pb.redirectErrorStream(true)
        env.forEach { (k, v) -> pb.environment()[k] = v }
        return pb.start()
    }
}
