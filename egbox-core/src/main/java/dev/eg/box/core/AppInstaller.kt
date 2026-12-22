package dev.eg.box.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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

    private val busy = AtomicBoolean(false)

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
            out.put(mergeRecord(recipe, apps.optJSONObject(id)))
        }
        // 已装但目录中已不存在的条目（兜底展示）
        val keys = apps.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (!seen.contains(id)) {
                val rec = apps.optJSONObject(id) ?: continue
                out.put(mergeRecord(JSONObject().put("id", id), rec))
            }
        }
        return out
    }

    private fun mergeRecord(recipe: JSONObject, rec: JSONObject?): JSONObject {
        val r = JSONObject(recipe.toString())
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        val run = if (bins.length() > 0) bins.optString(0) else recipe.optString("runCmd", "")
        r.put("bins", bins)
        r.put("run", rec?.optString("run") ?: run)
        r.put("installed", rec != null && rec.optBoolean("installed", false))
        r.put("version", rec?.optString("version") ?: "")
        r.put("status", rec?.optString("status") ?: "absent")
        r.put("busy", rec?.optBoolean("busy", false) ?: false)
        r.put("error", rec?.optString("error") ?: "")
        r.put("note", recipe.optString("notes", ""))
        r.put("runtime", recipe.optString("runtime", "native"))
        r.put("type", recipe.optString("type", ""))
        r.put("login", recipe.optJSONObject("login") ?: JSONObject())
        r.put("loginResult", rec?.optJSONObject("loginResult") ?: JSONObject())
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
        Thread {
            if (busy.compareAndSet(false, true)) {
                try {
                    RecipeRunner.ensureScripts(ctx)
                    if (!ContainerManager.isReady(ctx)) {
                        markRecord(ctx, id, JSONObject().put("status", "error")
                            .put("error", "容器未就绪，请先初始化容器").put("busy", false))
                        EgLog.event(ctx, "app.$action", "fail", "容器未就绪: $id", null)
                        return@Thread
                    }
                    markBusy(ctx, id, true)
                    EgLog.event(ctx, "app.$action", "start", "$action: ${recipe.optString("name", id)}",
                        JSONObject().put("id", id).put("type", recipe.optString("type")))

                    RecipeRunner.writeRecipe(ctx, recipe)
                    val bin = RecipeRunner.binDir(ctx).absolutePath
                    val script = if (action == "update") "update-app.sh" else "install-app.sh"
                    val res = ShellRunner.run(
                        ctx,
                        "bash ${ShellRunner.shQuote("$bin/$script")}",
                        30 * 60_000L
                    )
                    val result = RecipeRunner.readResult(ctx, id)
                    if (result != null && result.optBoolean("ok", false)) {
                        val rec = JSONObject()
                            .put("installed", true)
                            .put("version", result.optString("version", recipe.optString("version", "")))
                            .put("installDir", result.optString("installDir", ""))
                            .put("bins", result.optJSONObject("bins") ?: recipe.optJSONArray("bins") ?: JSONArray())
                            .put("status", "ready")
                            .put("busy", false)
                            .put("error", "")
                            .put("installedAt", System.currentTimeMillis())
                        markRecord(ctx, id, rec)
                        EgLog.event(ctx, "app.$action", "end",
                            "已安装 ${recipe.optString("name", id)} ${result.optString("version", "")}",
                            JSONObject().put("id", id))
                    } else {
                        val err = result?.optString("error") ?: ("脚本退出 rc=${res.rc}")
                        markRecord(ctx, id, JSONObject().put("status", "error")
                            .put("busy", false).put("error", err))
                        EgLog.event(ctx, "app.$action", "fail", "$id 安装失败: $err",
                            JSONObject().put("id", id))
                    }
                } catch (t: Throwable) {
                    markRecord(ctx, id, JSONObject().put("status", "error")
                        .put("busy", false).put("error", t.message ?: "异常"))
                    EgLog.event(ctx, "app.$action", "fail", "$id 异常: ${t.message}", null)
                    EgLog.diag(ctx, "app", "error", t.stackTraceToString())
                } finally {
                    busy.set(false)
                }
            } else {
                EgLog.diag(ctx, "app", "info", "已有安装任务在执行，跳过: $id")
            }
        }.start()
    }

    // ------------------------------------------------------------ 卸载

    fun uninstall(ctx: Context, id: String) {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: JSONObject().put("id", id)
        Thread {
            try {
                RecipeRunner.ensureScripts(ctx)
                EgLog.event(ctx, "app.uninstall", "start", "卸载: $id", JSONObject().put("id", id))
                RecipeRunner.writeRecipe(ctx, recipe)
                val bin = RecipeRunner.binDir(ctx).absolutePath
                ShellRunner.run(
                    ctx,
                    "bash ${ShellRunner.shQuote("$bin/uninstall-app.sh")} ${ShellRunner.shQuote(id)}",
                    10 * 60_000L
                )
                removeRecord(ctx, id)
                EgLog.event(ctx, "app.uninstall", "end", "已卸载: $id", JSONObject().put("id", id))
            } catch (t: Throwable) {
                EgLog.event(ctx, "app.uninstall", "fail", "$id 卸载失败: ${t.message}", null)
            }
        }.start()
    }

    // ------------------------------------------------------------ 登录

    fun login(ctx: Context, id: String) {
        val recipe = RecipeRunner.findRecipe(ctx, id)
        if (recipe == null) {
            markRecord(ctx, id, JSONObject().put("status", "error").put("error", "目录中未找到配方: $id"))
            return
        }
        Thread {
            try {
                RecipeRunner.ensureScripts(ctx)
                if (!ContainerManager.isReady(ctx)) {
                    markRecord(ctx, id, JSONObject().put("status", "error")
                        .put("error", "容器未就绪，请先初始化容器"))
                    return@Thread
                }
                EgLog.event(ctx, "app.login", "start", "登录: ${recipe.optString("name", id)}",
                    JSONObject().put("id", id))
                RecipeRunner.writeRecipe(ctx, recipe)
                val bin = RecipeRunner.binDir(ctx).absolutePath
                ShellRunner.run(
                    ctx,
                    "bash ${ShellRunner.shQuote("$bin/login-app.sh")}",
                    10 * 60_000L
                )
                val result = RecipeRunner.readResult(ctx, id)
                val loginResult = JSONObject()
                var ok = false
                if (result != null) {
                    ok = result.optBoolean("ok", false)
                    loginResult.put("qrPath", result.optString("qrPath", ""))
                    loginResult.put("message", result.optString("message", ""))
                    loginResult.put("logTail", result.optString("logTail", ""))
                    loginResult.put("error", result.optString("error", ""))
                }
                markRecord(ctx, id, JSONObject().put("loginResult", loginResult)
                    .put("status", if (ok) "ready" else "error")
                    .put("error", if (ok) "" else loginResult.optString("error", "登录流程失败")))
                EgLog.event(ctx, "app.login", if (ok) "end" else "fail",
                    "登录 $id ${if (ok) "完成" else "失败"}", JSONObject().put("id", id))
            } catch (t: Throwable) {
                EgLog.event(ctx, "app.login", "fail", "$id 登录异常: ${t.message}", null)
            }
        }.start()
    }

    // ------------------------------------------------------------ 运行命令

    /** 终端里运行该应用的命令串（包装器在容器 /usr/local/bin 下）。 */
    fun runCommand(ctx: Context, id: String): String {
        val recipe = RecipeRunner.findRecipe(ctx, id) ?: return ""
        if (recipe.optString("type") == "custom") {
            return recipe.optString("runCmd", "")
        }
        val bins = recipe.optJSONArray("bins") ?: JSONArray()
        if (bins.length() == 0) return ""
        val bin = bins.optString(0)
        val egbox = RecipeRunner.egboxDir(ctx).absolutePath
        val home = RecipeRunner.home(ctx).absolutePath
        val bind = "--bind ${ShellRunner.shQuote("$egbox:/mnt/egbox")} --bind ${ShellRunner.shQuote("$home:/root")}"
        val pd = RecipeRunner.binDir(ctx).absolutePath + "/proot-distro"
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

        val custom = RecipeRunner.customApps(ctx)
        custom.put(entry)
        RecipeRunner.writeJsonAtomic(
            RecipeRunner.customJson(ctx),
            JSONObject().put("apps", custom)
        )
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
        markRecord(ctx, id, JSONObject().put("busy", busy))
    }

    /** 合并写入一条 apps.json 记录（保留已有字段）。 */
    private fun markRecord(ctx: Context, id: String, patch: JSONObject) {
        val root = RecipeRunner.readApps(ctx)
        val apps = root.optJSONObject("apps") ?: JSONObject()
        val rec = apps.optJSONObject(id) ?: JSONObject().put("id", id)
        val it = patch.keys()
        while (it.hasNext()) {
            val k = it.next()
            rec.put(k, patch.opt(k))
        }
        apps.put(id, rec)
        root.put("apps", apps)
        RecipeRunner.writeJsonAtomic(RecipeRunner.appsJson(ctx), root)
    }

    private fun removeRecord(ctx: Context, id: String) {
        val root = RecipeRunner.readApps(ctx)
        val apps = root.optJSONObject("apps") ?: JSONObject()
        apps.remove(id)
        root.put("apps", apps)
        RecipeRunner.writeJsonAtomic(RecipeRunner.appsJson(ctx), root)
    }
}
