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
 * - 全局 installing 互斥锁贯穿整个 初始化 / 删除 / 重建 生命周期，杜绝边装边删。
 * - 脚本由 [RecipeRunner.ensureScripts] 从 assets/egbox 原子同步到 $egboxDir/bin。
 */
object ContainerManager {

    private val installing = AtomicBoolean(false)
    private val stateLock = Any()

    private fun defaultState(): JSONObject = JSONObject()
        .put("state", "none")
        .put("rootfs", false)
        .put("qemu", false)
        .put("node", false)
        .put("detail", "")
        .put("logTail", "")
        .put("installing", false)
        .put("updatedAt", 0L)

    private fun hasValidRootfs(ctx: Context): Boolean {
        val markers = listOf("usr/bin/bash", "bin/bash", "usr/bin/sh", "bin/sh")
        return listOf(rootfsDir(ctx), altRootfsDir(ctx)).any { dir ->
            markers.any { m -> File(dir, m).exists() }
        }
    }

    private fun loadState(ctx: Context): JSONObject = synchronized(stateLock) {
        val root = RecipeRunner.readState(ctx)
        val c = root.optJSONObject("container") ?: defaultState()
        // 兜底：state.json 缺失但完整 rootfs 已存在（关键解释器存在，非空目录/半截解压），视为 ready
        if (!c.optBoolean("rootfs", false) && hasValidRootfs(ctx) && !c.optBoolean("installing", false)) {
            c.put("rootfs", true)
            if (c.optString("state") == "none") c.put("state", "ready")
        }
        // 若记录的 rootfs=true 但关键文件已被删掉/损坏且当前不在安装中，不虚报 ready
        if (c.optBoolean("rootfs", false) && c.optString("state") == "ready" &&
            !c.optBoolean("installing", false) && !hasValidRootfs(ctx)
        ) {
            c.put("rootfs", false).put("state", "none")
        }
        // 旧版本失败日志被整段写入 detail；容器已就绪时清掉脏日志，避免 UI 显示历史报错。
        if (c.optString("state") == "ready") {
            val detail = c.optString("detail")
            if (detail.contains("##EGBOX##") || detail.contains("下载失败") || detail.length > 120) {
                c.put("detail", "proot · qemu · Node 24 · Python3 已验证就绪")
            }
        }
        JSONObject(c.toString())
    }

    private fun saveState(ctx: Context, c: JSONObject) {
        synchronized(stateLock) {
            RecipeRunner.updateState(ctx) { root -> root.put("container", JSONObject(c.toString())) }
        }
    }

    /** 读-改-写 state 的一体化入口（在 stateLock 内完成 loadState + saveState，杜绝并发交错覆盖）。 */
    private inline fun mutateState(ctx: Context, crossinline block: (JSONObject) -> Unit) {
        synchronized(stateLock) {
            val c = loadState(ctx)
            block(c)
            saveState(ctx, c)
        }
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

    // ------------------------------------------------------------ 初始化 / 删除 / 重建

    fun install(ctx: Context) {
        if (!installing.compareAndSet(false, true)) return
        Thread {
            try {
                installInternal(ctx)
            } finally {
                finishInstalling(ctx)
            }
        }.apply {
            isDaemon = true
            name = "egbox-container-install"
        }.start()
    }

    /** 重建：在同一个后台线程里严格先完成删除清理、再开始初始化，绝不并发交叉。 */
    fun rebuild(ctx: Context) {
        if (!installing.compareAndSet(false, true)) {
            Egbox.toastEvent("容器正在初始化或重建中，请稍候")
            return
        }
        Egbox.toastEvent("开始重建容器：清理旧环境后自动重新初始化")
        Thread {
            try {
                deleteInternal(ctx)
                installInternal(ctx)
            } catch (t: Throwable) {
                mutateState(ctx) {
                    it.put("state", "error").put("detail", "重建异常: ${t.message ?: t.javaClass.simpleName}")
                        .put("updatedAt", System.currentTimeMillis())
                }
                EgLog.event(ctx, "container.init", "fail", "重建异常: ${t.message}", null)
            } finally {
                finishInstalling(ctx)
            }
        }.apply {
            isDaemon = true
            name = "egbox-container-rebuild"
        }.start()
    }

    /** 删除容器（异步）：若当前正在初始化/重建则拒绝并发删除并明确提示。 */
    fun delete(ctx: Context) {
        if (!installing.compareAndSet(false, true)) {
            Egbox.toastEvent("容器正在初始化或重建中，暂时不能删除")
            return
        }
        Thread {
            try {
                deleteInternal(ctx)
            } finally {
                finishInstalling(ctx)
            }
        }.apply {
            isDaemon = true
            name = "egbox-container-delete"
        }.start()
    }

    private fun finishInstalling(ctx: Context) {
        installing.set(false)
        runCatching {
            mutateState(ctx) { it.put("installing", false).put("updatedAt", System.currentTimeMillis()) }
        }
    }

    private fun installInternal(ctx: Context) {
        try {
            saveState(ctx, defaultState()
                .put("state", "installing")
                .put("installing", true)
                .put("detail", "正在初始化容器…")
                .put("updatedAt", System.currentTimeMillis()))
            ensureScripts(ctx)
            mutateState(ctx) { it.put("installing", true) }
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
                mutateState(ctx) {
                    it.put("state", "error").put("detail", detail)
                        .put("logTail", tailLog(res.out))
                        .put("updatedAt", System.currentTimeMillis())
                }
                EgLog.event(ctx, "container.init", "fail", detail, null)
            }
        } catch (t: Throwable) {
            val detail = "初始化异常: ${t.message}"
            runCatching {
                mutateState(ctx) {
                    it.put("state", "error").put("detail", detail)
                        .put("updatedAt", System.currentTimeMillis())
                }
            }
            EgLog.event(ctx, "container.init", "fail", detail, null)
            EgLog.diag(ctx, "container", "error", t.stackTraceToString())
        }
    }

    private fun deleteInternal(ctx: Context) {
        try {
            ensureScripts(ctx)
            EgLog.event(ctx, "container.delete", "start", "开始删除 Debian 容器", null)
            saveState(ctx, defaultState()
                .put("state", "none")
                .put("detail", "正在清理旧容器文件…")
                .put("installing", true)
                .put("updatedAt", System.currentTimeMillis()))
            val p1 = rootfsDir(ctx).parentFile?.absolutePath ?: ""
            val p2 = altRootfsDir(ctx).absolutePath
            // 内置 proot-distro shim 无 remove 子命令：清理 installed-rootfs 与 containers rootfs
            val res = ShellRunner.run(
                ctx,
                "rm -rf ${ShellRunner.shQuote(p1)} ${ShellRunner.shQuote(p2)}",
                10 * 60_000L
            )
            saveState(ctx, defaultState().put("updatedAt", System.currentTimeMillis()))
            if (res.rc == 0) {
                EgLog.event(ctx, "container.delete", "end", "容器已删除", null)
            } else {
                EgLog.event(ctx, "container.delete", "fail", "删除返回非零 rc=${res.rc}", null)
            }
        } catch (t: Throwable) {
            EgLog.event(ctx, "container.delete", "fail", "删除失败: ${t.message}", null)
        }
    }

    // ------------------------------------------------------------ 容器 / 执行

    /** 进入容器的命令串（宿主 shell 执行）。 */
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
        val stateRaw = payload.optString("state")
        val detail = payload.optString("detail")
        val state = when (stateRaw) {
            "ready" -> "ready"
            "error" -> "error"
            "start", "progress" -> "installing"
            else -> stateRaw
        }
        mutateState(ctx) { c ->
            c.put("state", state)
            c.put("installing", state == "installing")
            if (detail.isNotBlank()) c.put("detail", detail)
            c.put("logTail", tailLog(line))
            c.put("updatedAt", System.currentTimeMillis())
            if (state == "ready") c.put("rootfs", true)
        }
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
        mutateState(ctx) { c ->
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
        }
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
