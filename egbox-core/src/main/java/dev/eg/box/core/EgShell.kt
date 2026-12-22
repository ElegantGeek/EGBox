package dev.eg.box.core

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * 最小 shell 助手：普通命令走 `sh -c`，root 命令走 `su -c`。
 * 从 EGBody 0.9.7 Shell.java 移植。
 */
object EgShell {

    class Result(
        val code: Int,
        val out: String,
        val err: String,
    ) {
        fun all(): String = when {
            out.isEmpty() -> err
            err.isEmpty() -> out
            else -> "$out\n$err"
        }

        fun ok(): Boolean = code == 0
    }

    fun sh(script: String): Result = exec(arrayOf("sh", "-c", script), 20)

    fun su(script: String): Result = exec(arrayOf("su", "-c", script), 30)

    fun exec(cmd: Array<String>, timeoutSec: Int): Result {
        var p: Process? = null
        return try {
            p = ProcessBuilder(*cmd).start()
            val out = StringBuilder()
            val err = StringBuilder()
            val t1 = drain(p.inputStream, out)
            val t2 = drain(p.errorStream, err)
            val done = p.waitFor(timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                return Result(-1, out.toString(), "timeout")
            }
            t1.join(500)
            t2.join(500)
            Result(p.exitValue(), out.toString(), err.toString())
        } catch (e: Throwable) {
            p?.destroyForcibly()
            Result(-1, "", e.message ?: e.javaClass.simpleName)
        }
    }

    private fun drain(inStream: java.io.InputStream, sink: StringBuilder): Thread {
        val t = Thread {
            try {
                BufferedReader(InputStreamReader(inStream)).use { r ->
                    var line: String?
                    while (r.readLine().also { line = it } != null) {
                        sink.append(line).append('\n')
                    }
                }
            } catch (_: Throwable) {
            }
        }
        t.isDaemon = true
        t.start()
        return t
    }
}
