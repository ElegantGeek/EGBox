package dev.eg.box.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 权限中心：每项权限一行「标题 + 说明 + Miuix 开关」，开关反映真实授权状态，
 * 点按开关或整行跳转到对应系统页面；返回后由 1500ms 快照轮询自动刷新。
 */
@Composable
internal fun PermissionsScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onBack: () -> Unit,
) {
    val perms = snapshot?.optJSONObject("perms")
    val root = perms?.optJSONObject("root")

    val notifGranted = runCatching {
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    val a11y = perms?.optBool("a11y") == true
    val rootOk = root?.optBool("granted") == true
    val shizuku = perms?.optBool("shizuku") == true
    val notif = notifGranted || perms?.optBool("notif") == true
    val battery = perms?.optBool("batteryIgnored") == true
    val usage = perms?.optBool("usage") == true
    val installedApps = perms?.optBool("installedApps") == true

    fun requestNotification() {
        val activity = ctx as? Activity
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && activity != null) {
            runCatching {
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        } else {
            openPermission(ctx, "notification")
        }
    }

    EgPage(
        title = "权限中心",
        subtitle = "系统权限与保活引导",
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = EgIcons.arrowBack,
                    contentDescription = "返回",
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            }
        },
    ) {
        item { EgGroupTitle("核心权限") }
        item {
            EgCardGroup {
                PermissionSwitchRow(
                    title = "无障碍",
                    summary = "界面自动化与点击操作依赖无障碍；在列表中选择并允许 EGBox。",
                    checked = a11y,
                    onClick = { openPermission(ctx, "a11y") },
                )
                PermissionSwitchRow(
                    title = "root",
                    summary = root?.optStr("detail").orEmpty().ifBlank { "部分系统级操作需要 root 授权。" },
                    checked = rootOk,
                    onClick = { openPermission(ctx, "root") },
                )
                PermissionSwitchRow(
                    title = "Shizuku",
                    summary = "直接向 Shizuku（支持模块版）发起授权申请。",
                    checked = shizuku,
                    onClick = { openPermission(ctx, "shizuku") },
                )
                PermissionSwitchRow(
                    title = "通知权限",
                    summary = "前台保活与服务状态通知需要通知权限。",
                    checked = notif,
                    onClick = { requestNotification() },
                )
                PermissionSwitchRow(
                    title = "电池优化",
                    summary = "加入电池优化白名单可提高后台保活稳定性。",
                    checked = battery,
                    onClick = { openPermission(ctx, "battery") },
                )
                PermissionSwitchRow(
                    title = "使用情况访问",
                    summary = "读取最近使用应用与使用统计所需。",
                    checked = usage,
                    onClick = { openPermission(ctx, "usage") },
                )
                PermissionSwitchRow(
                    title = "应用列表权限",
                    summary = "查询已安装应用列表所需的运行时权限。",
                    checked = installedApps,
                    onClick = { openPermission(ctx, "appinfo") },
                )
                PrefArrow(
                    title = "Phantom 进程限制",
                    summary = "Android 12+ 会限制后台幻影进程，有 root 时可一键关闭监控。",
                    value = if (rootOk) "可一键关闭" else "需手动引导",
                    onClick = { openPermission(ctx, "phantom") },
                )
            }
        }

        item { EgGroupTitle("ColorOS 保活三步") }
        item {
            EgCardGroup {
                PrefArrow(
                    title = "① 允许后台运行",
                    summary = "应用管理 → 权限管理 → 后台运行：允许",
                    onClick = { openPermission(ctx, "keepalive_step_0") },
                )
                PrefArrow(
                    title = "② 允许自启动",
                    summary = "应用管理 → 自启动管理：开启 EGBox",
                    onClick = { openPermission(ctx, "keepalive_step_1") },
                )
                PrefArrow(
                    title = "③ 最近任务加锁",
                    summary = "最近任务卡片下滑加锁，防止被系统清理",
                    onClick = { openPermission(ctx, "keepalive_step_2") },
                )
            }
        }

        item {
            Text(
                text = "开关显示的是当前检测到的授权状态；点按开关或整行都会跳到对应系统页面完成授权，返回 EGBox 后状态自动刷新。",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun PermissionSwitchRow(
    title: String,
    summary: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    BasicComponent(
        title = title,
        summary = summary,
        onClick = onClick,
        role = Role.Switch,
        endActions = {
            Switch(
                checked = checked,
                onCheckedChange = { onClick() },
            )
        },
    )
}