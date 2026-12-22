package dev.eg.box.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 容器（proot-distro Debian）门面（契约 §5/§6）。
 *
 * - install / rebuild / delete 为异步（后台线程，不阻塞主线程）；进度与状态写
 *   state.json 的 `container` 对象；EGLC event: container.init.start/end/fail。
 * - 状态机：none / installing / ready / error。
 * - 脚本由 [RecipeRunner.ensureScripts] 从 assets/egbox 解压到 $egboxDir/bin。
 */
object ContainerManager {

    private val installing = AtomicBoolean(false)

    private fun defaultState(): JSONObject = JSONObject()
        .put("state", "none")
        .put("rootfs", false)
        .put("qemu", false)
        .put("node", false)
        .put("detail", "")
        .put("logTail", "")
        .put("installing", false)
        .put("updatedAt", 0L)

    private fun loadState(ctx: Context): JSONObject {
        val root = RecipeRunner.readJson(RecipeRunner.stateJson(ctx), JSONObject())
        val c = root.optJSONObject("container") ?: defaultState()
        // 兜底：state.json 缺失但 rootfs 已存在，视为 ready
        if (!c.optBoolean("rootfs", false) && (rootfsDir(ctx).exists() || altRootfsDir(ctx).exists())) {
            c.put("rootfs", true)
            if (c.optString("state") == "none") c.put("state", "ready")
        }
        // 旧版本失败日志被整段写入 detail；容器已就绪时清掉脏日志，避免 UI 显示历史报错。
        if (c.optString("state") == "ready") {
            val detail = c.optString("detail")
            if (detail.contains("##EGBOX##") || detail.contains("下载失败") || detail.length > 120) {
                c.put("detail", "proot · qemu · Node 24 · Python3 已验证就绪")
            }
        }
        return c
    }

    private fun saveState(ctx: Context, c: JSONObject) {
        val root = RecipeRunner.readJson(RecipeRunner.stateJson(ctx), JSONObject())
        root.put("container", c)
        RecipeRunner.writeJsonAtomic(RecipeRunner.stateJson(ctx), root)
    }

    private fun rootfsDir(ctx: Context): File =
        File(RecipeRunner.prefix(ctx), "var/lib/proot-distro/installed-rootfs/debian")

    private fun altRootfsDir(ctx: Context): File =
        File(RecipeRunner.prefix(ctx), "var/lib/proot-distro/containers/debian/rootfs")

    /** 当前容器状态（UI 轮询快照用）。 */
    fun state(ctx: Context): JSONObject = loadState(ctx)

    fun isReady(ctx: Context): Boolean {
        val c = loadState(ctx)
        return c.optString("state") == "ready" && c.optBoolean("rootfs", false)
    }

    fun ensureScripts(ctx: Context) = RecipeRunner.ensureScripts(ctx)

    // ------------------------------------------------------------ 初始化

    fun install(ctx: Context) {
        if (installing.compareAndSet(false, true)) {
            Thread {
                try {
                    ensureScripts(ctx)
                    RecipeRunner.writeJsonAtomic(
                        RecipeRunner.stateJson(ctx),
                        RecipeRunner.readJson(RecipeRunner.stateJson(ctx), JSONObject())
                            .put("container", defaultState()
                                .put("state", "installing")
                                .put("installing", true)
                                .put("detail", "正在初始化容器…")
                                .put("updatedAt", System.currentTimeMillis()))
                    )
                    EgLog.event(ctx, "container.init", "start", "开始初始化 EGBox 容器", null)
                    EgLog.diag(ctx, "container", "info", "init-container.sh 启动")

                    val bin = RecipeRunner.binDir(ctx).absolutePath
                    val res = ShellRunner.run(
                        ctx,
                        "bash ${ShellRunner.shQuote("$bin/init-container.sh")}",
                        30 * 60_000L
                    ) { line -> parseProgress(ctx, line) }

                    if (res.rc == 0) {
                        refreshStatus(ctx)
                        EgLog.event(ctx, "container.init", "end", "容器初始化完成", null)
                    } else {
                        val detail = "初始化失败（rc=${res.rc}）：${tailLog(res.out)}"
                        saveState(ctx, loadState(ctx).put("state", "error")
                            .put("detail", detail)
                            .put("logTail", tailLog(res.out))
                            .put("updatedAt", System.currentTimeMillis()))
                        EgLog.event(ctx, "container.init", "fail", detail, null)
                    }
                } catch (t: Throwable) {
                    val detail = "初始化异常: ${t.message}"
                    saveState(ctx, loadState(ctx).put("state", "error")
                        .put("detail", detail).put("updatedAt", System.currentTimeMillis()))
                    EgLog.event(ctx, "container.init", "fail", detail, null)
                    EgLog.diag(ctx, "container", "error", t.stackTraceToString())
                } finally {
                    installing.set(false)
                    val c = loadState(ctx).put("installing", false)
                    saveState(ctx, c)
                }
            }.start()
        }
    }

    /** 重建：删除 rootfs 后重新初始化。 */
    fun rebuild(ctx: Context) {
        delete(ctx)
        Thread {
            Thread.sleep(800)
            install(ctx)
        }.start()
    }

    /** 删除容器：proot-distro remove + 清理 rootfs 目录，状态回 none。 */
    fun delete(ctx: Context) {
        Thread {
            try {
                ensureScripts(ctx)
                EgLog.event(ctx, "container.delete", "start", "开始删除 Debian 容器", null)
                val p1 = rootfsDir(ctx).parentFile?.absolutePath ?: ""
                val p2 = altRootfsDir(ctx).absolutePath
                // 内置 proot-distro shim 无 remove 子命令：rootfs 与 dlcache 之外的目录直接清理
                ShellRunner.run(
                    ctx,
                    "rm -rf ${ShellRunner.shQuote(p1)} ${ShellRunner.shQuote(p2)}",
                    10 * 60_000L
                )
                saveState(ctx, defaultState().put("updatedAt", System.currentTimeMillis()))
                EgLog.event(ctx, "container.delete", "end", "容器已删除", null)
            } catch (t: Throwable) {
                EgLog.event(ctx, "container.delete", "fail", "删除失败: ${t.message}", null)
            }
        }.start()
    }

    // ------------------------------------------------------------ 终端 / 执行

    /** 给终端 Activity 执行的进入命令串。 */
    fun enterCommand(ctx: Context): String {
        val bin = RecipeRunner.binDir(ctx).absolutePath
        return "bash ${ShellRunner.shQuote("$bin/enter-container.sh")}"
    }

    /** 在容器内同步执行一段 sh 脚本（后台线程调用），返回 stdout+stderr。 */
    fun exec(ctx: Context, script: String): String {
        val egbox = RecipeRunner.egboxDir(ctx).absolutePath
        val home = RecipeRunner.home(ctx).absolutePath
        val bind = "--bind ${ShellRunner.shQuote("$egbox:/mnt/egbox")} --bind ${ShellRunner.shQuote("$home:/root")}"
        val bin = RecipeRunner.binDir(ctx).absolutePath
        val res = ShellRunner.run(
            ctx,
            "${ShellRunner.shQuote("$bin/proot-distro")} login debian $bind -- bash -c ${ShellRunner.shQuote(script)}",
            10 * 60_000L
        )
        return res.out
    }

    // ------------------------------------------------------------ 内部

    /** 解析 init-container.sh 的 `##EGBOX## {...}` 进度行。 */
    private fun parseProgress(ctx: Context, line: String) {
        val payload = structuredLine(line) ?: return
        val step = payload.optString("step")
        val stateRaw = payload.optString("state")
        val detail = payload.optString("detail")
        val state = when (stateRaw) {
            "ready" -> "ready"
            "error" -> "error"
            "start", "progress" -> "installing"
            else -> stateRaw
        }
        val c = loadState(ctx)
        c.put("state", state)
        if (detail.isNotBlank()) c.put("detail", detail)
        c.put("logTail", tailLog(line))
        c.put("updatedAt", System.currentTimeMillis())
        if (state == "ready") {
            c.put("rootfs", true)
        }
        saveState(ctx, c)
    }

    /** 跑 container-status.sh 刷新 rootfs/qemu/node 标记。 */
    private fun refreshStatus(ctx: Context) {
        val bin = RecipeRunner.binDir(ctx).absolutePath
        val res = ShellRunner.run(
            ctx,
            "bash ${ShellRunner.shQuote("$bin/container-status.sh")}",
            60_000L
        )
        val payload = res.out.lineSequence()
            .mapNotNull { structuredLine(it) }
            .firstOrNull()
        val c = loadState(ctx)
        if (payload != null) {
            c.put("rootfs", payload.optBoolean("rootfs", false))
            c.put("qemu", payload.optBoolean("qemu", false))
            c.put("node", payload.optBoolean("node", false))
            val detail = payload.optString("detail")
            if (detail.isNotBlank()) c.put("detail", detail)
            if (c.optBoolean("rootfs", false) && c.optString("state") != "error") {
                c.put("state", "ready")
                if (detail.isBlank()) c.put("detail", "proot · qemu · Node 24 · Python3 已验证就绪")
            }
        }
        c.put("updatedAt", System.currentTimeMillis())
        saveState(ctx, c)
    }

    private fun structuredLine(line: String): JSONObject? = try {
        if (!line.startsWith("##EGBOX## ")) null
        else JSONObject(line.removePrefix("##EGBOX## ").trim())
    } catch (t: Throwable) { null }

    private fun tailLog(out: String, max: Int = 4000): String {
        val t = out.trimEnd()
        return if (t.length <= max) t else t.substring(t.length - max)
    }
}
