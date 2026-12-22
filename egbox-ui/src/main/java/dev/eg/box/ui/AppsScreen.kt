package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AppsScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val installed = snapshot?.optArr("apps") ?: JSONArray()
    val catalog = snapshot?.optArr("catalog") ?: JSONArray()

    val merged = remember(installed.toString(), catalog.toString()) {
        mergeApps(installed, catalog)
    }

    var showCustom by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = "应用",
                actions = {
                    TextButton(text = "刷新目录", onClick = {
                        runCatching { Egbox.refreshCatalog(ctx) }
                        onRefresh()
                    })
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(text = if (showCustom) "收起自定义" else "+ 自定义 CLI", onClick = { showCustom = !showCustom })
                }
            }

            if (showCustom) {
                item {
                    CustomAppCard(
                        ctx = ctx,
                        onDone = {
                            showCustom = false
                            onRefresh()
                        },
                    )
                }
            }

            items(merged.size) { index ->
                val app = merged[index]
                AppItemCard(
                    app = app,
                    ctx = ctx,
                    onRefresh = onRefresh,
                    onUninstall = {
                        deck?.push(
                            title = "卸载 ${app.name}？",
                            subtitle = "将移除其包装器与已装记录，容器内残留文件需手动清理。",
                            rows = listOf(
                                com.elegantgeek.egui.ext.EgCardRow(
                                    title = app.name,
                                    subtitle = app.version.ifBlank { "未记录版本" },
                                ),
                            ),
                            cancelText = "取消",
                            confirmText = "卸载",
                            onConfirm = {
                                runCatching { Egbox.uninstallApp(ctx, app.id) }
                                onRefresh()
                            },
                        )
                    },
                )
            }

            item {
                Text(
                    "共 ${merged.size} 个配方 · 安装 / 更新 / 登录 / 运行均经 EGBox 门面执行。",
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

private data class AppItem(
    val id: String,
    val name: String,
    val vendor: String,
    val runtime: String,
    val note: String,
    val installed: Boolean,
    val version: String,
    val busy: Boolean,
    val status: String,
    val login: String,
)

private fun mergeApps(installed: JSONArray, catalog: JSONArray): List<AppItem> {
    val map = LinkedHashMap<String, AppItem>()
    for (i in 0 until catalog.length()) {
        catalog.optObj(i)?.let { c ->
            val id = c.optStr("id")
            map[id] = AppItem(
                id = id,
                name = c.optStr("name"),
                vendor = c.optStr("vendor"),
                runtime = c.optStr("runtime"),
                note = c.optStr("note"),
                installed = false,
                version = "",
                busy = false,
                status = "",
                login = c.optStr("login"),
            )
        }
    }
    for (i in 0 until installed.length()) {
        installed.optObj(i)?.let { a ->
            val id = a.optStr("id")
            val base = map[id]
            map[id] = AppItem(
                id = id,
                name = a.optStr("name").ifBlank { base?.name.orEmpty() },
                vendor = a.optStr("vendor").ifBlank { base?.vendor.orEmpty() },
                runtime = a.optStr("runtime").ifBlank { base?.runtime.orEmpty() },
                note = a.optStr("note").ifBlank { base?.note.orEmpty() },
                installed = a.optBool("installed"),
                version = a.optStr("version"),
                busy = a.optBool("busy"),
                status = a.optStr("status"),
                login = a.optStr("login").ifBlank { base?.login.orEmpty() },
            )
        }
    }
    return map.values.toList()
}

@Composable
private fun AppItemCard(
    app: AppItem,
    ctx: Context,
    onRefresh: () -> Unit,
    onUninstall: () -> Unit,
) {
    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MiuixTheme.textStyles.title2)
                    if (app.vendor.isNotBlank()) {
                        Text(
                            app.vendor,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    StatusPill(
                        when {
                            app.busy -> "处理中"
                            app.status == "error" -> "异常"
                            app.installed -> "已装"
                            else -> "未装"
                        },
                        app.installed || app.busy,
                    )
                    if (app.version.isNotBlank()) {
                        Text(
                            app.version,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            if (app.note.isNotBlank()) {
                Text(
                    app.note,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val tag = runtimeLabel(app.runtime)
                if (tag.isNotBlank()) {
                    Text(
                        tag,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    !app.installed -> TextButton(
                        text = "安装",
                        enabled = !app.busy,
                        onClick = {
                            runCatching { Egbox.installApp(ctx, app.id) }
                            onRefresh()
                        },
                        modifier = Modifier.weight(1f),
                    )

                    else -> TextButton(
                        text = "更新",
                        enabled = !app.busy,
                        onClick = {
                            runCatching { Egbox.updateApp(ctx, app.id) }
                            onRefresh()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (app.login.isNotBlank() || app.installed) {
                    TextButton(
                        text = "登录",
                        enabled = app.installed && !app.busy,
                        onClick = {
                            runCatching { Egbox.loginApp(ctx, app.id) }
                            onRefresh()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = "运行",
                    enabled = app.installed && !app.busy,
                    onClick = {
                        val cmd = runCatching { Egbox.runAppCommand(ctx, app.id) }.getOrDefault("")
                        launchTerminal(ctx, cmd.ifBlank { app.id })
                    },
                    modifier = Modifier.weight(1f),
                )
                if (app.installed) {
                    TextButton(
                        text = "卸载",
                        enabled = !app.busy,
                        onClick = onUninstall,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomAppCard(
    ctx: Context,
    onDone: () -> Unit,
) {
    val nameState = rememberTextFieldState("")
    val installState = rememberTextFieldState("")
    val runState = rememberTextFieldState("")
    val loginState = rememberTextFieldState("")
    var error by remember { mutableStateOf("") }

    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("自定义 CLI", style = MiuixTheme.textStyles.title2)
            TextField(state = nameState, label = "名称", useLabelAsPlaceholder = true)
            TextField(state = installState, label = "安装命令", useLabelAsPlaceholder = true)
            TextField(state = runState, label = "运行命令", useLabelAsPlaceholder = true)
            TextField(state = loginState, label = "登录命令（可选）", useLabelAsPlaceholder = true)

            if (error.isNotBlank()) {
                Text(error, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.error)
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(text = "取消", onClick = onDone, modifier = Modifier.weight(1f))
                TextButton(
                    text = "保存",
                    onClick = {
                        val name = nameState.text.trim().toString()
                        val install = installState.text.trim().toString()
                        val run = runState.text.trim().toString()
                        val login = loginState.text.trim().toString()
                        if (name.isBlank() || install.isBlank() || run.isBlank()) {
                            error = "名称、安装命令、运行命令必填"
                            return@TextButton
                        }
                        runCatching {
                            Egbox.addCustomApp(ctx, name, install, run, login)
                        }.onFailure { error = it.message ?: "保存失败" }
                        onDone()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun runtimeLabel(runtime: String): String = when (runtime.lowercase()) {
    "node" -> "Node"
    "qemu-x64", "qemu-x86_64", "qemu" -> "qemu x64"
    "native", "native-arm64", "native-x64" -> "原生"
    "python", "pipx", "pip" -> "Python"
    "script" -> "脚本"
    else -> runtime
}
