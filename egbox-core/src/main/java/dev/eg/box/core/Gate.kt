package dev.eg.box.core

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections

/**
 * root 通道与系统权限探针（从 EGBody 0.9.7 Gate.java 移植，Kotlin 重写）。
 *
 * 只做三件事：探 root、开关 ADB、管 adb_keys；外加应用列表 / usage / 无线调试等只读检测。
 * 没有 root 时全部降级为只读状态，不影响无障碍主路。
 */
object Gate {

    const val PREFS = "egbox"
    private const val K_TOKEN = "bridge.token"
    private const val K_PORT = "adb_port"
    private const val K_ADB_MODE = "adb_mode"
    const val MODE_AUTO = "auto"
    const val MODE_MANUAL = "manual"
    const val DEFAULT_PORT = 5555

    const val CAP_READ = 1
    const val CAP_SHELL = 2
    const val CAP_ROOT = 4
    const val CAP_UI = 8

    const val PERM_APPS = "com.android.permission.GET_INSTALLED_APPS"

    @Volatile private var rootCache: String? = null
    @Volatile private var rootAt: Long = 0

    fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 桥接令牌（32 hex 由 EgboxServer 持久化；这里保留旧入口兼容）。 */
    fun token(c: Context): String {
        val p = prefs(c)
        var t = p.getString(K_TOKEN, "") ?: ""
        if (t.isEmpty()) {
            t = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24)
            p.edit().putString(K_TOKEN, t).apply()
        }
        return t
    }

    fun port(c: Context): Int = prefs(c).getInt(K_PORT, DEFAULT_PORT)

    fun adbMode(c: Context): String = prefs(c).getString(K_ADB_MODE, MODE_AUTO) ?: MODE_AUTO

    fun adbAuto(c: Context): Boolean = MODE_AUTO == adbMode(c)

    // ---------------------------------------------------------------- root

    /** su 是否可用，10 秒内复用，避免反复弹授权框。 */
    fun isRoot(): Boolean {
        val now = System.currentTimeMillis()
        rootCache?.let { if (now - rootAt < 10_000) return "1" == it }
        val r = EgShell.su("id")
        val ok = r.ok() && r.out.contains("uid=0")
        rootCache = if (ok) "1" else "0"
        rootAt = now
        return ok
    }

    fun resetRootCache() {
        rootCache = null
        rootAt = 0
        detailCache = null
        detailAt = 0
    }

    @Volatile private var detailCache: String? = null
    @Volatile private var detailAt: Long = 0
    private val probing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val detailProbing = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 供界面轮询用：永不阻塞调用线程。缓存为空或过期时丢后台线程探一次 su，
     * 本帧先返回上一次的结论（避免每个轮询周期都起 su / 反复弹授权框）。
     */
    fun rootCachedOrProbe(): Boolean {
        val now = System.currentTimeMillis()
        val c = rootCache
        if (c != null && now - rootAt < 10_000) return "1" == c
        if (probing.compareAndSet(false, true)) {
            Thread({
                try { isRoot() } catch (_: Throwable) {} finally { probing.set(false) }
            }, "egbox-root-probe").start()
        }
        return "1" == c
    }

    /** 供界面轮询用的 root 详情：只读缓存，后台刷新，不阻塞。 */
    fun rootDetailCached(ctx: Context): String {
        val now = System.currentTimeMillis()
        detailCache?.let { if (now - detailAt < 30_000) return it }
        val c = rootCache
        if (c == null) return "检测中…"
        if ("1" != c) return "su 不可用（没 root 或没授权）"
        if (detailProbing.compareAndSet(false, true)) {
            Thread({
                try {
                    detailCache = rootDetail(ctx)
                    detailAt = System.currentTimeMillis()
                } catch (_: Throwable) {
                } finally { detailProbing.set(false) }
            }, "egbox-root-detail").start()
        }
        return detailCache ?: "su 可用（uid 0）"
    }

    /** 只看缓存，不触发 su，供界面轮询用。 */
    fun cachedRoot(): Boolean? = rootCache?.let { "1" == it }

    /** 详细探针，供界面和 MCP 展示。 */
    fun rootDetail(c: Context): String {
        if (!isRoot()) return "su 不可用（没 root 或没授权）"
        val r = EgShell.su(
            "echo SE=\$(getenforce 2>/dev/null); " +
                "echo KSU=\$(ksud -V 2>/dev/null | head -1); " +
                "echo KSUDIR=\$([ -d /data/adb/ksu ] && echo 1 || echo 0); " +
                "echo MAGISK=\$([ -d /data/adb/magisk ] && echo 1 || echo 0)"
        )
        val se = pick(r.out, "SE=")
        val ksu = pick(r.out, "KSU=")
        val ksuDir = "1" == pick(r.out, "KSUDIR=")
        val magisk = "1" == pick(r.out, "MAGISK=")
        val mgr = when {
            ksuDir || (!ksu.isNullOrEmpty() && ksu != "-") -> "KernelSU${if (ksu.isNullOrEmpty() || ksu == "-") "" else " $ksu"}"
            magisk -> "Magisk"
            else -> "未识别"
        }
        return "su 可用（uid 0）· $mgr · SELinux ${se.ifEmpty { "—" }}"
    }

    private fun pick(text: String, key: String): String {
        for (line in text.split("\n")) {
            if (line.startsWith(key)) return line.substring(key.length).trim()
        }
        return ""
    }

    /** 有 root 走 su，否则退回普通 shell。 */
    fun exec(c: Context, script: String): EgShell.Result =
        if (isRoot()) EgShell.su(script) else EgShell.sh(script)

    // ---------------------------------------------------------------- adb

    /** 端口是否真的在听：直接连一下，比 ss/iptables 判断可靠。 */
    fun portOpen(port: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 600)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** 固定端口 + 拉起 adbd。只在 root 下有效。 */
    fun adbOpen(c: Context): String {
        if (!isRoot()) return "没有 root，走无线调试"
        val p = port(c)
        val r1 = EgShell.su(
            "settings put global adb_enabled 1; " +
                "setprop persist.adb.tcp.port $p; " +
                "setprop service.adb.tcp.port $p; " +
                "stop adbd; start adbd; echo ok"
        )
        val sb = StringBuilder(if (r1.ok()) "adbd 已启动" else r1.all().trim())
        sleep(1600)
        val up = portOpen(p)
        EgLog.diag(c, "gate", "info", "adb_open port=$p up=$up")
        sb.append("\n端口 ").append(p).append(if (up) " 监听中" else " 未监听（adbd 可能被系统限流，再试一次）")
        return sb.toString()
    }

    fun adbClose(c: Context): String {
        if (!isRoot()) return "没有 root"
        val p = port(c)
        EgShell.su("setprop persist.adb.tcp.port \"\"; setprop service.adb.tcp.port \"\"; stop adbd; start adbd")
        sleep(1200)
        val up = portOpen(p)
        EgLog.diag(c, "gate", "info", "adb_close port=$p up=$up")
        return if (up) "仍在监听，再关一次" else "已关闭"
    }

    /** 只固定 persist 端口，不重启 adbd。 */
    fun portFix(c: Context): String {
        if (!isRoot()) return "没有 root"
        val p = port(c)
        val r = EgShell.su("setprop persist.adb.tcp.port $p; getprop persist.adb.tcp.port")
        EgLog.diag(c, "gate", "info", "port_fix port=$p")
        return if (r.ok()) "已固定 ${r.out.trim()}" else r.all().trim()
    }

    // ---------------------------------------------------------------- keys

    /** 接受完整公钥行或裸 base64 体。 */
    fun addKey(c: Context, raw: String): String {
        if (raw.isNullOrBlank()) return "空"
        val text = raw.trim().replace("\r", "")
        if (text.isEmpty()) return "空"

        val key: String = when {
            text.startsWith("ssh-rsa ") -> text
            text.startsWith("ssh-ed25519 ") || text.startsWith("ecdsa-") -> return "adb 只认 ssh-rsa"
            text.matches(Regex("[A-Za-z0-9+/=]+")) -> "ssh-rsa $text"
            else -> {
                val sp = text.indexOf(' ')
                if (sp > 0) text else "ssh-rsa $text"
            }
        }

        val body = if (key.split(" ").size > 1) key.split(" ")[1] else key
        val safe = key.replace("'", "")

        val script =
            "ADB_KEYS=/data/misc/adb/adb_keys; " +
                "mkdir -p /data/misc/adb; " +
                "touch \$ADB_KEYS; " +
                "cp -f \$ADB_KEYS \${ADB_KEYS}.bak 2>/dev/null; " +
                "grep -qF '${body}' \$ADB_KEYS || echo '${safe}' >> \$ADB_KEYS; " +
                "chown system:shell \$ADB_KEYS; " +
                "chmod 640 \$ADB_KEYS; " +
                "restorecon \$ADB_KEYS 2>/dev/null; " +
                "echo written"

        val r = exec(c, script)
        if (!r.ok()) return "写入失败：${r.all().trim()}"

        exec(c, "stop adbd; start adbd")
        sleep(1200)
        EgLog.diag(c, "gate", "info", "key_add fp=${fingerprint(key)}")
        return "ok ${fingerprint(key)}"
    }

    fun listKeys(c: Context): List<String> {
        val list = ArrayList<String>()
        val r = exec(c, "cat /data/misc/adb/adb_keys 2>/dev/null")
        for (line in r.out.split("\n")) {
            val t = line.trim()
            if (t.isNotEmpty()) list.add(fingerprint(t))
        }
        return list
    }

    fun removeAllKeys(c: Context): String {
        exec(c, "cp -f /data/misc/adb/adb_keys.bak /data/misc/adb/adb_keys 2>/dev/null")
        exec(c, "stop adbd; start adbd")
        EgLog.diag(c, "gate", "info", "key_rollback")
        return "已回滚"
    }

    fun fingerprint(key: String): String {
        val body = if (key.split(" ").size > 1) key.split(" ")[1] else key
        if (body.length <= 16) return body
        return body.substring(0, 8) + "…" + body.substring(body.length - 8)
    }

    // ---------------------------------------------------------------- 能力位

    fun caps(): Int {
        var c = CAP_READ
        if (EgBodyA11y.connected()) c = c or CAP_UI
        if (isRoot()) c = c or CAP_SHELL or CAP_ROOT
        return c
    }

    /** 只用缓存判 root 的能力位，供界面轮询用，不触发 su。 */
    fun capsCached(): Int {
        var c = CAP_READ
        if (EgBodyA11y.connected()) c = c or CAP_UI
        cachedRoot()?.let { if (it) c = c or CAP_SHELL or CAP_ROOT }
        return c
    }

    // ---------------------------------------------------------------- 系统检测

    /** 当前能看到的桌面应用数量，用来判断「应用列表」有没有被 ROM 拦。 */
    @Volatile private var appCountCache: Int = -1
    @Volatile private var appCountAt: Long = 0

    fun appCount(c: Context): Int {
        val now = System.currentTimeMillis()
        appCountCache.let { if (it >= 0 && now - appCountAt < 20_000L) return it }
        val v = try {
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            c.packageManager.queryIntentActivities(main, PackageManager.MATCH_ALL).size
        } catch (_: Throwable) {
            0
        }
        appCountCache = v
        appCountAt = now
        return v
    }

    fun appsPermGranted(c: Context): Boolean {
        return try {
            c.checkSelfPermission(PERM_APPS) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /** 只认系统授权位：能列出应用不代表用户允许过「读取应用列表」。 */
    fun appsListGranted(c: Context): Boolean = appsPermGranted(c)

    fun appsPermExists(c: Context): Boolean {
        return try {
            c.packageManager.getPermissionInfo(PERM_APPS, 0)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 「使用情况访问」是否已允许（读最近应用用）。 */
    fun usageGranted(c: Context): Boolean {
        return try {
            val ops = c.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val mode = ops.checkOpNoThrow(
                android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), c.packageName
            )
            mode == android.app.AppOpsManager.MODE_ALLOWED
        } catch (_: Throwable) {
            false
        }
    }

    /** 开发者选项里的「无线调试」总开关是否打开。 */
    fun wirelessOn(c: Context): Boolean {
        return try {
            Settings.Global.getInt(c.contentResolver, "adb_wifi_enabled", 0) == 1
        } catch (_: Throwable) {
            false
        }
    }

    fun batteryIgnored(c: Context): Boolean {
        return try {
            val pm = c.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.isIgnoringBatteryOptimizations(c.packageName)
        } catch (_: Throwable) {
            false
        }
    }

    fun notifEnabled(c: Context): Boolean {
        return try {
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.areNotificationsEnabled()
        } catch (_: Throwable) {
            false
        }
    }

    fun identity(): String {
        if (isRoot()) return "root"
        if (EgBodyA11y.connected()) return "无障碍"
        return "只读"
    }

    fun basicReady(): Boolean = EgBodyA11y.connected()

    /** 优先组网网段 10.144.144.x，其次第一个非回环 IPv4。 */
    fun lanIp(): String {
        var fallback = ""
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val ip = a.hostAddress ?: continue
                    if (ip.startsWith("10.144.144.")) return ip
                    if (fallback.isEmpty()) fallback = ip
                }
            }
        } catch (_: Throwable) {
        }
        return fallback
    }

    fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    // ---------------------------------------------------------------- 权限页跳转

    /**
     * 直接拉起系统权限页。target：a11y / battery / notification / usage / appinfo /
     * wireless / shizuku / phantom。
     */
    fun openPermissionPage(c: Context, target: String): String {
        val t = target.trim().lowercase()
        // EGK ColorOS power-guide steps (keepalive_step_0/1/2 -> battery / auto-start / recent-lock).
        if (t.startsWith("keepalive_step_")) {
            val step = t.removePrefix("keepalive_step_").toIntOrNull() ?: 0
            return try {
                val ok = io.github.elegantgeek.egk.Egk.openPowerGuideStep(c, step)
                EgLog.event(c, "perm.open", "start", target, null)
                if (ok) "已打开保活引导步骤 $step。" else "该步骤没有系统直达入口，请按页面说明手动设置。"
            } catch (e: Throwable) {
                "拉不起来：${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (t == "root") {
            // Trigger the su prompt on a background thread; users on KernelSU/Magisk will see the dialog.
            Thread {
                try {
                    EgShell.su("id")
                } catch (_: Throwable) {
                }
            }.start()
            return "已触发 root 授权检测；如未弹窗，请在 KernelSU / Magisk 中手动授予 EGBox root 权限。"
        }
        val i: Intent
        val label: String
        when (t) {
            "battery" -> {
                i = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                label = "电池优化"
            }
            "notification" -> {
                i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
                label = "通知设置"
            }
            "dev", "wireless" -> {
                i = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                label = "开发者选项"
            }
            "appinfo", "phantom" -> {
                i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${c.packageName}"))
                label = "应用详情"
            }
            "usage" -> {
                i = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                label = "使用情况访问"
            }
            "shizuku" -> {
                // 无独立 Shizuku 入口时回落应用详情，由用户在列表里找 Shizuku 授权。
                i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:${c.packageName}"))
                label = "应用详情（Shizuku 授权）"
            }
            "apps" -> {
                i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", c.packageName, null))
                val pl = ArrayList<String>()
                pl.add(PERM_APPS)
                i.putStringArrayListExtra("permissionList", pl)
                i.putExtra("isGetPermission", true)
                label = "权限管理（应用列表）"
            }
            "a11y", "accessibility", "ui" -> {
                i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                label = "无障碍"
            }
            else -> {
                i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                label = "无障碍"
            }
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            c.startActivity(i)
            EgLog.event(c, "perm.open", "start", target, null)
            if (t == "a11y" || t == "accessibility" || t == "ui") {
                "已拉起无障碍页。让用户在列表里找到 EGBox 并开启；开完不用重启，我立刻能用。"
            } else {
                "已拉起$label 页。"
            }
        } catch (e: Throwable) {
            "拉不起来：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
