package dev.eg.box.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * 路径常量、JSON 原子落盘、脚本同步与目录合并（ContainerManager / AppInstaller 共用）。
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

    // ------------------------------------------------------------ 同步锁

    private val appsLock = Any()
    private val scriptsLock = Any()
    private val tmpSeq = AtomicLong(0L)

    // ------------------------------------------------------------ JSON 落盘

    /** 容器内 $egbox 被 bind 到 /mnt/egbox，tmp 目录双向对应 /mnt/egbox/tmp。 */
    fun containerTmpPath(fileName: String): String = "/mnt/egbox/tmp/$fileName"

    /**
     * 读取 JSON 文件。文件不存在返回 fallback 副本。
     * 若文件存在但解析失败，抛出异常而不是返回空壳——防止调用方把空壳覆盖回正式文件导致整库清空。
     */
    fun readJsonStrict(file: File, fallback: JSONObject): JSONObject {
        if (!file.exists()) return JSONObject(fallback.toString())
        val text = file.readText()
        if (text.isBlank()) throw IllegalStateException("JSON 文件为空: ${file.name}")
        return JSONObject(text)
    }

    /** 读取 JSON（只读场景容错：损坏时备份坏文件并返回 fallback 副本）。 */
    fun readJson(file: File, fallback: JSONObject): JSONObject {
        return try {
            readJsonStrict(file, fallback)
        } catch (t: Throwable) {
            if (file.exists()) {
                runCatching {
                    val bak = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis() + ".bak")
                    Files.copy(file.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            JSONObject(fallback.toString())
        }
    }

    /** 读取 apps.json 快照（加锁，保证与写回互斥）。 */
    fun readApps(ctx: Context): JSONObject = synchronized(appsLock) {
        readJson(appsJson(ctx), JSONObject().put("apps", JSONObject()))
    }

    /**
     * 在 apps.json 全局锁内执行「读 → 修改 → 原子写回」。
     * 所有对 apps.json 的写操作必须走此方法，禁止任何锁外 read-modify-write。
     * 若原文件已损坏（非不存在而是解析失败），先保留 .corrupt 备份再交由 block 初始化，绝不静默丢历史记录。
     */
    fun updateApps(ctx: Context, block: (root: JSONObject) -> Unit) {
        synchronized(appsLock) {
            val file = appsJson(ctx)
            val root = readJson(file, JSONObject().put("apps", JSONObject()))
            if (root.optJSONObject("apps") == null) {
                root.put("apps", JSONObject())
            }
            block(root)
            writeJsonAtomic(file, root)
        }
    }

    /** 在 state.json 全局锁内执行「读 → 修改 → 原子写回」。 */
    private val stateLock = Any()
    fun updateState(ctx: Context, block: (root: JSONObject) -> Unit) {
        synchronized(stateLock) {
            val root = readJson(stateJson(ctx), JSONObject())
            block(root)
            writeJsonAtomic(stateJson(ctx), root)
        }
    }

    fun readState(ctx: Context): JSONObject = synchronized(stateLock) {
        readJson(stateJson(ctx), JSONObject())
    }

    /**
     * 真正原子写：同目录独立临时文件 → fsync 落盘 → 原子 rename 覆盖（不预删正式文件）。
     * 保留临时文件仅 owner 可读写权限，避免多线程共享固定 .tmp 文件互相截断或 rename 失败。
     */
    fun writeJsonAtomic(file: File, obj: JSONObject) {
        file.parentFile?.mkdirs()
        val dir = file.parentFile ?: throw IllegalStateException("无父目录: $file")
        val tmp = File(dir, ".${file.name}.tmp-${android.os.Process.myPid()}-${tmpSeq.incrementAndGet()}")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(obj.toString().toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    // ------------------------------------------------------------ 脚本同步

    private fun sha256Hex(bytes: ByteArray): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bytes)
        return d.joinToString("") { "%02x".format(it) }
    }

    /**
     * 把 assets/egbox 同步到 $egboxDir/bin。
     * - 进程内互斥 + 内容 SHA-256 指纹比对：资产未变化时直接跳过（0 写入、0 子进程）；
     * - 需要更新时先写独立临时文件再原子 rename 覆盖（绝不原地截断其它进程正在执行的脚本）；
     * - 权限直接用 Java 文件属性设置，不再为每个文件 spawn 一次 bash。
     */
    fun ensureScripts(ctx: Context) {
        val names = try {
            ctx.assets.list("egbox")?.filter { it.isNotBlank() && !it.startsWith(".") }?.sorted()
        } catch (t: Throwable) {
            null
        } ?: emptyList()
        if (names.isEmpty()) return

        synchronized(scriptsLock) {
            val bin = binDir(ctx)
            bin.mkdirs()
            val stampFile = File(bin, ".assets-sync.stamp")
            val contents = HashMap<String, ByteArray>()
            val digest = MessageDigest.getInstance("SHA-256")
            for (name in names) {
                val bytes = try {
                    ctx.assets.open("egbox/$name").use { it.readBytes() }
                } catch (t: Throwable) {
                    EgLog.diag(ctx, "scripts", "warn", "读取资产失败 $name: ${t.message}")
                    continue
                }
                contents[name] = bytes
                digest.update(name.toByteArray(Charsets.UTF_8))
                digest.update(bytes)
            }
            val fingerprint = digest.digest().joinToString("") { "%02x".format(it) }
            val allPresent = contents.keys.all { File(bin, it).exists() }
            if (allPresent && stampFile.exists() && runCatching { stampFile.readText().trim() == fingerprint }.getOrDefault(false)) {
                return
            }

            val execPaths = ArrayList<String>()
            for ((name, bytes) in contents) {
                val dest = File(bin, name)
                val tmp = File(bin, ".${name}.tmp-${android.os.Process.myPid()}-${tmpSeq.incrementAndGet()}")
                try {
                    tmp.writeBytes(bytes)
                    // rename 后权限随 inode 走，tmp 先赋好权限
                    tmp.setExecutable(true, true)
                    tmp.setReadable(true, true)
                    tmp.setWritable(true, true)
                    try {
                        Files.move(
                            tmp.toPath(), dest.toPath(),
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                        )
                    } catch (_: Throwable) {
                        Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                    execPaths.add(dest.absolutePath)
                } catch (t: Throwable) {
                    EgLog.diag(ctx, "scripts", "warn", "同步脚本失败 $name: ${t.message}")
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
            }
            // 兜底确保权限（纯 Java 调用，不 spawn bash）
            for (p in execPaths) {
                runCatching {
                    val f = File(p)
                    f.setExecutable(true, true)
                    f.setReadable(true, true)
                    f.setWritable(true, true)
                }
            }
            // 原子写文本指纹标记（仅 owner 可读写）
            val stampTmp = File(bin, ".stamp-${tmpSeq.incrementAndGet()}.tmp")
            stampTmp.writeText(fingerprint)
            try {
                Files.move(stampTmp.toPath(), stampFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(stampTmp.toPath(), stampFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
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

    /** 默认配方文件（兼容保留）。 */
    fun writeRecipe(ctx: Context, recipe: JSONObject) {
        val tmp = tmpDir(ctx)
        tmp.mkdirs()
        writeJsonAtomic(File(tmp, "recipe.json"), recipe)
    }

    /** 按应用隔离的配方文件：tmp/recipe-<id>.json（避免不同应用并发互相覆盖输入）。 */
    fun writeRecipeFor(ctx: Context, id: String, recipe: JSONObject): File {
        val tmp = tmpDir(ctx)
        tmp.mkdirs()
        val f = File(tmp, "recipe-$id.json")
        writeJsonAtomic(f, recipe)
        return f
    }

    /** 删除结果文件（运行前清理旧结果，防止把上一次成功误当本次成功）。 */
    fun clearResult(ctx: Context, fileName: String) {
        runCatching { File(tmpDir(ctx), fileName).let { if (it.exists()) it.delete() } }
    }

    /** 读取结果 JSON（默认 $egboxDir/tmp/result-<id>.json）。 */
    fun readResult(ctx: Context, id: String, fileName: String = "result-$id.json"): JSONObject? = try {
        val f = File(tmpDir(ctx), fileName)
        if (!f.exists()) null else JSONObject(f.readText())
    } catch (t: Throwable) { null }
}
