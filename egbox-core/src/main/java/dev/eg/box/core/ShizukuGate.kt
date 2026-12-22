package dev.eg.box.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import rikka.shizuku.Shizuku

/**
 * Shizuku 授权入口：不做“是否安装管理器”等前置检查，直接调用 Shizuku API 发起申请。
 * 兼容 Shizuku 模块版 / Sui：权限状态直接读取 binder 的 checkSelfPermission。
 */
object ShizukuGate {
    private const val REQUEST_CODE = 41001

    fun isGranted(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission(ctx: Context): String {
        return try {
            val call = Runnable {
                runCatching { Shizuku.requestPermission(REQUEST_CODE) }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) call.run()
            else Handler(Looper.getMainLooper()).post(call)
            EgLog.event(ctx, "perm.open", "start", "shizuku", null)
            "已发起 Shizuku 授权申请，请在弹窗中允许 EGBox。"
        } catch (t: Throwable) {
            "Shizuku 授权申请失败：${t.message ?: t.javaClass.simpleName}"
        }
    }
}
