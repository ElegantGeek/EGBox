package dev.eg.box.core

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * EGLC 日志门面（契约 §2）。
 *
 * - 进程内单例；日志目录 `$HOME/.egbox/logs`，`HOME = /data/data/eg.box.app/files/home`。
 * - 全部写入/查询都包 try/catch：日志不可用不能拖垮 App。
 * - native 未 open 成功时，下一次写入自动再尝试一次 open。
 * - 红线：不写 token / 密码 / 手机号 / cookie / 授权头等敏感字段；event 与 diag 不混流。
 */
object EgLog {

    private const val APP_ID = "egbox"
    private const val APP_VERSION = "1.0.0-egbox"

    @Volatile private var opened = false
    @Volatile private var openFailed = false
    @Volatile private var dir: String = ""
    @Volatile private var lastError: String = ""

    private val lock = Any()

    /** 日志根目录（$HOME/.egbox/logs）。 */
    fun logsDir(ctx: Context): File {
        val home = File(ctx.filesDir, "home")
        return File(File(home, ".egbox"), "logs")
    }

    /** EGBox 工作目录（$HOME/.egbox）。 */
    fun egboxDir(ctx: Context): File = File(File(ctx.filesDir, "home"), ".egbox")

    /** 打开 native Core（只做一次；失败后允许重试一次）。 */
    fun open(ctx: Context) {
        if (opened) return
        synchronized(lock) {
            if (opened) return
            if (!EgLogNative.loaded) {
                lastError = "native libegbox_log 未加载：${EgLogNative.loadError}"
                return
            }
            try {
                val logs = logsDir(ctx)
                logs.mkdirs()
                File(logs, "exports").mkdirs()
                dir = logs.absolutePath
                val rc = EgLogNative.nOpen(APP_ID, dir, APP_VERSION)
                if (rc == 0) {
                    opened = true
                    openFailed = false
                    lastError = ""
                } else {
                    openFailed = true
                    lastError = safeCall { EgLogNative.nLastError() } ?: "nOpen rc=$rc"
                }
            } catch (t: Throwable) {
                openFailed = true
                lastError = t.message ?: t.javaClass.simpleName
            }
        }
    }

    fun isReady(): Boolean = opened && EgLogNative.loaded

    fun lastError(): String = lastError

    // ------------------------------------------------------------ 写入

    /**
     * 写 event（审计/业务事实）。phase: start / end / fail / none。
     * fields 会按敏感字段白名单裁剪，绝不落 token / 密码 / 手机号 / cookie。
     */
    fun event(ctx: Context, action: String, phase: String, message: String, fields: JSONObject? = null) {
        try {
            open(ctx)
            if (!opened) return
            val p = phase.ifBlank { "none" }
            val f = sanitize(fields).toString()
            val rc = EgLogNative.nEvent(action.ifBlank { "" }, p, message ?: "", f)
            if (rc != 0) lastError = safeCall { EgLogNative.nLastError() } ?: "nEvent rc=$rc"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
        }
    }

    /** 写 diag（开发诊断）。level: trace/debug/info/warn/error/fatal。 */
    fun diag(ctx: Context, tag: String, level: String, message: String, fields: JSONObject? = null) {
        try {
            open(ctx)
            if (!opened) return
            val lv = level.ifBlank { "info" }
            val f = sanitize(fields).toString()
            val rc = EgLogNative.nDiag(tag.ifBlank { "egbox" }, lv, message ?: "", f)
            if (rc != 0) lastError = safeCall { EgLogNative.nLastError() } ?: "nDiag rc=$rc"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
        }
    }

    // ------------------------------------------------------------ 查询 / 读取

    /** 透传 EGLC Query JSON，返回 Page JSON（{items, has_more, next_cursor, count}）。 */
    fun query(ctx: Context, queryJson: String): String {
        return try {
            open(ctx)
            if (!opened) return "{}"
            safeCall { EgLogNative.nQuery(queryJson.ifBlank { "{}" }) } ?: "{}"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            "{}"
        }
    }

    /** 日志规模统计，返回 Stats JSON。 */
    fun stats(ctx: Context): String {
        return try {
            open(ctx)
            if (!opened) return "{}"
            safeCall { EgLogNative.nStats() } ?: "{}"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            "{}"
        }
    }

    /** 现场结论 JSON（fatal / errors / recent_sessions / health …）。 */
    fun triage(ctx: Context): String {
        return try {
            open(ctx)
            if (!opened) return "{}"
            safeCall { EgLogNative.nTriage() } ?: "{}"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            "{}"
        }
    }

    /**
     * 导出 JSONL。outDir 为空时优先 /sdcard/EGBox，不可写则回落 $HOME/.egbox/logs/exports。
     * 返回 nExport 的 JSON：{ok, path, count}。
     */
    fun export(ctx: Context, outDir: String? = null): String {
        return try {
            open(ctx)
            if (!opened) return "{\"ok\":false,\"error\":\"$lastError\"}"
            val target = resolveExportDir(ctx, outDir)
            safeCall { EgLogNative.nExport(APP_ID, target) } ?: "{\"ok\":false,\"error\":\"export failed\"}"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            "{\"ok\":false,\"error\":\"${t.message}\"}"
        }
    }

    /** 删除 beforeNs 之前的记录（0 = 全部），返回删除段数字符串。 */
    fun clear(ctx: Context, beforeNs: Long = 0L): String {
        return try {
            open(ctx)
            if (!opened) return "0"
            safeCall { EgLogNative.nClear(beforeNs) } ?: "0"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            "0"
        }
    }

    /** egbox-log / eglc 版本串；native 不可用时返回 unavailable。 */
    fun version(): String {
        return try {
            if (!EgLogNative.loaded) return "unavailable"
            safeCall { EgLogNative.nVersion() } ?: "unavailable"
        } catch (t: Throwable) {
            "unavailable"
        }
    }

    // ------------------------------------------------------------ 内部

    private fun resolveExportDir(ctx: Context, outDir: String?): String {
        if (!outDir.isNullOrBlank()) return outDir
        val sd = File(android.os.Environment.getExternalStorageDirectory(), "EGBox")
        return try {
            sd.mkdirs()
            if (sd.exists() && sd.canWrite()) sd.absolutePath else File(logsDir(ctx), "exports").absolutePath
        } catch (t: Throwable) {
            File(logsDir(ctx), "exports").absolutePath
        }
    }

    /** 敏感字段裁剪：键名命中敏感词的字段直接丢弃。 */
    private fun sanitize(fields: JSONObject?): JSONObject {
        val out = JSONObject()
        if (fields == null) return out
        val it = fields.keys()
        while (it.hasNext()) {
            val k = it.next()
            val lower = k.lowercase()
            val sensitive = lower.contains("token") || lower.contains("secret") || lower.contains("password")
                || lower.contains("cookie") || lower.contains("authorization") || lower.contains("bearer")
                || lower.contains("phone") || lower.contains("mobile") || lower.contains("idcard")
            if (!sensitive) out.put(k, fields.opt(k))
        }
        return out
    }

    private inline fun <T> safeCall(block: () -> T): T? = try { block() } catch (t: Throwable) {
        lastError = t.message ?: t.javaClass.simpleName
        null
    }
}
