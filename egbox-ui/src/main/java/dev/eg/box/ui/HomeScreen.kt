package dev.eg.box.ui

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首页（概览）：按 demo 的分组设置页结构 —— SmallTitle + surfaceContainer 分组卡片。
 * 背景里的容器初始化步骤会同时以真实进度条显示在首页卡片上。
 */
@Composable
internal fun HomeScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
    onOpenApps: () -> Unit,
    onOpenContainer: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenPermissions: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val copier = rememberCopier(ctx)

    val version = snapshot?.optStr("version").orEmpty().ifBlank { "1.0.0-egbox" }
    val server = snapshot?.optJSONObject("server")
    val perms = snapshot?.optJSONObject("perms")
    val root = perms?.optJSONObject("root")
    val keepAlive = snapshot?.optJSONObject("keepAlive")
    val logs = snapshot?.optJSONObject("logs")
    val device = snapshot?.optJSONObject("device")
    val apps = snapshot?.optArr("apps") ?: JSONArray()
    val container = snapshot?.optJSONObject("container")
    val progress = parseContainerProgress(container)

    val serverRunning = server?.optBool("running") == true
    val serverStarting = server?.optBool("starting") == true
    val mcpPort = server?.optInt("mcpPort", 0) ?: 0
    val tools = server?.optInt("tools", 0) ?: 0
    val token = server?.optStr("token").orEmpty()
    val mcpUrl = server?.optStr("mcpUrl").orEmpty()
    val prompt = server?.optStr("prompt").orEmpty().ifBlank {
        runCatching { Egbox.aiPrompt(ctx) }.getOrDefault("")
    }
    val keepAliveEnabled = keepAlive?.optBool("enabled") == true
    val keepAliveRunning = keepAlive?.optBool("running") == true

    val installedApps = buildList {
        for (i in 0 until apps.length()) {
            apps.optObj(i)?.let { if (it.optBool("installed")) add(it) }
        }
    }
    val permChecks = listOf(
        perms?.optBool("a11y") == true,
        root?.optBool("granted") == true,
        perms?.optBool("shizuku") == true,
        perms?.optBool("notif") == true,
        perms?.optBool("batteryIgnored") == true,
        perms?.optBool("usage") == true,
        perms?.optBool("installedApps") == true,
    )
    val permReady = permChecks.count { it }
    val logRecords = logs?.optLong("records", 0L) ?: 0L

    EgPage(
        title = "EGBox",
        subtitle = version,
        actions = {
            TopBarTextAction(text = "终端", onClick = { launchTerminal(ctx) })
        },
    ) {
        item { EgGroupTitle("运行状态") }
        item {
            EgCardGroup {
                PrefSwitch(
                    title = "桥服务 · MCP + REST",
                    summary = when {
                        serverStarting -> "正在启动…"
                        serverRunning -> buildString {
                            append("运行中")
                            if (tools > 0) append(" · $tools 个工具")
                            if (mcpPort > 0) append(" · MCP $mcpPort")
                        }

                        else -> "已停止 · 打开后 AI 客户端才能调用"
                    },
                    checked = serverRunning,
                    enabled = !serverStarting,
                    onCheckedChange = { on ->
                        runCatching { if (on) Egbox.startServer(ctx) else Egbox.stopServer(ctx) }
                        onRefresh()
                    },
                )
                PrefSwitch(
                    title = "后台保活",
                    summary = if (keepAliveRunning) "EGK 前台服务运行中" else "EGK 前台服务未运行",
                    checked = keepAliveEnabled,
                    onCheckedChange = { on ->
                        runCatching { Egbox.setKeepAlive(ctx, on) }
                        onRefresh()
                    },
                )
                PrefArrow(
                    title = "无障碍服务",
                    summary = "界面自动化与点击操作依赖无障碍",
                    value = if (perms?.optBool("a11y") == true) "已开启" else "未开启",
                    onClick = onOpenPermissions,
                )
            }
        }

        item { EgGroupTitle("容器 · Debian") }
        item {
            EgCardGroup {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Debian 容器", style = MiuixTheme.textStyles.title2)
                            Text(
                                text = progress.briefText,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        StatusPill(containerStateLabel(progress.state), progress.isReady)
                    }

                    if (!progress.isNone) {
                        Spacer(Modifier.height(14.dp))
                        val fraction = progress.fraction
                        val animated by animateFloatAsState(
                            targetValue = fraction ?: 0f,
                            label = "homeContainerProgress",
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    progress.isInstalling -> "初始化中 · 步骤 ${progress.stepIndexText}"
                                    progress.isReady -> "运行时已就绪"
                                    else -> "初始化失败 · 步骤 ${progress.stepIndexText}"
                                },
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Text(
                                text = progress.percentText,
                                style = MiuixTheme.textStyles.headline1,
                                color = if (progress.isInstalling || progress.isReady) {
                                    MiuixTheme.colorScheme.primary
                                } else {
                                    MiuixTheme.colorScheme.onSurface
                                },
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { animated },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = null,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (progress.isInstalling && progress.currentTitle.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "当前步骤：${progress.currentTitle}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
                PrefArrow(
                    title = when {
                        progress.isNone -> "初始化容器"
                        progress.isInstalling -> "查看初始化进度"
                        progress.hasError -> "查看失败原因"
                        else -> "管理容器"
                    },
                    summary = when {
                        progress.isNone -> "下载 Debian rootfs 并安装通用运行时"
                        progress.isInstalling -> "步骤清单 · 安装日志 · 实时百分比"
                        progress.hasError -> "查看失败步骤、失败原因与重试入口"
                        else -> "分步状态 · 运行时 · 进入终端 / 重建 / 删除"
                    },
                    onClick = onOpenContainer,
                )
            }
        }

        item { EgGroupTitle("运行时与应用") }
        item {
            EgCardGroup {
                PrefArrow(
                    title = "已装应用",
                    summary = if (installedApps.isEmpty()) {
                        "尚未安装任何 CLI，前往应用页挑选或添加自定义命令"
                    } else {
                        installedApps.take(3).joinToString(" · ") { app ->
                            app.optStr("name").ifBlank { app.optStr("id") }
                        }
                    },
                    value = "${installedApps.size} 个",
                    onClick = onOpenApps,
                )
                PrefArrow(
                    title = "权限管理",
                    summary = "无障碍 / root / Shizuku / 通知 / 电池优化 / 使用情况 / 应用列表 / Phantom",
                    value = "就绪 $permReady / ${permChecks.size}",
                    onClick = onOpenPermissions,
                )
                PrefArrow(
                    title = "运行日志",
                    summary = "EGLC 结构化日志 · 统计 · 现场结论",
                    value = "$logRecords 条",
                    onClick = onOpenLogs,
                )
            }
        }

        item { EgGroupTitle("快捷操作") }
        item {
            EgCardGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { copier(prompt) },
                            enabled = prompt.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("复制 AI 提示词")
                        }
                        TextButton(
                            text = "复制令牌",
                            enabled = token.isNotBlank(),
                            onClick = { copier(token) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(
                            text = "换令牌",
                            onClick = {
                                deck?.push(
                                    title = "轮换访问令牌？",
                                    subtitle = "生成新令牌后旧令牌与旧 AI 提示词立即失效，需要重新复制给 AI 客户端。",
                                    rows = listOf(
                                        EgCardRow(
                                            title = "MCP + REST 令牌",
                                            subtitle = maskToken(token),
                                        ),
                                    ),
                                    cancelText = "取消",
                                    confirmText = "换令牌",
                                    onConfirm = {
                                        runCatching { Egbox.rotateToken(ctx) }
                                        onRefresh()
                                    },
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "打开终端",
                            onClick = { launchTerminal(ctx) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        item {
            Text(
                text = buildString {
                    append("EGBox $version")
                    val model = device?.optStr("model").orEmpty()
                    if (model.isNotBlank()) append(" · $model")
                    val android = device?.optStr("android").orEmpty()
                    if (android.isNotBlank()) append(" · Android $android")
                    val sdk = device?.optInt("sdk", 0) ?: 0
                    if (sdk > 0) append(" (API $sdk)")
                    if (mcpUrl.isNotBlank()) append("\nMCP $mcpUrl")
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 4.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

internal fun containerStateLabel(state: String): String = when (state) {
    "none", "" -> "未初始化"
    "installing" -> "安装中"
    "ready" -> "就绪"
    "error" -> "异常"
    else -> state
}

internal fun maskToken(token: String): String {
    if (token.isBlank()) return "—"
    if (token.length <= 8) return "••••"
    return token.take(4) + "••••" + token.takeLast(4)
}