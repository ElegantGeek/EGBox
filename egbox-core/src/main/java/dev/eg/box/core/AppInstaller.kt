package dev.eg.box.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import android.os.Handler
import android.os.Looper
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通用应用安装器（目录驱动，契约 §5/§6）。
 *
 * - catalog：内置 assets/catalog.json + 自定义 custom.json 合并；
 * - installed：apps.json 已装记录与目录合并；
 * - install / update / uninstall / login 均为异步后台线程，busy 状态写 apps.json 供 UI 轮询；
 * - 新增 CLI 只改 catalog.json，不改代码；`custom` 类型提供自定义命令/安装脚本入口。
 */
object AppInstaller {

    /** 全局安装/卸载单飞锁（进程内保证同一时间最多一个安装或卸载流程）。 */
    private val busy = AtomicBoolean(false)
    /** 正在执行用户显式安装/更新/卸载任务的 appId 集合（真实内存状态源，用于 UI busy 与重启对账）。 */
    private val activeInstallIds = ConcurrentHashMap.newKeySet<String>()
    /** 当前安装/卸载子进程句柄（按 appId），用于追踪与异常回收。 */
    private val installerProcs = ConcurrentHashMap<String, Process>()
    /** 登录流程内嵌自动安装的子进程句柄（按 appId），供取消/强制重开精确终止。 */
    private val autoInstallProcs = ConcurrentHashMap<String, Process>()
    /** 按 appId 隔离的登录世代号：互不串扰；重新点击登录/获取时递增使旧尝试失效。 */
    private val loginSeqs = ConcurrentHashMap<String, AtomicLong>()
    private val loginLock = Any()
    private val customAppsLock = Any()
    /** 当前正在执行 doLogin 的工作线程（进程内实时状态，不受 apps.json 残留 loginBusy 影响）。 */
    private val loginThreads = ConcurrentHashMap<String, Thread>()
    /** 当前正在运行的容器登录子进程（login-app.sh -> proot），用于取消/强制重开时精确回收。 */
    private val activeLoginProcs = ConcurrentHashMap<String, Process>()
    /** 无头后台运行进程表（key = appId），保持 proot 主进程存活，避免 --kill-on-exit 清理守护子进程。 */
    private val activeRuns = ConcurrentHashMap<String, Process>()
    /** 当前运行会话的唯一标记（写入 EGBOX_RUN_TOKEN 与 runResult.runToken）。 */
    private val activeRunTokens = ConcurrentHashMap<String, String>()
    /** 正在执行启动流程的线程（停止时立即中断其 sleep 等待）。 */
    private val activeRunThreads = ConcurrentHashMap<String, Thread>()
    /** 正在执行停止的 appId 集合：阻止重复启动与旧线程回写「运行成功」。 */
    private val stoppingRuns = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun seqFor(id: String): AtomicLong = loginSeqs.getOrPut(id) { AtomicLong(0L) }

    /** 进程冷启动对账：清理上次进程被杀死时落盘残留的 busy / loginBusy，防止卡片永久假「处理中」。 */
    fun reconcileStartup(ctx: Context) {
        runCatching {
            RecipeRunner.updateApps(ctx) { root ->
                val apps = root.optJSONObject("apps") ?: return@updateApps
                val keys = apps.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    val rec = apps.optJSONObject(id) ?: continue
                    if (!activeInstallIds.contains(id) && rec.optBoolean("busy", false)) {
                        rec.put("busy", false)
                    }
                    if (loginThreads[id]?.isAlive != true && rec.optBoolean("loginBusy", false)) {
                        rec.put("loginBusy", false)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ 读取

    /** 合并目录（UI 展示用）。 */
    fun catalog(ctx: Context): JSONArray = RecipeRunner.mergedCatalog(ctx)

    /** 已装应用列表：目录条目叠加 apps.json 安装记录。 */
    fun installed(ctx: Context): JSONArray {
        val apps = RecipeRunner.readApps(ctx).optJSONObject("apps") ?: JSONObject()
        val out = JSONArray()
        val seen = HashSet<String>()

        val catalog = RecipeRunner.mergedCatalog(ctx)
        for (i in 0 until catalog.length()) {
            val recipe = catalog.getJSONObject(i)
            val id = recipe.optString("id")
            seen.add(id)
            out.put(mergeRecord(recipe, apps.optJSONObject(id), ctx))
        }
        // 已装但目录中已不存在的条目（兜底展示）
        val keys = apps.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (!seen.contains(id)) {
                val rec = apps.optJSONObject(id) ?: continue
                out.put(mergeRecord(JSONObject().put("id", id), rec, ctx))
            }
        }
        return out
    }

    private fun mergeRecord(recipe: JSONObject, rec: JSONObject?, ctx: Context? = null): JSONObject {
        val id = recipe.optString("id")
        val r = JSONObject(recipe.toString())
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        val run = if (bins.length() > 0) bins.optString(0) else recipe.optString("runCmd", "")
        r.put("bins", bins)
        r.put("run", rec?.optString("run") ?: run)
        r.put("installed", rec != null && rec.optBoolean("installed", false))
        r.put("version", rec?.optString("version") ?: "")
        r.put("status", rec?.optString("status") ?: "absent")
        r.put("busy", activeInstallIds.contains(id))
        r.put("error", rec?.optString("error") ?: "")
        r.put("note", recipe.optString("notes", ""))
        r.put("runtime", recipe.optString("runtime", "native"))
        r.put("type", recipe.optString("type", ""))
        r.put("login", recipe.optJSONObject("login") ?: JSONObject())
        r.put("loginResult", rec?.optJSONObject("loginResult") ?: JSONObject())
        r.put("loggedIn", rec?.optBoolean("loggedIn", false) ?: false)
        r.put("runResult", reconcileRunResult(ctx, id, rec?.optJSONObject("runResult") ?: JSONObject()))
        r.put("loginBusy", loginThreads[id]?.isAlive == true)
        r.put("builtin", recipe.optBoolean("builtin", true))
        return r
    }

    // ------------------------------------------------------------ 安装 / 更新

    fun install(ctx: Context, id: String) = runInstaller(ctx, id, "install")
    fun update(ctx: Context, id: String) = runInstaller(ctx, id, "update")

    private fun runInstaller(ctx: Context, id: String, action: String) {
        val recipe = RecipeRunner.findRecipe(ctx, id)
        if (recipe == null) {
            markRecord(ctx, id, JSONObject().put("status", "error")
                .put("error", "目录中未找到配方: $id").put("busy", false))
            return
        }
        val t = Thread {
            if (!busy.compareAndSet(false, true)) {
                val msg = "已有其他安装或卸载任务正在执行，请稍候再试"
                markRecord(ctx, id, JSONObject().put("status", "error").put("busy", false).put("error", msg))
                Egbox.toastEvent(msg)
                EgLog.diag(ctx, "app", "info", "安装锁被占用，拒绝并发 $action: $id")
                return@Thread
            }
            activeInstallIds.add(id)
            markBusy(ctx, id, true)
            try {
                RecipeRunner.ensureScripts(ctx)
                if (!ContainerManager.isReady(ctx)) {
                    markRecord(ctx, id, JSONObject().put("status", "error")
                        .put("error", "容器未就绪，请先在「容器」页初始化容器").put("busy", false))
                    EgLog.event(ctx, "app.$action", "fail", "容器未就绪: $id", null)
                    Egbox.toastEvent("容器未就绪，请先初始化容器")
                    return@Thread
                }
                EgLog.event(ctx, "app.$action", "start", "$action: ${recipe.optString("name", id)}",
                    JSONObject().put("id", id).put("type", recipe.optString("type")))

                // 输入配方按 appId 隔离落盘，避免与其它应用并发互相覆盖 recipe.json
                RecipeRunner.writeRecipeFor(ctx, id, recipe)
                val resultFileName = "result-$id.json"
                // 运行前删除历史结果文件，防止上次成功的 ok:true 被误当成本次结果
                RecipeRunner.clearResult(ctx, resultFileName)
                val resultContainer = RecipeRunner.containerTmpPath(resultFileName)
                val recipeContainer = RecipeRunner.containerTmpPath("recipe-$id.json")
                val bin = RecipeRunner.binDir(ctx).absolutePath
                val script = if (action == "update") "update-app.sh" else "install-app.sh"
                val cmd = "bash ${ShellRunner.shQuote("$bin/$script")} " +
                    "${ShellRunner.shQuote(resultContainer)} ${ShellRunner.shQuote(recipeContainer)}"
                val res = ShellRunner.run(
                    ctx,
                    cmd,
                    30 * 60_000L,
                    onProcess = { proc -> installerProcs[id] = proc }
                )
                val result = RecipeRunner.readResult(ctx, id, resultFileName)
                if (res.rc == 0 && result != null && result.optBoolean("ok", false)) {
                    val rec = JSONObject()
                        .put("installed", true)
                        .put("version", result.optString("version", recipe.optString("version", "")))
                        .put("installDir", result.optString("installDir", ""))
                        .put("bins", result.optJSONObject("bins") ?: result.optJSONArray("bins") ?: recipe.optJSONArray("bins") ?: JSONArray())
                        .put("status", "ready")
                        .put("busy", false)
                        .put("error", "")
                        .put("installedAt", System.currentTimeMillis())
                    markRecord(ctx, id, rec)
                    EgLog.event(ctx, "app.$action", "end",
                        "已安装 ${recipe.optString("name", id)} ${result.optString("version", "")}",
                        JSONObject().put("id", id))
                } else {
                    val err = result?.optString("error")?.ifBlank { null }
                        ?: result?.optString("message")?.ifBlank { null }
                        ?: ("安装脚本未成功完成 (rc=${res.rc})")
                    markRecord(ctx, id, JSONObject().put("status", "error")
                        .put("busy", false).put("error", err))
                    EgLog.event(ctx, "app.$action", "fail", "$id 安装失败: $err (rc=${res.rc})", null)
                    Egbox.toastEvent("安装失败：${err.take(80)}")
                }
            } catch (t: Throwable) {
                markRecord(ctx, id, JSONObject().put("status", "error")
                    .put("busy", false).put("error", t.message ?: "异常"))
                EgLog.event(ctx, "app.$action", "fail", "$id 异常: ${t.message}", null)
                EgLog.diag(ctx, "app", "error", t.stackTraceToString())
            } finally {
                installerProcs.remove(id)
                activeInstallIds.remove(id)
                markBusy(ctx, id, false)
                busy.set(false)
            }
        }
        t.isDaemon = true
        t.name = "egbox-$action-$id"
        t.start()
    }

    // ------------------------------------------------------------ 卸载

    fun uninstall(ctx: Context, id: String) {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: JSONObject().put("id", id)
        val t = Thread {
            if (!busy.compareAndSet(false, true)) {
                val msg = "已有安装或卸载任务正在进行，请稍候再卸载"
                markRecord(ctx, id, JSONObject().put("error", msg).put("busy", false))
                Egbox.toastEvent(msg)
                return@Thread
            }
            activeInstallIds.add(id)
            markBusy(ctx, id, true)
            try {
                RecipeRunner.ensureScripts(ctx)
                EgLog.event(ctx, "app.uninstall", "start", "卸载: $id", JSONObject().put("id", id))
                RecipeRunner.writeRecipeFor(ctx, id, recipe)
                val resultFileName = "result-$id-uninstall.json"
                RecipeRunner.clearResult(ctx, resultFileName)
                val resultContainer = RecipeRunner.containerTmpPath(resultFileName)
                val recipeContainer = RecipeRunner.containerTmpPath("recipe-$id.json")
                val bin = RecipeRunner.binDir(ctx).absolutePath
                val cmd = "bash ${ShellRunner.shQuote("$bin/uninstall-app.sh")} ${ShellRunner.shQuote(id)} " +
                    "${ShellRunner.shQuote(resultContainer)} ${ShellRunner.shQuote(recipeContainer)}"
                val res = ShellRunner.run(
                    ctx,
                    cmd,
                    10 * 60_000L,
                    onProcess = { proc -> installerProcs[id] = proc }
                )
                val result = RecipeRunner.readResult(ctx, id, resultFileName)
                if (res.rc == 0 && result != null && result.optBoolean("ok", false)) {
                    removeRecord(ctx, id)
                    EgLog.event(ctx, "app.uninstall", "end", "已卸载: $id", JSONObject().put("id", id))
                    Egbox.toastEvent("已卸载 ${recipe.optString("name", id)}")
                } else {
                    val err = result?.optString("error")?.ifBlank { null }
                        ?: result?.optString("message")?.ifBlank { null }
                        ?: ("卸载脚本未成功完成 (rc=${res.rc})")
                    markRecord(ctx, id, JSONObject().put("status", "error")
                        .put("busy", false).put("error", "卸载失败：$err"))
                    EgLog.event(ctx, "app.uninstall", "fail", "$id 卸载失败: $err (rc=${res.rc})", null)
                    Egbox.toastEvent("卸载失败：$err")
                }
            } catch (t: Throwable) {
                markRecord(ctx, id, JSONObject().put("status", "error")
                    .put("error", "卸载异常：" + (t.message ?: t.javaClass.simpleName)))
                EgLog.event(ctx, "app.uninstall", "fail", "$id 卸载异常: ${t.message}", null)
            } finally {
                installerProcs.remove(id)
                activeInstallIds.remove(id)
                markBusy(ctx, id, false)
                busy.set(false)
            }
        }
        t.isDaemon = true
        t.name = "egbox-uninstall-$id"
        t.start()
    }

    // ------------------------------------------------------------ 登录

    /**
     * 登录（支持容器未就绪自动初始化、应用未安装自动安装，支持重试取代旧尝试）：
     * 每次点击递增 [loginSeq]，旧后台循环与旧容器脚本自行退出，互不覆盖结果文件。
     * 同步写入「正在准备」状态并置 loginBusy=true（不占安装 busy，不锁卡片按钮）。
     */
    /**
     * 登录入口（幂等单飞）：
     * - force = false（点卡片「登录」、未登录自动拉起）：若已有正在进行的登录线程，直接复用当前会话，
     *   绝不重复拉起第二个 `doubao login`（1 分钟有效期内重复发起会互相抢后台服务导致报错）。
     * - force = true（仅弹窗内「重新获取」按钮）：先递增世代号并作废旧会话，销毁旧进程、清理容器内
     *   遗留登录进程并等待资源释放后，再启动新一轮登录。
     */
    fun login(ctx: Context, id: String, force: Boolean = false) {
        val recipe = RecipeRunner.findRecipe(ctx, id)
        if (recipe == null) {
            markRecord(ctx, id, JSONObject()
                .put("loginBusy", false)
                .put("loginResult", loginErrorJson("目录中未找到配方: $id", "")))
            return
        }
        val loginSpec = recipe.optJSONObject("login") ?: JSONObject()
        val loginType = loginSpec.optString("type", "qr").ifBlank { "qr" }
        if (loginType != "qr") {
            // 非二维码登录绝不由二维码状态机代跑（terminal/url 由 UI 打开应用内交互面板执行）
            markRecord(ctx, id, JSONObject()
                .put("loginBusy", false)
                .put("loginResult", JSONObject()
                    .put("ok", false).put("pending", false).put("qrPath", "")
                    .put("message", loginSpec.optString("cmd", ""))
                    .put("error", "请通过应用内登录面板完成授权")
                    .put("logTail", "")))
            return
        }
        synchronized(loginLock) {
            val existing = loginThreads[id]
            if (!force && existing != null && existing.isAlive) {
                // 已有登录正在出码或等待扫码：静默复用，不重开、不清空当前二维码。
                return
            }
            val gen = seqFor(id).incrementAndGet()
            try {
                File(RecipeRunner.tmpDir(ctx), "login-current-$id.txt").writeText(gen.toString())
            } catch (_: Throwable) { }
            activeLoginProcs.remove(id)?.let { destroyProcessTree(it) }
            autoInstallProcs.remove(id)?.let { destroyProcessTree(it) }
            existing?.let { runCatching { it.interrupt() } }
            val t = Thread { doLogin(ctx, id, recipe, gen) }
            t.isDaemon = true
            t.name = "egbox-login-$id-$gen"
            loginThreads[id] = t
            t.start()
            if (t.isAlive) {
                markRecord(
                    ctx, id, JSONObject()
                        .put("loginBusy", true)
                        .put("loginResult", loginProgressJson(if (force) "正在清理旧登录会话并重新发起…" else "正在检查容器与应用运行环境…"))
                )
            }
        }
    }

    /** 用户主动关闭登录弹窗时调用：递增本应用世代号、精确回收登录与自动安装子进程，绝不留下后台空转。 */
    fun cancelLogin(ctx: Context, id: String) {
        synchronized(loginLock) {
            seqFor(id).incrementAndGet()
            try {
                File(RecipeRunner.tmpDir(ctx), "login-current-$id.txt").writeText("-1")
            } catch (_: Throwable) { }
            activeLoginProcs.remove(id)?.let { destroyProcessTree(it) }
            autoInstallProcs.remove(id)?.let { destroyProcessTree(it) }
            loginThreads.remove(id)?.let { runCatching { it.interrupt() } }
            markRecord(ctx, id, JSONObject().put("loginBusy", false))
        }
    }

    private fun cleanupLeftoverLoginProcs(ctx: Context) {
        runCatching {
            RecipeRunner.ensureScripts(ctx)
            val script = File(RecipeRunner.binDir(ctx), "cleanup-login.sh").absolutePath
            ShellRunner.run(ctx, "bash ${ShellRunner.shQuote(script)}", 20_000L)
        }
    }

    private fun destroyProcessTree(p: Process) {
        runCatching { p.destroy() }
        Thread {
            try {
                Thread.sleep(1500)
                if (p.isAlive) p.destroyForcibly()
            } catch (_: Throwable) { }
        }.apply { isDaemon = true; start() }
    }

    /** 轻量登录/运行状态（供登录弹窗直接轮询 apps.json，不依赖 1.5s 大快照）。 */
    fun loginState(ctx: Context, id: String): JSONObject {
        val rec = RecipeRunner.readApps(ctx).optJSONObject("apps")?.optJSONObject(id) ?: JSONObject()
        return JSONObject()
            .put("busy", loginThreads[id]?.isAlive == true)
            .put("loginResult", rec.optJSONObject("loginResult") ?: JSONObject())
            .put("runResult", reconcileRunResult(ctx, id, rec.optJSONObject("runResult") ?: JSONObject()))
    }

    private fun loginProgressJson(msg: String): JSONObject = JSONObject()
        .put("ok", false).put("pending", false).put("qrPath", "")
        .put("message", msg).put("error", "").put("logTail", "")

    private fun loginErrorJson(error: String, logTail: String): JSONObject = JSONObject()
        .put("ok", false).put("pending", false).put("qrPath", "")
        .put("message", "").put("error", error.ifBlank { "登录失败" })
        .put("logTail", logTail.takeLast(1200))

    private fun doLogin(ctx: Context, id: String, recipe: JSONObject, gen: Long) {
        fun isCurrent(): Boolean = seqFor(id).get() == gen
        fun progress(msg: String) {
            if (isCurrent()) {
                markRecord(ctx, id, JSONObject()
                    .put("loginBusy", true)
                    .put("loginResult", loginProgressJson(msg)))
            }
        }
        fun fail(msg: String, tail: String = "") {
            if (!isCurrent()) return
            markRecord(ctx, id, JSONObject()
                .put("loginBusy", false)
                .put("loginResult", loginErrorJson(msg, tail)))
            EgLog.event(ctx, "app.login", "fail", "登录 $id 失败：$msg", JSONObject().put("id", id))
        }

        try {
            RecipeRunner.ensureScripts(ctx)
            // 启动任何新登录前，先确保上一轮遗留的登录前端/proot 已全部退出并释放后台 socket 锁
            cleanupLeftoverLoginProcs(ctx)
            if (!isCurrent()) return
            val bin = RecipeRunner.binDir(ctx).absolutePath
            val name = recipe.optString("name", id)
            val isQemu = recipe.optString("runtime") == "qemu-x64" || id == "doubao-cli"

            // 1. 防呆：容器未就绪自动初始化并展示实时进度
            if (!containerReadyNow(ctx)) {
                progress("容器未就绪，正在自动初始化运行环境…")
                if (!ContainerManager.state(ctx).optBoolean("installing")) {
                    ContainerManager.install(ctx)
                }
                val deadline = System.currentTimeMillis() + 20 * 60_000L
                var lastPush = 0L
                while (System.currentTimeMillis() < deadline) {
                    if (!isCurrent()) return
                    val st = ContainerManager.state(ctx)
                    val detail = st.optString("detail").ifBlank { "正在准备容器文件…" }
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastPush >= 2500) {
                        lastPush = nowMs
                        progress("自动初始化容器：$detail")
                    }
                    if (containerReadyNow(ctx)) break
                    if (st.optString("state") == "error" && !st.optBoolean("installing")) {
                        fail("容器自动初始化失败，请检查网络或存储空间", detail)
                        return
                    }
                    Thread.sleep(1500)
                }
                if (!containerReadyNow(ctx)) {
                    fail("容器初始化超时，未能完成自动初始化", ContainerManager.state(ctx).optString("detail"))
                    return
                }
            }
            progress("容器已就绪，正在检测 $name 运行环境…")

            // 2. 防呆：未安装或二进制不可执行时自动安装/修复（同步在当前登录线程执行，取消时可精确回收）
            RecipeRunner.writeRecipeFor(ctx, id, recipe)
            var probe = probeBinary(ctx, id, recipe)
            if (probe.rc != 0) {
                progress("$name 尚未安装或运行文件缺失，正在自动安装（约 1~3 分钟）…")
                while (!busy.compareAndSet(false, true)) {
                    if (!isCurrent()) return
                    Thread.sleep(500)
                }
                var installOut = ""
                try {
                    if (!isCurrent()) return
                    val resName = "install-login-$id-$gen.json"
                    val hostRes = File(RecipeRunner.tmpDir(ctx), resName).apply { if (exists()) delete() }
                    val containerRes = RecipeRunner.containerTmpPath(resName)
                    val containerRecipe = RecipeRunner.containerTmpPath("recipe-$id.json")
                    val res = ShellRunner.run(
                        ctx,
                        "bash ${ShellRunner.shQuote("$bin/install-app.sh")} " +
                            "${ShellRunner.shQuote(containerRes)} ${ShellRunner.shQuote(containerRecipe)}",
                        20 * 60_000L,
                        onProcess = { proc -> autoInstallProcs[id] = proc }
                    )
                    installOut = res.out
                    // ShellRunner.run 返回时安装进程已退出，finally 释放 busy 锁绝无残留并发安装
                    if (!isCurrent()) return
                    val ir = readJsonOrNull(hostRes)
                    val iok = res.rc == 0 && ir?.optBoolean("ok") == true
                    if (!iok) {
                        val ierr = ir?.optString("error")?.ifBlank { null }
                            ?: ir?.optString("message")?.ifBlank { null }
                            ?: "安装脚本未成功完成 (rc=${res.rc})"
                        fail("$name 自动安装失败：$ierr", installOut)
                        return
                    }
                    val patch = JSONObject()
                        .put("installed", true)
                        .put("installDir", ir.optString("installDir"))
                        .put("version", ir.optString("version"))
                        .put("bins", ir.optJSONArray("bins") ?: recipe.optJSONArray("bins") ?: JSONArray())
                        .put("status", "ready")
                        .put("error", "")
                    markRecord(ctx, id, patch)
                } finally {
                    autoInstallProcs.remove(id)
                    busy.set(false)
                }
                probe = probeBinary(ctx, id, recipe)
                if (probe.rc != 0) {
                    fail("$name 安装后仍无法运行（可能缺少兼容库）", (probe.out + "\n" + installOut).takeLast(1000))
                    return
                }
            }

            if (!isCurrent()) return
            progress("正在启动豆包登录并申请二维码…")

            // 3. 在独立 workDir 运行官方 login --qr=png 脚本（与安装结果文件完全隔离）
            // 独立 workDir 带时间戳，避免 App 重启后世代号重算复用旧目录导致读到历史 result.json
            val workDirName = "login-$gen-" + System.currentTimeMillis()
            val workDirHost = File(RecipeRunner.tmpDir(ctx), workDirName).apply { mkdirs() }
            val workDirContainer = "/mnt/egbox/tmp/$workDirName"
            File(RecipeRunner.tmpDir(ctx), "login-current-$id.txt").writeText(gen.toString())
            val loginRecipe = JSONObject(recipe.toString())
                .put("_workDir", workDirContainer)
                .put("_gen", gen)
            RecipeRunner.writeJsonAtomic(File(workDirHost, "recipe.json"), loginRecipe)

            val resultFile = File(workDirHost, "result.json")
            val loginProc = ShellRunner.startProcess(
                ctx,
                "bash ${ShellRunner.shQuote("$bin/login-app.sh")} ${ShellRunner.shQuote("$workDirContainer/recipe.json")}"
            )
            activeLoginProcs[id] = loginProc
            val shellBuf = StringBuilder()
            val gobbler = Thread {
                try {
                    loginProc.inputStream.use { ins ->
                        val b = ByteArray(4096)
                        while (true) {
                            val n = ins.read(b)
                            if (n < 0) break
                            synchronized(shellBuf) {
                                shellBuf.append(String(b, 0, n, Charsets.UTF_8))
                                if (shellBuf.length > 32768) shellBuf.delete(0, shellBuf.length - 16384)
                            }
                        }
                    }
                } catch (_: Throwable) { }
            }.apply { isDaemon = true; start() }

            val loginStartMs = System.currentTimeMillis()
            try {
                var lastWritten = ""
                while (loginProc.isAlive) {
                    if (!isCurrent()) {
                        destroyProcessTree(loginProc)
                        return
                    }
                    if (System.currentTimeMillis() - loginStartMs > 7 * 60_000L + 30_000L) {
                        destroyProcessTree(loginProc)
                        fail("登录超时，请点击「重新获取」重试", synchronized(shellBuf) { shellBuf.toString().takeLast(800) })
                        return
                    }
                    val interim = readJsonOrNull(resultFile)
                    if (interim != null && interim.length() > 0) {
                        // 脚本主动取消：跳出等待循环，进入退出后收尾（走静默取消分支，不当失败刷错）
                        if (interim.optBoolean("cancelled", false)) break
                        if (interim.has("error")) {
                            val mapped = toLoginResult(ctx, interim)
                            if (mapped.toString() != lastWritten) {
                                lastWritten = mapped.toString()
                                markRecord(ctx, id, JSONObject()
                                    .put("loginBusy", true)
                                    .put("loginResult", mapped))
                            }
                        }
                    }
                    Thread.sleep(400)
                }
            } finally {
                activeLoginProcs.remove(id, loginProc)
                if (loginProc.isAlive) runCatching { loginProc.destroy() }
            }
            if (!isCurrent()) return

            val shellOut = synchronized(shellBuf) { shellBuf.toString() }
            val result = readJsonOrNull(resultFile) ?: parseLastJsonObject(shellOut)

            // 用户主动取消（脚本以退出码 0 写出 cancelled:true）：静默收尾——
            // 不标红失败、不弹 toast、不触发后续自动后台运行；旧世代（!isCurrent）保持静默不写脏状态。
            if (result != null && result.optBoolean("cancelled", false)) {
                if (isCurrent()) {
                    markRecord(ctx, id, JSONObject()
                        .put("loginBusy", false)
                        .put("loginResult", JSONObject()
                            .put("ok", false).put("pending", false).put("cancelled", true)
                            .put("qrPath", "")
                            .put("message", result.optString("message").ifBlank { "登录已取消" })
                            .put("error", "")
                            .put("logTail", result.optString("logTail", ""))))
                    EgLog.event(ctx, "app.login", "cancel", "登录已取消: $id",
                        JSONObject().put("id", id))
                }
                return
            }

            val loginResult: JSONObject
            if (result != null) {
                val mapped = toLoginResult(ctx, result)
                if (mapped.optBoolean("pending")) {
                    val tail = mapped.optString("logTail").ifBlank { shellOut.takeLast(600) }
                    loginResult = loginErrorJson("登录流程异常中断，请重新获取", tail)
                } else if (!mapped.optBoolean("ok") && mapped.optString("error").isBlank()) {
                    val tail = mapped.optString("logTail").ifBlank { shellOut.takeLast(600) }
                    loginResult = loginErrorJson("登录失败：" + extractBriefError(shellOut, "请重试"), tail)
                } else {
                    loginResult = mapped
                    if (mapped.optBoolean("ok")) {
                        loginResult.put("pending", false)
                    }
                }
            } else {
                loginResult = loginErrorJson(
                    "登录脚本未返回结果：" + extractBriefError(shellOut, "退出异常"),
                    shellOut.takeLast(1000)
                )
            }
            val ok = loginResult.optBoolean("ok") && !loginResult.optBoolean("pending")
            val loginPatch = JSONObject()
                .put("loginBusy", false)
                .put("loginResult", loginResult)
            if (ok) loginPatch.put("loggedIn", true)
            markRecord(ctx, id, loginPatch)
            EgLog.event(
                ctx, "app.login", if (ok) "end" else "fail",
                if (ok) "登录成功：$id" else "登录失败：${loginResult.optString("error")}",
                JSONObject().put("id", id).put("error", loginResult.optString("error"))
            )

            // 登录成功后自动帮用户触发一次后台运行（防呆，无需用户再手动点运行）
            if (ok && isQemu) {
                Thread {
                    Thread.sleep(1500)
                    startHeadlessRun(ctx, id, recipe, allowLogin = false, onNeedLogin = null)
                }.apply { isDaemon = true; start() }
            }
        } catch (t: Throwable) {
            fail("登录流程异常：" + (t.message ?: t.javaClass.simpleName), t.stackTraceToString())
        } finally {
            loginThreads.remove(id, Thread.currentThread())
        }
    }

    private fun readJsonOrNull(f: File): JSONObject? = try {
        if (f.exists()) {
            val txt = f.readText()
            if (txt.isBlank()) null else JSONObject(txt)
        } else null
    } catch (_: Throwable) { null }

    private fun parseLastJsonObject(text: String): JSONObject? {
        for (ln in text.lines().reversed()) {
            val t = ln.trim()
            if (t.startsWith("{") && t.endsWith("}")) {
                try { return JSONObject(t) } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun extractBriefError(text: String, fallback: String): String {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("__EG_RUN_RC=") }
        val keys = listOf("error", "failed", "失败", "错误", "无法", "unavailable", "required", "超时")
        val found = lines.lastOrNull { ln -> keys.any { ln.contains(it, ignoreCase = true) } } ?: lines.lastOrNull()
        return (found ?: fallback).take(140)
    }

    private fun containerReadyNow(ctx: Context): Boolean = try {
        ContainerManager.isReady(ctx)
    } catch (_: Throwable) { false }

    /** 检测容器内应用二进制是否可执行；qemu-x64 配方额外验证 wrapper 在 qemu 下能正常跑通 -v。 */
    private fun probeBinary(ctx: Context, id: String, recipe: JSONObject): ShellRunner.Result {
        val pd = RecipeRunner.binDir(ctx).absolutePath + "/proot-distro"
        val eg = RecipeRunner.egboxDir(ctx).absolutePath
        val prefixHome = File(ctx.filesDir.parentFile ?: ctx.filesDir, "home").absolutePath
        val base = "$pd login debian --bind $eg:/mnt/egbox --bind $prefixHome:/root -- "
        val bins = recipe.optJSONArray("bins")
        val binName = if (bins != null && bins.length() > 0) bins.optString(0) else id
        val wrapper = "/usr/local/bin/$binName"
        val inner = if (id == "doubao-cli" || recipe.optString("runtime") == "qemu-x64") {
            "[ -x \"$wrapper\" ] && timeout 45 \"$wrapper\" -v >/dev/null 2>&1"
        } else {
            "[ -x \"$wrapper\" ] || command -v ${ShellRunner.shQuote(binName)} >/dev/null 2>&1"
        }
        return ShellRunner.run(
            ctx,
            base + "bash -c ${ShellRunner.shQuote(inner)}",
            90_000L
        )
    }

    /**
     * 无头后台运行：直接后台执行，不启动 TermuxActivity / TermuxService。
     * 成功/失败写入 apps.json 的 runResult，并通过 Toast 通知用户；若检测到未登录则自动发起登录。
     */
    fun runApp(ctx: Context, id: String, onNeedLogin: (() -> Unit)? = null) {
        val recipe = RecipeRunner.findRecipe(ctx, id)
        if (recipe == null) {
            Egbox.toastEvent("运行失败：未找到该应用配方")
            return
        }
        if (stoppingRuns.contains(id)) {
            Egbox.toastEvent("正在停止后台，请稍候再运行")
            return
        }
        val t = Thread {
            try {
                startHeadlessRun(ctx, id, recipe, allowLogin = true, onNeedLogin = onNeedLogin)
            } finally {
                activeRunThreads.remove(id, Thread.currentThread())
            }
        }
        t.isDaemon = true
        t.name = "egbox-run-$id"
        activeRunThreads[id] = t
        t.start()
    }

    private fun startHeadlessRun(
        ctx: Context,
        id: String,
        recipe: JSONObject,
        allowLogin: Boolean,
        onNeedLogin: (() -> Unit)?,
    ) {
        activeRunThreads[id] = Thread.currentThread()
        val existing = activeRuns[id]
        if (existing != null && existing.isAlive) {
            val prevToken = activeRunTokens[id] ?: RecipeRunner.readApps(ctx).optJSONObject("apps")
                ?.optJSONObject(id)?.optJSONObject("runResult")?.optString("runToken").orEmpty()
            markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
                .put("ok", true).put("running", true).put("busy", false)
                .put("message", "运行成功（服务已在后台运行）")
                .put("runToken", prevToken).put("at", System.currentTimeMillis())))
            Egbox.toastEvent("运行成功（已在后台运行）")
            return
        }

        val token = "egboxrun_${id.replace(Regex("[^A-Za-z0-9]"), "")}_${System.currentTimeMillis()}"
        activeRunTokens[id] = token
        fun isCurrent(): Boolean = activeRunTokens[id] == token && !stoppingRuns.contains(id)

        fun markRun(ok: Boolean, running: Boolean, busyNow: Boolean, msg: String) {
            if (!isCurrent()) return
            markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
                .put("ok", ok).put("running", running).put("busy", busyNow)
                .put("message", msg).put("runToken", token)
                .put("at", System.currentTimeMillis())))
        }
        fun needLogin() {
            if (!isCurrent()) return
            activeRuns.remove(id)?.let { runCatching { it.destroyForcibly() } }
            activeRunTokens.remove(id, token)
            markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
                .put("ok", false).put("running", false).put("busy", false)
                .put("message", "未登录，正在自动发起扫码登录…").put("runToken", "")
                .put("at", System.currentTimeMillis())))
            Egbox.toastEvent("检测到未登录，已自动帮你发起登录")
            EgLog.event(ctx, "app.run", "need_login", "$id 未登录，自动拉起登录", JSONObject().put("id", id))
            if (allowLogin) {
                if (onNeedLogin != null) {
                    mainHandler.post { runCatching { onNeedLogin.invoke() } }
                } else {
                    login(ctx, id)
                }
            }
        }

        try {
            runCatching { RecipeRunner.ensureScripts(ctx) }
            if (!isCurrent()) return
            markRun(false, false, true, "正在后台启动…")
            val isQemuDoubao = id == "doubao-cli" ||
                (recipe.optString("runtime") == "qemu-x64" && recipe.optString("pkg").contains("doubao"))

            val fullCmd: String = if (isQemuDoubao) {
                // doubao 裸二进制是交互式 TUI；后台运行走官方 --service-start 非交互命令。
                // 成功后用 exec sleep 保持 proot 主 tracee 存活，避免 --kill-on-exit 杀掉后台服务守护进程。
                // 注入 EGBOX_RUN_TOKEN，供「停止」精确识别并清理本进程树及其派生守护。
                val inner = "export EGBOX_RUN_TOKEN=${ShellRunner.shQuote(token)}; " +
                    "python3 /mnt/egbox/bin/eg_qemu_compat.py 2>&1; crc=\$?; " +
                    "if [ \$crc -ne 0 ]; then echo __EG_RUN_RC=\$crc; exit \$crc; fi; " +
                    "dcli --service-start 2>&1; rc=\$?; echo __EG_RUN_RC=\$rc; " +
                    "if [ \$rc -eq 0 ]; then exec sleep 86400; else exit \$rc; fi"
                val base = runCommand(ctx, id).substringBefore(" -- ") + " -- "
                base + "bash -c " + ShellRunner.shQuote(inner)
            } else {
                "EGBOX_RUN_TOKEN=${ShellRunner.shQuote(token)} " + runCommand(ctx, id) + " </dev/null"
            }

            EgLog.event(ctx, "app.run", "start", "后台运行 $id（无头模式）", JSONObject().put("id", id))
            val proc = try {
                ShellRunner.startProcess(ctx, fullCmd)
            } catch (t: Throwable) {
                markRun(false, false, false, "运行失败：无法启动后台进程（${t.message}）")
                activeRunTokens.remove(id, token)
                Egbox.toastEvent("运行失败：无法启动后台进程")
                return
            }
            activeRuns[id] = proc
            if (!isCurrent()) {
                runCatching { proc.destroyForcibly() }
                return
            }

            val logsDir = File(RecipeRunner.egboxDir(ctx), "logs").apply { mkdirs() }
            val logFile = File(logsDir, "run-$id.log")
            val buf = StringBuilder()
            Thread {
                try {
                    FileOutputStream(logFile, true).use { fos ->
                        proc.inputStream.use { ins ->
                            val b = ByteArray(4096)
                            while (true) {
                                val n = ins.read(b)
                                if (n < 0) break
                                val chunk = String(b, 0, n, Charsets.UTF_8)
                                synchronized(buf) {
                                    buf.append(chunk)
                                    if (buf.length > 65536) buf.delete(0, buf.length - 32768)
                                }
                                runCatching { fos.write(b, 0, n); fos.flush() }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val startAt = System.currentTimeMillis()
            val limitMs = if (isQemuDoubao) 120_000L else 12_000L
            var lastPush = 0L
            while (true) {
                if (!isCurrent()) {
                    runCatching { proc.destroyForcibly() }
                    return
                }
                val snapshot = synchronized(buf) { buf.toString() }
                if (snapshot.contains("login_required")) {
                    needLogin()
                    return
                }
                if (isQemuDoubao) {
                    if (snapshot.contains("__EG_RUN_RC=")) break
                    if (!proc.isAlive) break
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - startAt > limitMs) {
                        markRun(true, true, false, "运行命令已在后台执行（等待服务响应超时）")
                        if (isCurrent()) startRunWatcher(ctx, id, proc, token)
                        Egbox.toastEvent("运行成功（后台执行中）")
                        return
                    }
                    if (nowMs - lastPush >= 4000) {
                        lastPush = nowMs
                        markRun(false, false, true, "正在后台启动…（已等待 ${(nowMs - startAt) / 1000} 秒）")
                    }
                    Thread.sleep(300)
                } else {
                    if (!proc.isAlive) break
                    if (System.currentTimeMillis() - startAt > limitMs) {
                        markRun(true, true, false, "运行成功（正在后台运行）")
                        if (isCurrent()) startRunWatcher(ctx, id, proc, token)
                        Egbox.toastEvent("运行成功")
                        EgLog.event(ctx, "app.run", "ok", "运行成功（后台持续运行）：$id", JSONObject().put("id", id))
                        return
                    }
                    Thread.sleep(250)
                }
            }

            Thread.sleep(300)
            if (!isCurrent()) {
                runCatching { proc.destroyForcibly() }
                return
            }
            val out = synchronized(buf) { buf.toString() }
            if (out.contains("login_required")) {
                needLogin()
                return
            }

            if (isQemuDoubao) {
                val m = Regex("__EG_RUN_RC=(\\d+)").find(out)
                val rc = m?.groupValues?.get(1)?.toIntOrNull()
                if (rc == 0 && proc.isAlive) {
                    activeRuns[id] = proc
                    markRun(true, true, false, "运行成功")
                    if (isCurrent()) startRunWatcher(ctx, id, proc, token)
                    Egbox.toastEvent("运行成功")
                    EgLog.event(ctx, "app.run", "ok", "运行成功：$id --service-start", JSONObject().put("id", id))
                } else {
                    activeRuns.remove(id, proc)
                    runCatching { proc.destroyForcibly() }
                    val msg = "运行失败：" + extractBriefError(out, "退出码 ${rc ?: -1}")
                    markRun(false, false, false, msg)
                    activeRunTokens.remove(id, token)
                    Egbox.toastEvent("运行失败，详情见应用卡片")
                    EgLog.event(ctx, "app.run", "fail", "运行失败：$id rc=$rc", JSONObject().put("id", id))
                }
            } else {
                val alive = proc.isAlive
                val rc = if (!alive) runCatching { proc.exitValue() }.getOrDefault(-1) else 0
                if (alive) {
                    activeRuns[id] = proc
                    markRun(true, true, false, "运行成功")
                    if (isCurrent()) startRunWatcher(ctx, id, proc, token)
                    Egbox.toastEvent("运行成功")
                } else if (rc == 0) {
                    activeRuns.remove(id, proc)
                    markRun(true, false, false, "运行成功")
                    activeRunTokens.remove(id, token)
                    Egbox.toastEvent("运行成功")
                } else {
                    activeRuns.remove(id, proc)
                    val msg = "运行失败：" + extractBriefError(out, "退出码 $rc")
                    markRun(false, false, false, msg)
                    activeRunTokens.remove(id, token)
                    Egbox.toastEvent("运行失败，详情见应用卡片")
                }
                EgLog.event(ctx, "app.run", if (rc == 0 || alive) "ok" else "fail", "运行 $id rc=$rc", JSONObject().put("id", id))
            }
        } catch (_: InterruptedException) {
            // 停止按钮中断了等待：进程清理由 stopHeadlessRun 负责，这里只确保不再写「运行成功」。
        } catch (t: Throwable) {
            if (isCurrent()) {
                markRun(false, false, false, "运行异常：" + (t.message ?: "未知错误"))
                activeRunTokens.remove(id, token)
            }
        } finally {
            activeRunThreads.remove(id, Thread.currentThread())
            Thread.interrupted()
        }
    }

    /**
     * 停止后台无头运行：
     * 1) 立即作废运行世代并中断启动线程，防止旧线程回写「运行成功」或触发自动登录；
     * 2) 销毁内存中跟踪的进程句柄；
     * 3) 后台执行 stop-run.sh 清理带 token 的会话（及旧版本遗留的未带 token 豆包后台），并写入「已停止」。
     */
    fun stopApp(ctx: Context, id: String) {
        if (!stoppingRuns.add(id)) return
        val curToken = activeRunTokens.remove(id)
        activeRunThreads.remove(id)?.let { runCatching { it.interrupt() } }
        activeRuns.remove(id)?.let { destroyProcessTree(it) }
        val savedToken = RecipeRunner.readApps(ctx).optJSONObject("apps")
            ?.optJSONObject(id)?.optJSONObject("runResult")?.optString("runToken").orEmpty()
        val tokenToClean = curToken ?: savedToken
        markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
            .put("ok", true).put("running", false).put("busy", false)
            .put("message", "正在停止…").put("runToken", tokenToClean)
            .put("at", System.currentTimeMillis())))

        Thread {
            try {
                stopHeadlessRun(ctx, id, tokenToClean)
            } catch (t: Throwable) {
                markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
                    .put("ok", false).put("running", false).put("busy", false)
                    .put("message", "停止异常：" + (t.message ?: "未知错误"))
                    .put("runToken", "").put("at", System.currentTimeMillis())))
            } finally {
                stoppingRuns.remove(id)
            }
        }.apply {
            isDaemon = true
            name = "egbox-stop-$id"
            start()
        }
    }

    private fun stopHeadlessRun(ctx: Context, id: String, token: String) {
        val recipe = RecipeRunner.findRecipe(ctx, id)
        val isDoubao = id == "doubao-cli" ||
            (recipe != null && recipe.optString("runtime") == "qemu-x64" && recipe.optString("pkg").contains("doubao"))
        // 登录正在进行时绝不清理豆包后台守护（以本进程真实存活的登录线程为准，不受残留 loginBusy 干扰）。
        val loginActive = loginThreads[id]?.isAlive == true
        val cleanDaemon = isDoubao && !loginActive

        runCatching { RecipeRunner.ensureScripts(ctx) }
        val script = File(RecipeRunner.binDir(ctx), "stop-run.sh").absolutePath
        val tokArg = if (token.isNotBlank()) token else "-"
        val daemonArg = if (cleanDaemon) "1" else "0"
        val myPid = android.os.Process.myPid()
        val cmd = "bash ${ShellRunner.shQuote(script)} ${ShellRunner.shQuote(tokArg)} " +
            "${ShellRunner.shQuote(id)} $daemonArg $myPid"

        var res = ShellRunner.run(ctx, cmd, 25_000L)
        val residualToken = if (token.isNotBlank()) {
            runCatching { findTokenPids(token).isNotEmpty() }.getOrDefault(false)
        } else false
        if (res.rc != 0 || residualToken) {
            res = ShellRunner.run(ctx, cmd, 25_000L)
        }
        val stillToken = if (token.isNotBlank()) {
            runCatching { findTokenPids(token).isNotEmpty() }.getOrDefault(false)
        } else false
        val stopped = res.rc == 0 && !stillToken

        markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
            .put("ok", stopped).put("running", false).put("busy", false)
            .put("message", if (stopped) "已停止" else "部分后台进程未退出，可再点一次停止")
            .put("runToken", "").put("at", System.currentTimeMillis())))
        if (stopped) {
            Egbox.toastEvent("已停止")
            EgLog.event(ctx, "app.run", "stopped", "已停止后台运行：$id", JSONObject().put("id", id))
        } else {
            Egbox.toastEvent("部分后台进程未退出，可再点一次停止")
            EgLog.event(ctx, "app.run", "stop_partial", "停止后仍有残留：$id ${res.out.take(200)}",
                JSONObject().put("id", id))
        }
    }

    /** 监听后台保活进程自身退出：自动把卡片运行状态改回未运行（停止/被新会话替换时静默退出）。 */
    private fun startRunWatcher(ctx: Context, id: String, proc: Process, token: String) {
        Thread {
            try {
                while (proc.isAlive && activeRuns[id] == proc &&
                    activeRunTokens[id] == token && !stoppingRuns.contains(id)
                ) {
                    Thread.sleep(2000L)
                }
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (stoppingRuns.contains(id) || activeRunTokens[id] != token) return@Thread
            if (activeRuns.remove(id, proc)) {
                activeRunTokens.remove(id, token)
                markRecord(ctx, id, JSONObject().put("runResult", JSONObject()
                    .put("ok", true).put("running", false).put("busy", false)
                    .put("message", "运行已结束（后台进程已退出）")
                    .put("runToken", "").put("at", System.currentTimeMillis())))
            }
        }.apply {
            isDaemon = true
            name = "egbox-watch-$id"
            start()
        }
    }

    /** 纯 Kotlin 读取 /proc 检查带指定 EGBOX_RUN_TOKEN 的本 UID 进程是否仍存活（跨 App 进程重启有效）。 */
    private fun findTokenPids(token: String): List<Int> {
        if (token.isBlank()) return emptyList()
        val self = android.os.Process.myPid()
        val out = ArrayList<Int>()
        val dirs = File("/proc").listFiles { f ->
            f.isDirectory && f.name.isNotEmpty() && f.name.all { c -> c.isDigit() }
        } ?: return emptyList()
        for (d in dirs) {
            val pid = d.name.toIntOrNull() ?: continue
            if (pid == self) continue
            val cmd = runCatching {
                String(File(d, "cmdline").readBytes(), Charsets.UTF_8).replace('\u0000', ' ')
            }.getOrDefault("")
            if (cmd.isBlank() || cmd.startsWith("eg.box.app")) continue
            if (cmd.contains(token)) {
                out.add(pid)
                continue
            }
            val envHit = runCatching {
                String(File(d, "environ").readBytes(), Charsets.UTF_8)
                    .contains("EGBOX_RUN_TOKEN=$token")
            }.getOrDefault(false)
            if (envHit) out.add(pid)
        }
        return out
    }

    /** 对已稳定运行且带标记的会话做存活校正：后台已退出但 runResult 仍是 running=true 时自动纠正并落盘一次。 */
    private fun reconcileRunResult(ctx: Context?, id: String, runRes: JSONObject): JSONObject {
        val running = runRes.optBoolean("running", false)
        val busyNow = runRes.optBoolean("busy", false)
        val token = runRes.optString("runToken", "")
        if (!running || busyNow || token.isBlank()) return runRes
        if (stoppingRuns.contains(id)) return runRes
        if (activeRuns[id]?.isAlive == true && activeRunTokens[id] == token) return runRes
        // 刚写入 running=true 的前几秒不扫描，避免进程刚拉起时的瞬态读数误判
        if (System.currentTimeMillis() - runRes.optLong("at", 0L) < 4000L) return runRes
        val alive = runCatching { findTokenPids(token).isNotEmpty() }.getOrDefault(true)
        if (alive) return runRes
        val adjusted = JSONObject(runRes.toString())
            .put("ok", true).put("running", false).put("busy", false)
            .put("message", "已停止（后台已退出）")
            .put("runToken", "")
        if (ctx != null) {
            runCatching { markRecord(ctx, id, JSONObject().put("runResult", adjusted)) }
        }
        return adjusted
    }

    /** 容器内 /mnt/egbox/... 路径映射成 App 可直接读取的宿主文件路径。 */
    private fun toLoginResult(ctx: Context, result: JSONObject): JSONObject {
        val rawQr = result.optString("qrPath", "")
        val localQr = when {
            rawQr.isBlank() -> ""
            rawQr.startsWith("/mnt/egbox/") -> File(
                RecipeRunner.egboxDir(ctx), rawQr.removePrefix("/mnt/egbox/")
            ).absolutePath
            else -> rawQr
        }
        return JSONObject()
            .put("ok", result.optBoolean("ok", false) && !result.optBoolean("pending", false))
            .put("pending", result.optBoolean("pending", false))
            .put("cancelled", result.optBoolean("cancelled", false))
            .put("qrPath", localQr)
            .put("message", result.optString("message", ""))
            .put("logTail", result.optString("logTail", ""))
            .put("error", result.optString("error", ""))
    }

    // ------------------------------------------------------------ 运行命令

    /** 在容器中运行该应用的命令串（包装器在容器 /usr/local/bin 下）。 */
    fun runCommand(ctx: Context, id: String): String {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: return ""
        val egbox = RecipeRunner.egboxDir(ctx).absolutePath
        val home = RecipeRunner.home(ctx).absolutePath
        val bind = "--bind ${ShellRunner.shQuote("$egbox:/mnt/egbox")} --bind ${ShellRunner.shQuote("$home:/root")}"
        val pd = RecipeRunner.binDir(ctx).absolutePath + "/proot-distro"
        if (recipe.optString("type") == "custom") {
            // custom 的 installCmd 在容器内执行，runCmd 同样必须在容器内运行（裸返回 runCmd 会在宿主环境执行失败）。
            val runCmd = recipe.optString("runCmd")
                .ifBlank { recipe.optJSONArray("bins")?.optString(0).orEmpty() }
            if (runCmd.isBlank()) return ""
            return "${ShellRunner.shQuote(pd)} login debian $bind -- bash -lc ${ShellRunner.shQuote(runCmd)}"
        }
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        if (bins.length() == 0) return ""
        val bin = bins.optString(0)
        return "${ShellRunner.shQuote(pd)} login debian $bind -- $bin"
    }

    // ------------------------------------------------------------ 自定义配方

    /** 新增自定义配方，返回生成的 id。 */
    fun addCustom(ctx: Context, name: String, installCmd: String, runCmd: String, loginCmd: String): String {
        val ts = System.currentTimeMillis()
        val slug = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24)
        val id = "custom-$slug-$ts"
        val entry = JSONObject()
            .put("id", id)
            .put("name", name)
            .put("vendor", "自定义")
            .put("type", "custom")
            .put("runtime", "script")
            .put("pkg", "")
            .put("bins", JSONArray().put(runCmd.ifBlank { id }))
            .put("installCmd", installCmd)
            .put("runCmd", runCmd)
            .put("login", JSONObject().put("type", "terminal").put("cmd", loginCmd))
            .put("env", JSONObject())
            .put("notes", "用户自定义配方")
            .put("verified", false)

        synchronized(customAppsLock) {
            val custom = RecipeRunner.customApps(ctx)
            custom.put(entry)
            RecipeRunner.writeJsonAtomic(
                RecipeRunner.customJson(ctx),
                JSONObject().put("apps", custom)
            )
        }
        EgLog.event(ctx, "app.custom", "end", "新增自定义配方: $name", JSONObject().put("id", id))
        return id
    }

    /** 重读内置 catalog 写缓存，返回合并后的 catalog JSON 字符串。 */
    fun refresh(ctx: Context): String {
        val builtin = RecipeRunner.builtinCatalog(ctx)
        RecipeRunner.writeJsonAtomic(
            RecipeRunner.catalogCache(ctx),
            JSONObject().put("schema", 1).put("apps", builtin)
        )
        val merged = RecipeRunner.mergedCatalog(ctx)
        return JSONObject().put("schema", 1).put("apps", merged).toString()
    }

    fun ensureScripts(ctx: Context) = RecipeRunner.ensureScripts(ctx)

    // ------------------------------------------------------------ 记录维护

    private fun markBusy(ctx: Context, id: String, busy: Boolean) {
        RecipeRunner.updateApps(ctx) { root ->
            val apps = root.optJSONObject("apps") ?: return@updateApps
            val rec = apps.optJSONObject(id) ?: return@updateApps
            rec.put("busy", busy)
        }
    }

    /** 持久化写入该应用的 loggedIn 状态（加锁原子合并，保留 busy/loginResult 等其它字段）。 */
    fun markLoggedIn(ctx: Context, id: String, loggedIn: Boolean) {
        markRecord(ctx, id, JSONObject().put("loggedIn", loggedIn))
    }

    /** 合并写入一条 apps.json 记录（在全局 appsLock 内原子读-改-写，保留已有字段）。 */
    private fun markRecord(ctx: Context, id: String, patch: JSONObject) {
        RecipeRunner.updateApps(ctx) { root ->
            val apps = root.optJSONObject("apps") ?: JSONObject()
            val rec = apps.optJSONObject(id) ?: JSONObject().put("id", id)
            val it = patch.keys()
            while (it.hasNext()) {
                val k = it.next()
                rec.put(k, patch.opt(k))
            }
            apps.put(id, rec)
            root.put("apps", apps)
        }
    }

    private fun removeRecord(ctx: Context, id: String) {
        RecipeRunner.updateApps(ctx) { root ->
            val apps = root.optJSONObject("apps") ?: JSONObject()
            apps.remove(id)
            root.put("apps", apps)
        }
    }
}
