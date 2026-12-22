package dev.eg.box.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * EGBox 前台服务：拉起即启动 MCP + REST 桥（[EgboxServer]）。
 * 通知低优先级常驻；Android 13+ 通知权限由 UI 层 Activity 申请。
 */
class EgboxService : Service() {

    companion object {
        private const val CH = "egbox_bridge"
        private const val NOTIF_ID = 4100

        fun start(ctx: Context) {
            val i = Intent(ctx, EgboxService::class.java)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, EgboxService::class.java))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            foreground()
        } catch (t: Throwable) {
            // 前台服务起不来（通知/权限/ROM 限制）不能崩进程；停掉自己并记诊断。
            EgLog.diag(this, "service", "error", "startForeground 失败: ${t.message ?: t.javaClass.simpleName}")
            stopSelf()
            return START_NOT_STICKY
        }
        EgboxServer.start(this)
        EgLog.event(this, "service.start", "start", "桥服务前台运行", null)
        return START_STICKY
    }

    private fun foreground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CH, "EGBox 桥服务", NotificationManager.IMPORTANCE_LOW)
            ch.description = "EGBox 本地 MCP / REST 桥常驻通知"
            nm.createNotificationChannel(ch)
        }
        val n: Notification = Notification.Builder(this, CH)
            .setContentTitle("EGBox 桥服务运行中")
            .setContentText("本地 MCP / REST 桥已启动")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        EgboxServer.stop(this)
        super.onDestroy()
    }
}
