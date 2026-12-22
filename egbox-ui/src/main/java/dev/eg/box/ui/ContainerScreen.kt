package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
internal fun ContainerScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val container = snapshot?.optJSONObject("container")
    val state = container?.optStr("state").orEmpty()
    val ready = state == "ready"
    val tail = container?.optStr("logTail").orEmpty()

    Scaffold(
        topBar = { TopAppBar(title = "容器") },
    ) { innerPadding ->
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
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Debian 容器", style = MiuixTheme.textStyles.title2)
                            StatusPill(containerStateLabel(state), ready)
                        }

                        InfoRow("状态", containerStateLabel(state))
                        InfoRow("rootfs", if (container?.optBool("rootfs") == true) "已就位" else "未就位")
                        InfoRow("qemu 模拟", if (container?.optBool("qemu") == true) "已安装" else "未安装")
                        InfoRow("Node 运行时", if (container?.optBool("node") == true) "已安装" else "未安装")
                        val detail = container?.optStr("detail").orEmpty()
                        if (detail.isNotBlank()) {
                            Text(
                                detail,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 3,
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
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("安装日志尾部", style = MiuixTheme.textStyles.title2)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 96.dp, max = 220.dp)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            MonoText(if (tail.isBlank()) "暂无日志，初始化后会在此显示尾部输出。" else tail)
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
                        Text(
                            "初始化会下载 Debian rootfs（约几百 MB），需要网络与足够存储空间，期间状态为安装中。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!ready) {
                                Button(
                                    onClick = {
                                        runCatching { Egbox.containerInstall(ctx) }
                                        onRefresh()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text("一键初始化") }
                            } else {
                                TextButton(
                                    text = "进入终端",
                                    onClick = {
                                        launchTerminal(
                                            ctx,
                                            runCatching { Egbox.containerEnterCommand() }.getOrDefault(""),
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = "重建容器",
                                enabled = ready,
                                onClick = {
                                    deck?.push(
                                        title = "重建容器？",
                                        subtitle = "将删除现有 rootfs 并重新下载安装，过程不可中断。",
                                        rows = listOf(EgCardRow(title = "Debian", subtitle = "重建后需重新初始化运行时")),
                                        cancelText = "取消",
                                        confirmText = "重建",
                                        onConfirm = {
                                            runCatching { Egbox.containerRebuild(ctx) }
                                            onRefresh()
                                        },
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "删除容器",
                                enabled = ready,
                                onClick = {
                                    deck?.push(
                                        title = "删除容器？",
                                        subtitle = "rootfs 与容器内数据将被清除，此操作不可恢复。",
                                        rows = listOf(EgCardRow(title = "Debian", subtitle = "删除后回到未初始化状态")),
                                        cancelText = "取消",
                                        confirmText = "删除",
                                        onConfirm = {
                                            runCatching { Egbox.containerDelete(ctx) }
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
        }
    }
}
