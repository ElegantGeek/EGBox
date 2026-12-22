package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
    val server = snapshot?.optJSONObject("server")
    val perms = snapshot?.optJSONObject("perms")
    val container = snapshot?.optJSONObject("container")
    val apps = snapshot?.optArr("apps")

    val serverRunning = server?.optBool("running") == true
    val a11yOn = perms?.optBool("a11y") == true
    val rootGranted = perms?.optJSONObject("root")?.optBool("granted") == true

    Scaffold(
        topBar = {
            TopAppBar(
                title = "EGBox",
                subtitle = snapshot?.optStr("version").orEmpty(),
                actions = {
                    TextButton(text = "终端", onClick = { launchTerminal(ctx) })
                    TextButton(text = "权限", onClick = onOpenPermissions)
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = innerPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 状态胶囊
            item {
                Card(Modifier.padding(horizontal = 12.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        StatusPill(if (serverRunning) "桥 运行中" else "桥 已停止", serverRunning)
                        StatusPill(if (a11yOn) "无障碍 已开" else "无障碍 未开", a11yOn)
                        StatusPill(if (rootGranted) "root 已有" else "root 无", rootGranted)
                    }
                }
            }

            // 身体 · MCP + REST
            item {
                BridgeCard(
                    server = server,
                    ctx = ctx,
                    onRefresh = onRefresh,
                    onOpenLogs = onOpenLogs,
                    onRotateToken = {
                        deck?.push(
                            title = "更换令牌？",
                            subtitle = "旧令牌将立即失效，已在运行的 AI 连接需要重新填入新令牌。",
                            rows = listOf(
                                EgCardRow(
                                    title = "MCP / REST 令牌",
                                    subtitle = "更换后本机与外部调用方都需更新",
                                ),
                            ),
                            cancelText = "取消",
                            confirmText = "更换",
                            onConfirm = {
                                runCatching { Egbox.rotateToken(ctx) }
                                onRefresh()
                            },
                        )
                    },
                )
            }

            // 容器
            item {
                ContainerCard(
                    container = container,
                    ctx = ctx,
                    onRefresh = onRefresh,
                    onOpenContainer = onOpenContainer,
                )
            }

            // 已装应用
            item {
                AppsSummaryCard(
                    apps = apps,
                    onOpenApps = onOpenApps,
                )
            }

            // 权限摘要
            item {
                PermissionSummaryCard(
                    perms = perms,
                    onClick = onOpenPermissions,
                )
            }

            item {
                Spacer(Modifier.padding(4.dp))
            }
        }
    }
}

@Composable
private fun BridgeCard(
    server: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
    onOpenLogs: () -> Unit,
    onRotateToken: () -> Unit,
) {
    val copy = rememberCopyFeedback().first
    val running = server?.optBool("running") == true
    val token = server?.optStr("token").orEmpty()
    val mcpUrl = server?.optStr("mcpUrl").orEmpty()
    val restUrl = server?.optStr("restUrl").orEmpty()
    val prompt = server?.optStr("prompt").orEmpty().ifBlank {
        runCatching { Egbox.aiPrompt(ctx) }.getOrDefault("")
    }
    val tools = server?.optInt("tools", 0) ?: 0

    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("身体 · MCP + REST", style = MiuixTheme.textStyles.title2)
                StatusPill(if (running) "运行中" else "已停止", running)
            }

            InfoRow("MCP 端口", server?.optInt("mcpPort", 0).let { if (it == 0) "—" else it.toString() })
            InfoRow("REST 端口", server?.optInt("restPort", 0).let { if (it == 0) "—" else it.toString() })
            InfoRow("MCP 端点", mcpUrl.ifBlank { "—" }, mono = true)
            InfoRow("REST 端点", restUrl.ifBlank { "—" }, mono = true)
            InfoRow("令牌", maskToken(token), mono = true, valueColor = MiuixTheme.colorScheme.onSurface)
            if (tools > 0) InfoRow("已注册工具", "$tools 个")

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        runCatching {
                            if (running) Egbox.stopServer(ctx) else Egbox.startServer(ctx)
                        }
                        onRefresh()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (running) "停止桥服务" else "打开桥服务")
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    text = "复制 AI 提示词",
                    onClick = { copy(prompt) },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "复制令牌",
                    onClick = { if (token.isNotBlank()) copy(token) },
                    modifier = Modifier.weight(1f),
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    text = "换令牌",
                    onClick = onRotateToken,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "打开日志",
                    onClick = onOpenLogs,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ContainerCard(
    container: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
    onOpenContainer: () -> Unit,
) {
    val state = container?.optStr("state").orEmpty()
    val ready = state == "ready"
    val rootfs = container?.optBool("rootfs") == true
    val qemu = container?.optBool("qemu") == true
    val node = container?.optBool("node") == true

    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("容器 · Debian", style = MiuixTheme.textStyles.title2)
                StatusPill(containerStateLabel(state), ready)
            }

            InfoRow("rootfs", if (rootfs) "已就位" else "未就位")
            InfoRow("qemu 模拟", if (qemu) "已安装" else "未安装")
            InfoRow("Node 运行时", if (node) "已安装" else "未安装")
            val detail = container?.optStr("detail").orEmpty()
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                )
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!ready) {
                    Button(
                        onClick = {
                            runCatching { Egbox.containerInstall(ctx) }
                            onRefresh()
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("初始化容器") }
                } else {
                    TextButton(
                        text = "进入终端",
                        onClick = {
                            launchTerminal(ctx, runCatching { Egbox.containerEnterCommand() }.getOrDefault(""))
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = "去容器页",
                    onClick = onOpenContainer,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun AppsSummaryCard(
    apps: org.json.JSONArray?,
    onOpenApps: () -> Unit,
) {
    val list = apps ?: org.json.JSONArray()
    val installed = buildList {
        for (i in 0 until list.length()) {
            list.optObj(i)?.let { if (it.optBool("installed")) add(it) }
        }
    }
    Card(
        Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 4.dp),
        onClick = onOpenApps,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("已装应用", style = MiuixTheme.textStyles.title2)
                Text(
                    "${installed.size} 个",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (installed.isEmpty()) {
                Text(
                    "还没有安装任何 CLI，去应用页挑选或添加自定义命令。",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            } else {
                installed.take(3).forEach { app ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(app.optStr("name"), style = MiuixTheme.textStyles.body1)
                        Text(
                            app.optStr("version").ifBlank { "—" },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                if (installed.size > 3) {
                    Text(
                        "其余 ${installed.size - 3} 个见应用页",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
private fun PermissionSummaryCard(
    perms: JSONObject?,
    onClick: () -> Unit,
) {
    val items = listOf(
        "无障碍" to (perms?.optBool("a11y") == true),
        "root" to (perms?.optJSONObject("root")?.optBool("granted") == true),
        "通知" to (perms?.optBool("notif") == true),
        "电池优化" to (perms?.optBool("batteryIgnored") == true),
        "使用情况" to (perms?.optBool("usage") == true),
    )
    Card(
        Modifier.padding(horizontal = 12.dp),
        onClick = onClick,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("权限摘要", style = MiuixTheme.textStyles.title2)
                Text(
                    "去管理",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                items.forEach { (label, ok) ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        StatusPill(label, ok)
                    }
                }
            }
        }
    }
}

internal fun containerStateLabel(state: String): String = when (state) {
    "none" -> "未初始化"
    "installing" -> "安装中"
    "ready" -> "就绪"
    "error" -> "异常"
    else -> "未知"
}

private fun maskToken(token: String): String {
    if (token.isBlank()) return "—"
    if (token.length <= 8) return "••••"
    return token.take(4) + "••••" + token.takeLast(4)
}
