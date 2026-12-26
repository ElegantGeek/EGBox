package dev.eg.box.core

import android.content.Context
import com.elegantgeek.egm.EgmTool
import com.elegantgeek.egm.EgmToolParam
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * 容器内 CLI / shell 工具组（3 个 `@EgmTool`）。
 *
 * - 全部在 Debian 容器内免 root 非交互执行；命令包装与 [AppInstaller.runCommand] 同款 proot-distro login；
 * - 并发上限 [EXEC_CONCURRENCY]，获取信号量等待不超过 5 秒，避免长时间阻塞 EGM 工作线程；
 * - 输出截断 16KB（头部 8KB + 尾部 8KB），退出码 -1 视为超时。
 */
class EgboxCliTools(private val ctx: Context) {

    private val execSem = Semaphore(EXEC_CONCURRENCY, true)

    @EgmTool(
        name = "cli_list",
        description = "列出容器内可用的内置 CLI 配方：id、名称、是否已安装、版本、是否已登录、登录方式、可执行命令名。",
        readOnly = true
    )
    fun cliList(): Map<String, Any?> {
        val arr = AppInstaller.installed(ctx)
        val apps = ArrayList<Map<String, Any?>>()
        for (i in 0 until arr.length()) {
            val rec = arr.optJSONObject(i) ?: continue
            val login = rec.optJSONObject("login") ?: JSONObject()
            val bins = rec.optJSONArray("bins")
            val binary = when {
                bins != null && bins.length() > 0 -> bins.optString(0)
                rec.optString("run").isNotBlank() -> rec.optString("run")
                else -> rec.optString("id")
            }
            apps.add(
                mapOf(
                    "id" to rec.optString("id", ""),
                    "name" to rec.optString("name", rec.optString("id", "")),
                    "installed" to rec.optBoolean("installed", false),
                    "version" to rec.optString("version", ""),
                    "loggedIn" to rec.optBoolean("loggedIn", false),
                    "loginType" to login.optString("type", ""),
                    "loginCmd" to login.optString("cmd", ""),
                    "binary" to binary
                )
            )
        }
        return mapOf("ok" to true, "apps" to apps, "count" to apps.size)
    }

    @EgmTool(
        name = "cli_run",
        description = "在 Debian 容器内非交互运行内置 CLI（免 root）：id 为 cli_list 里的配方 id，args 为附加参数（可空），timeoutSec 超时秒数 120-600（默认 120）。返回退出码与输出。",
        readOnly = false
    )
    fun cliRun(
        @EgmToolParam(description = "配方 id") id: String,
        @EgmToolParam(description = "附加参数，可空；可含引号/管道等 shell 片段") args: String? = null,
        @EgmToolParam(description = "超时秒数，120-600，默认 120") timeoutSec: Int? = null
    ): Map<String, Any?> {
        if (!ContainerManager.isReady(ctx)) {
            return mapOf("ok" to false, "error" to "容器尚未就绪，请先在 EGBox 的容器页完成初始化")
        }
        val recipe = RecipeRunner.findRecipe(ctx, id.trim())
            ?: return mapOf("ok" to false, "error" to "未找到配方 id: $id")
        val installedRec = AppInstaller.installed(ctx).let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .firstOrNull { it.optString("id") == id.trim() }
        }
        if (installedRec == null || !installedRec.optBoolean("installed", false)) {
            return mapOf("ok" to false, "error" to "该 CLI 尚未安装，请先在 EGBox 的应用页安装")
        }
        val bins = recipe.optJSONArray("bins")
        val binary = when {
            bins != null && bins.length() > 0 -> bins.optString(0)
            recipe.optString("runCmd").isNotBlank() -> recipe.optString("runCmd")
            recipe.optString("run").isNotBlank() -> recipe.optString("run")
            else -> id.trim()
        }
        val sec = (timeoutSec ?: 120).coerceIn(120, 600)
        val argLine = args?.trim().orEmpty()
        val body = ShellRunner.shQuote(binary) + (if (argLine.isEmpty()) "" else " $argLine")
        val res = runInContainer(body, sec)
        val (out, truncated) = truncate(res.out)
        val timedOut = res.rc == -1
        EgLog.event(
            ctx, "tool.cli_run", if (res.rc == 0) "end" else "fail", id,
            JSONObject().put("rc", res.rc).put("timeout", timedOut)
        )
        return mapOf(
            "ok" to (res.rc == 0 && !timedOut),
            "rc" to res.rc,
            "output" to out,
            "truncated" to truncated,
            "id" to id.trim(),
            "timeout" to timedOut,
            "timeoutSec" to sec
        )
    }

    @EgmTool(
        name = "container_exec",
        description = "在 Debian 容器内执行任意非交互 shell 命令（免 root，属于容器内 Debian 环境，不是手机系统 shell）。返回退出码与 stdout+stderr 输出。",
        readOnly = false
    )
    fun containerExec(
        @EgmToolParam(description = "要执行的 shell 命令") cmd: String,
        @EgmToolParam(description = "超时秒数，5-600，默认 120") timeoutSec: Int? = null
    ): Map<String, Any?> {
        if (!ContainerManager.isReady(ctx)) {
            return mapOf("ok" to false, "error" to "容器尚未就绪，请先在 EGBox 的容器页完成初始化")
        }
        val sec = (timeoutSec ?: 120).coerceIn(5, 600)
        val res = runInContainer(cmd.trim(), sec)
        val (out, truncated) = truncate(res.out)
        val timedOut = res.rc == -1
        EgLog.event(
            ctx, "tool.container_exec", if (res.rc == 0) "end" else "fail", "exec",
            JSONObject().put("rc", res.rc).put("timeout", timedOut)
        )
        return mapOf(
            "ok" to (res.rc == 0 && !timedOut),
            "rc" to res.rc,
            "output" to out,
            "truncated" to truncated,
            "timeout" to timedOut,
            "timeoutSec" to sec
        )
    }

    // ============================================================ 内部辅助

    private fun runInContainer(body: String, sec: Int): ShellRunner.Result {
        if (!execSem.tryAcquire(5, TimeUnit.SECONDS)) {
            return ShellRunner.Result(-1, "容器命令并发已满，请稍候再试")
        }
        return try {
            val pd = ShellRunner.shQuote(File(RecipeRunner.binDir(ctx), "proot-distro").absolutePath)
            val egbox = RecipeRunner.egboxDir(ctx).absolutePath
            val home = RecipeRunner.home(ctx).absolutePath
            val bind = "--bind ${ShellRunner.shQuote("$egbox:/mnt/egbox")} " +
                "--bind ${ShellRunner.shQuote("$home:/root")}"
            val inner = "export PATH=/usr/local/bin:/opt/egnode/bin:/opt/egbox-npm/bin:/root/.opencode/bin:/root/.local/bin:\$PATH; $body"
            ShellRunner.run(
                ctx,
                "$pd login debian $bind -- bash -lc ${ShellRunner.shQuote(inner)}",
                (sec + 15) * 1_000L
            )
        } catch (t: Throwable) {
            ShellRunner.Result(-1, "执行异常: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            execSem.release()
        }
    }

    private fun truncate(out: String, max: Int = 16_384): Pair<String, Boolean> {
        if (out.length <= max) return out to false
        val half = max / 2
        val note = "\n...[输出已截断 ${out.length - max} 字节]...\n"
        return out.take(half) + note + out.takeLast(half) to true
    }

    private companion object {
        const val EXEC_CONCURRENCY = 4
    }
}
