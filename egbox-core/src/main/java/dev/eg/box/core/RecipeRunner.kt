package dev.eg.box.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 路径常量、JSON 原子落盘、脚本解压与目录合并（ContainerManager / AppInstaller 共用）。
 *
 * 路径约定（契约 §1）：
 *   filesDir/<home|usr>；egboxDir=$home/.egbox；bin=$egboxDir/bin；
 *   state.json / apps.json / catalog-cache.json / custom.json 均在 $egboxDir。
 */
object RecipeRunner {

    fun home(ctx: Context): File = File(ctx.filesDir, "home")
    fun prefix(ctx: Context): File = File(ctx.filesDir, "usr")
    fun egboxDir(ctx: Context): File = File(home(ctx), ".egbox")
    fun binDir(ctx: Context): File = File(egboxDir(ctx), "bin")
    fun logsDir(ctx: Context): File = File(egboxDir(ctx), "logs")
    fun tmpDir(ctx: Context): File = File(egboxDir(ctx), "tmp")
    fun stateJson(ctx: Context): File = File(egboxDir(ctx), "state.json")
    fun appsJson(ctx: Context): File = File(egboxDir(ctx), "apps.json")
    fun catalogCache(ctx: Context): File = File(egboxDir(ctx), "catalog-cache.json")
    fun customJson(ctx: Context): File = File(egboxDir(ctx), "custom.json")

    // ------------------------------------------------------------ JSON 落盘

    fun readJson(file: File, fallback: JSONObject): JSONObject = try {
        if (!file.exists()) JSONObject(fallback.toString())
        else JSONObject(file.readText())
    } catch (t: Throwable) {
        JSONObject(fallback.toString())
    }

    fun readApps(ctx: Context): JSONObject = readJson(appsJson(ctx), JSONObject().put("apps", JSONObject()))

    /** 原子写：tmp + rename，0600。 */
    fun writeJsonAtomic(file: File, obj: JSONObject) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(obj.toString())
        if (file.exists()) file.delete()
        tmp.renameTo(file)
        try {
            @Suppress("DEPRECATION")
            file.setReadable(true, false)
            @Suppress("DEPRECATION")
            file.setWritable(true, false)
        } catch (t: Throwable) { /* 内部存储权限忽略 */ }
    }

    // ------------------------------------------------------------ 脚本解压

    /** 把 assets/egbox 目录下的脚本解压到 $egboxDir/bin（每次覆盖，chmod 700）。 */
    fun ensureScripts(ctx: Context) {
        val bin = binDir(ctx)
        bin.mkdirs()
        val names = try { ctx.assets.list("egbox") ?: emptyArray() } catch (t: Throwable) { emptyArray() }
        for (name in names) {
            val dest = File(bin, name)
            try {
                ctx.assets.open("egbox/$name").use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                ShellRunner.run(ctx, "chmod 700 ${ShellRunner.shQuote(dest.absolutePath)}", 10_000L)
            } catch (t: Throwable) {
                EgLog.diag(ctx, "scripts", "warn", "解压脚本失败 $name: ${t.message}")
            }
        }
    }

    // ------------------------------------------------------------ 目录合并

    /** 内置 catalog（assets/catalog.json）。 */
    fun builtinCatalog(ctx: Context): JSONArray = try {
        ctx.assets.open("catalog.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONArray("apps")
        }
    } catch (t: Throwable) {
        EgLog.diag(ctx, "catalog", "error", "读取内置 catalog 失败: ${t.message}")
        JSONArray()
    }

    /** 自定义配方（custom.json，{"apps":[...]}）。 */
    fun customApps(ctx: Context): JSONArray {
        val f = customJson(ctx)
        if (!f.exists()) return JSONArray()
        return try {
            JSONObject(f.readText()).getJSONArray("apps")
        } catch (t: Throwable) { JSONArray() }
    }

    /**
     * 合并目录：内置优先；自定义按 id 覆盖内置同名项，其余追加。
     * 返回的 JSONArray 每项带 `builtin` 布尔标记。
     */
    fun mergedCatalog(ctx: Context): JSONArray {
        val out = JSONArray()
        val seen = HashMap<String, Int>()
        val builtin = builtinCatalog(ctx)
        for (i in 0 until builtin.length()) {
            val item = builtin.getJSONObject(i)
            item.put("builtin", true)
            seen[item.optString("id")] = i
            out.put(item)
        }
        val custom = customApps(ctx)
        for (i in 0 until custom.length()) {
            val item = custom.getJSONObject(i)
            item.put("builtin", false)
            val id = item.optString("id")
            val idx = seen[id]
            if (idx != null) out.put(idx, item) else {
                seen[id] = out.length()
                out.put(item)
            }
        }
        return out
    }

    /** 按 id 查配方（合并目录内）。 */
    fun findRecipe(ctx: Context, id: String): JSONObject? {
        val arr = mergedCatalog(ctx)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("id") == id) return item
        }
        return null
    }

    /** 把 recipe 写到 $egboxDir/tmp/recipe.json（容器内 /mnt/egbox/tmp/recipe.json）。 */
    fun writeRecipe(ctx: Context, recipe: JSONObject) {
        val tmp = tmpDir(ctx)
        tmp.mkdirs()
        writeJsonAtomic(File(tmp, "recipe.json"), recipe)
    }

    /** 读取结果 JSON：$egboxDir/tmp/result-<id>.json。 */
    fun readResult(ctx: Context, id: String): JSONObject? = try {
        val f = File(tmpDir(ctx), "result-$id.json")
        if (!f.exists()) null else JSONObject(f.readText())
    } catch (t: Throwable) { null }
}
