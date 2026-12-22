package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SettingsScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val keepAlive = snapshot?.optJSONObject("keepAlive")
    val server = snapshot?.optJSONObject("server")
    val logs = snapshot?.optJSONObject("logs")
    val copy = rememberCopyFeedback().first

    val aliveEnabled = keepAlive?.optBool("enabled") == true
    val aliveRunning = keepAlive?.optBool("running") == true
    val serverRunning = server?.optBool("running") == true

    Scaffold(topBar = { TopAppBar(title = "设置") }) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = innerPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(Modifier.padding(horizontal = 12.dp)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("后台保活", style = MiuixTheme.textStyles.title2)
                                Text(
                                    if (aliveRunning) "EGK 前台服务运行中" else "EGK 前台服务未运行",
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Switch(
                                checked = aliveEnabled,
                                onCheckedChange = { checked ->
                                    runCatching { Egbox.setKeepAlive(ctx, checked) }
                                    onRefresh()
                                },
                            )
                        }
                        Text(
                            "开启后 EGK 以前台服务方式保活，配合下面三步 ColorOS 引导可降低被系统杀掉的概率。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = "允许后台运行",
                                onClick = { openPermission(ctx, "keepalive_step_0") },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "允许自启动",
                                onClick = { openPermission(ctx, "keepalive_step_1") },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "最近任务加锁",
                                onClick = { openPermission(ctx, "keepalive_step_2") },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                Card(Modifier.padding(horizontal = 12.dp)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("桥服务", style = MiuixTheme.textStyles.title2)
                        InfoRow("运行状态", if (serverRunning) "运行中" else "已停止")
                        InfoRow("MCP 端口", server?.optInt("mcpPort", 0).let { if (it == 0) "—" else it.toString() })
                        InfoRow("REST 端口", server?.optInt("restPort", 0).let { if (it == 0) "—" else it.toString() })
                        InfoRow("MCP 端点", server?.optStr("mcpUrl").orEmpty(), mono = true)
                        InfoRow("REST 端点", server?.optStr("restUrl").orEmpty(), mono = true)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = if (serverRunning) "停止桥服务" else "打开桥服务",
                                onClick = {
                                    runCatching {
                                        if (serverRunning) Egbox.stopServer(ctx) else Egbox.startServer(ctx)
                                    }
                                    onRefresh()
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "复制 MCP 端点",
                                onClick = { copy(server?.optStr("mcpUrl").orEmpty()) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                Card(Modifier.padding(horizontal = 12.dp)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("日志", style = MiuixTheme.textStyles.title2)
                        InfoRow("日志级别", logs?.optStr("level").orEmpty().ifBlank { "info" })
                        InfoRow("日志目录", logs?.optStr("dir").orEmpty(), mono = true)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = "导出日志",
                                onClick = {
                                    deck?.push(
                                        title = "导出日志",
                                        subtitle = "导出为 JSONL 文件到导出目录。",
                                        rows = listOf(EgCardRow(title = "EGBox 日志")),
                                        confirmText = "导出",
                                        onConfirm = {
                                            runCatching { Egbox.logExport(ctx) }
                                            onRefresh()
                                        },
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "清空日志",
                                onClick = {
                                    deck?.push(
                                        title = "清空日志？",
                                        subtitle = "将删除本机全部 EGLC 分段记录，不可恢复。",
                                        cancelText = "取消",
                                        confirmText = "清空",
                                        onConfirm = {
                                            runCatching { Egbox.logClear(ctx) }
                                            onRefresh()
                                        },
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                AboutCard(snapshot = snapshot, onRefresh = onRefresh)
            }
        }
    }
}

@Composable
private fun AboutCard(snapshot: JSONObject?, onRefresh: () -> Unit) {
    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("关于", style = MiuixTheme.textStyles.title2)
            InfoRow("版本", snapshot?.optStr("version").orEmpty().ifBlank { "1.0.0-egbox" })
            InfoRow("上游", "基于 termux-app v0.118.x（commit e61a5be）修改")
            InfoRow("许可", "GPLv3")
            Text(
                "本项目在上游 Termux 基础上修改而来，遵循 GPLv3 许可，修改部分随源码一并提供。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                overflow = TextOverflow.Ellipsis,
                maxLines = 3,
            )
            InfoRow("源码", "github.com/ElegantGeek/EGBox", mono = true)
            InfoRow("EGUI", "0.6.1")
            InfoRow("Miuix", "0.9.5")
            InfoRow("EGM", "0.1.0")
            InfoRow("EGK", "3.1.2")
            InfoRow("EGLC", "0.16.0")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(text = "重新加载", onClick = onRefresh)
            }
        }
    }
}
