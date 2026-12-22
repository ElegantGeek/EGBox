package dev.eg.box.ui

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PermissionsScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onBack: () -> Unit,
) {
    val perms = snapshot?.optJSONObject("perms")
    val root = perms?.optJSONObject("root")

    val notifGranted = ctx.checkSelfPermission("android.permission.POST_NOTIFICATIONS") ==
        PackageManager.PERMISSION_GRANTED

    Scaffold(
        topBar = {
            TopAppBar(
                title = "权限中心",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Text("‹", style = MiuixTheme.textStyles.title2)
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = innerPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PermissionCard(
                    title = "无障碍",
                    status = if (perms?.optBool("a11y") == true) "已开启" else "未开启",
                    active = perms?.optBool("a11y") == true,
                    detail = "EGBox 肉身操作依赖无障碍服务，列表中选择 EGBox 并允许。",
                    actionLabel = "去开启",
                    onClick = { openPermission(ctx, "a11y") },
                )
            }
            item {
                PermissionCard(
                    title = "root",
                    status = if (root?.optBool("granted") == true) "已授权" else "未授权",
                    active = root?.optBool("granted") == true,
                    detail = root?.optStr("detail").orEmpty().ifBlank { "部分系统级操作需要 root 授权。" },
                    actionLabel = "申请 / 检测",
                    onClick = { openPermission(ctx, "root") },
                )
            }
            item {
                PermissionCard(
                    title = "Shizuku",
                    status = if (perms?.optBool("shizuku") == true) "可用" else "未运行",
                    active = perms?.optBool("shizuku") == true,
                    detail = "未运行时可通过无线调试启动 Shizuku 服务。",
                    actionLabel = "去无线调试",
                    onClick = { openPermission(ctx, "wireless") },
                )
            }
            item {
                PermissionCard(
                    title = "通知权限",
                    status = if (notifGranted) "已允许" else "未允许",
                    active = notifGranted,
                    detail = "前台保活与服务状态通知需要通知权限。",
                    actionLabel = "去授权",
                    onClick = {
                        val activity = ctx as? Activity
                        if (activity != null) {
                            activity.requestPermissions(
                                arrayOf("android.permission.POST_NOTIFICATIONS"),
                                1001,
                            )
                        } else {
                            openPermission(ctx, "notification")
                        }
                    },
                )
            }
            item {
                PermissionCard(
                    title = "电池优化",
                    status = if (perms?.optBool("batteryIgnored") == true) "已忽略优化" else "受电池优化限制",
                    active = perms?.optBool("batteryIgnored") == true,
                    detail = "加入电池优化白名单可提高后台保活稳定性。",
                    actionLabel = "去设置",
                    onClick = { openPermission(ctx, "battery") },
                )
            }
            item {
                PermissionCard(
                    title = "使用情况访问",
                    status = if (perms?.optBool("usage") == true) "已允许" else "未允许",
                    active = perms?.optBool("usage") == true,
                    detail = "读取最近使用应用与使用统计所需。",
                    actionLabel = "去设置",
                    onClick = { openPermission(ctx, "usage") },
                )
            }
            item {
                PermissionCard(
                    title = "应用列表权限",
                    status = if (perms?.optBool("installedApps") == true) "已允许" else "未允许",
                    active = perms?.optBool("installedApps") == true,
                    detail = "查询已安装应用列表所需的运行时权限。",
                    actionLabel = "去设置",
                    onClick = { openPermission(ctx, "appinfo") },
                )
            }
            item {
                PermissionCard(
                    title = "Phantom 进程限制",
                    status = if (root?.optBool("granted") == true) "可一键关闭" else "需 root 或手动引导",
                    active = false,
                    detail = "Android 12+ 会限制后台幻影进程，有 root 时可关闭监控。",
                    actionLabel = "查看引导",
                    onClick = { openPermission(ctx, "phantom") },
                )
            }
        }
    }
}

@Composable
private fun PermissionCard(
    title: String,
    status: String,
    active: Boolean,
    detail: String,
    actionLabel: String,
    onClick: () -> Unit,
) {
    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MiuixTheme.textStyles.title2)
                StatusPill(status, active)
            }
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(text = actionLabel, onClick = onClick)
            }
        }
    }
}
