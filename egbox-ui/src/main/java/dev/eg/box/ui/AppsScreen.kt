package dev.eg.box.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 应用页：每个配方一张分组卡片（BasicComponent 标题行 + 说明 + 操作按钮行），
 * 结构与 demo 分组设置页同构；全部操作经 Egbox 门面。
 */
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
    val installedCount = merged.count { it.installed }

    var showCustom by remember { mutableStateOf(false) }
    var loginAppId by remember { mutableStateOf<String?>(null) }
    var loginAppName by remember { mutableStateOf("") }
    var loginBaseline by remember { mutableStateOf("") }
    var ptySession by remember { mutableStateOf<PtySheetRequest?>(null) }
    var showBrowser by remember { mutableStateOf(false) }
    var browserOpenUrl by remember { mutableStateOf<String?>(null) }
    val browser = snapshot?.optJSONObject("browser")
    val containerReady = Egbox.isContainerReady(ctx)

    // 进入应用页刷新一次容器内浏览器真实状态；任务进行中（busy）时核心会忽略覆盖，不会打断安装/启动。
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { Egbox.browserRefresh(ctx) } }
    }

    EgPage(
        title = "应用",
        subtitle = "共 ${merged.size} 个配方 · 已装 $installedCount 个",
        actions = {
            TopBarTextAction(
                text = "刷新目录",
                onClick = {
                    runCatching { Egbox.refreshCatalog(ctx) }
                    onRefresh()
                },
            )
        },
    ) {
        item { EgGroupTitle("自定义 CLI") }
        item {
            EgCardGroup {
                if (!showCustom) {
                    BasicComponent(
                        title = "添加自定义 CLI",
                        summary = "填写名称、安装命令、运行命令与可选登录命令",
                        startAction = {
                            Icon(
                                imageVector = EgIcons.add,
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                                tint = MiuixTheme.colorScheme.primary,
                            )
                        },
                        endActions = {
                            ChevronIcon(modifier = Modifier.align(Alignment.CenterVertically))
                        },
                        onClick = { showCustom = true },
                    )
                } else {
                    CustomAppForm(
                        ctx = ctx,
                        onDone = {
                            showCustom = false
                            onRefresh()
                        },
                    )
                }
            }
        }

        item { EgGroupTitle("Chromium 浏览器") }
        item {
            EgCardGroup {
                BrowserCard(
                    browser = browser,
                    containerReady = containerReady,
                    ctx = ctx,
                    deck = deck,
                    onOpenSheet = {
                        browserOpenUrl = null
                        showBrowser = true
                    },
                    onRefresh = onRefresh,
                )
            }
        }

        item { EgGroupTitle("应用列表") }

        if (merged.isEmpty()) {
            item {
                EgCardGroup {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("暂无可用配方", style = MiuixTheme.textStyles.headline1, color = MiuixTheme.colorScheme.onBackground)
                        Text(
                            "点击上方「刷新目录」重新拉取，或添加自定义 CLI。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        items(count = merged.size, key = { index -> merged[index].id.ifBlank { "app-$index" } }) { index ->
            val app = merged[index]
            val handleLogin: () -> Unit = {
                if (app.loginType == "qr") {
                    loginAppId = app.id
                    loginAppName = app.name
                    loginBaseline = app.loginResult?.toString().orEmpty()
                    runCatching { Egbox.loginApp(ctx, app.id) }
                    onRefresh()
                } else if (app.loginCmd.isNotBlank()) {
                    val ready = runCatching { Egbox.isContainerReady(ctx) }.getOrDefault(false)
                    if (!ready) {
                        Toast.makeText(ctx, "容器尚未就绪，请先在「容器」页初始化", Toast.LENGTH_SHORT).show()
                    } else {
                        val inner = runCatching { Egbox.containerAppLoginInnerCommand(ctx, app.id) }
                            .getOrDefault("")
                            .ifBlank { app.loginCmd }
                        ptySession = PtySheetRequest(app.id, app.name, inner, isLogin = true)
                    }
                } else {
                    Toast.makeText(ctx, "${app.name} 无需登录", Toast.LENGTH_SHORT).show()
                }
            }
            EgCardGroup {
                AppItemCard(
                    app = app,
                    ctx = ctx,
                    onRefresh = onRefresh,
                    onLogin = handleLogin,
                    onRun = {
                        val ready = runCatching { Egbox.isContainerReady(ctx) }.getOrDefault(false)
                        if (!ready) {
                            Toast.makeText(ctx, "容器尚未就绪，请先在「容器」页初始化", Toast.LENGTH_SHORT).show()
                        } else {
                            val inner = runCatching { Egbox.containerAppRunInnerCommand(ctx, app.id) }
                                .getOrDefault("")
                                .ifBlank { app.id }
                            ptySession = PtySheetRequest(app.id, app.name, inner, isLogin = false)
                        }
                    },
                    onUninstall = {
                        deck?.push(
                            title = "卸载 ${app.name}？",
                            subtitle = "将卸载容器内的该应用及其命令包装器，并移除已装记录。",
                            rows = listOf(
                                EgCardRow(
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
        }

        item {
            Text(
                text = "共 ${merged.size} 个配方 · 安装 / 更新 / 登录 / 运行均经 EGBox 门面执行。",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp, vertical = 8.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }

    val loginId = loginAppId
    if (loginId != null) {
        val live = merged.firstOrNull { it.id == loginId }
        LoginQrDialog(
            appId = loginId,
            appName = live?.name?.ifBlank { loginAppName } ?: loginAppName,
            loginResult = live?.loginResult,
            baselineJson = loginBaseline,
            onRetry = {
                loginBaseline = live?.loginResult?.toString().orEmpty()
                runCatching { Egbox.loginApp(ctx, loginId, force = true) }
                onRefresh()
            },
            onDismiss = {
                runCatching { Egbox.cancelLoginApp(ctx, loginId) }
                loginAppId = null
            },
        )
    }

    val pty = ptySession
    if (pty != null) {
        InteractiveSessionSheet(
            request = pty,
            onDismiss = {
                ptySession = null
                onRefresh()
            },
            onLoginStateChanged = onRefresh,
            // 授权链接改用容器内 Chromium（有头 noVNC）打开：PTY 面板保持挂载、会话不销毁，
            // 关闭浏览器弹层后回到原登录面板继续交互。
            onOpenInContainerBrowser = { url ->
                browserOpenUrl = url
                showBrowser = true
            },
        )
    }

    if (showBrowser) {
        BrowserSheet(
            ctx = ctx,
            openUrl = browserOpenUrl,
            onDismiss = {
                showBrowser = false
                browserOpenUrl = null
                onRefresh()
            },
            onRefresh = onRefresh,
        )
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
    val error: String = "",
    val loginType: String = "qr",
    val loginCmd: String = "",
    val loggedIn: Boolean = false,
    val loginResult: JSONObject?,
    val runResult: JSONObject? = null,
) {
    /** qr 类型走扫码；terminal/url 类型需有非空命令才值得展示「登录」入口。 */
    val hasLogin: Boolean get() = loginType == "qr" || loginCmd.isNotBlank()
}

private fun parseLoginSpec(json: JSONObject?): Pair<String, String> {
    val l = json ?: return "qr" to ""
    val t = l.optStr("type", "qr").ifBlank { "qr" }
    val cmd = l.optStr("cmd").ifBlank { l.optStr("url") }
    return t to cmd
}

private fun mergeApps(installed: JSONArray, catalog: JSONArray): List<AppItem> {
    val map = LinkedHashMap<String, AppItem>()
    for (i in 0 until catalog.length()) {
        catalog.optObj(i)?.let { c ->
            val id = c.optStr("id")
            val (lt, lc) = parseLoginSpec(c.optJSONObject("login"))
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
                error = "",
                loginType = lt,
                loginCmd = lc,
                loggedIn = false,
                loginResult = null,
            )
        }
    }
    for (i in 0 until installed.length()) {
        installed.optObj(i)?.let { a ->
            val id = a.optStr("id")
            val base = map[id]
            val (lt, lc) = if (a.has("login") && a.optJSONObject("login") != null) {
                parseLoginSpec(a.optJSONObject("login"))
            } else {
                (base?.loginType ?: "qr") to (base?.loginCmd ?: "")
            }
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
                error = a.optStr("error"),
                loginType = lt,
                loginCmd = lc,
                loggedIn = a.optBool("loggedIn"),
                loginResult = a.optJSONObject("loginResult"),
                runResult = a.optJSONObject("runResult"),
            )
        }
    }
    // 已装在前、未装在后，各自保持原顺序。
    return map.values.sortedByDescending { it.installed }
}

@Composable
private fun AppItemCard(
    app: AppItem,
    ctx: Context,
    onRefresh: () -> Unit,
    onLogin: () -> Unit,
    onRun: () -> Unit,
    onUninstall: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    var stopRequested by remember { mutableStateOf(false) }
    LaunchedEffect(app.runResult?.optString("message"), app.runResult?.optLong("at")) {
        if (app.runResult?.optString("message") != "正在停止…") stopRequested = false
    }
    val hasError = app.status == "error"
    val meta = buildList {
        if (app.vendor.isNotBlank()) add(app.vendor)
        val rt = runtimeLabel(app.runtime)
        if (rt.isNotBlank()) add(rt)
        if (app.version.isNotBlank()) add("v${app.version}")
    }.joinToString(" · ")

    BasicComponent(
        title = app.name,
        summary = meta.ifBlank { null },
        endActions = {
            StatusPill(
                label = when {
                    app.busy -> "处理中"
                    hasError -> "异常"
                    app.runResult?.optString("message") == "正在停止…" -> "停止中"
                    app.runResult?.optBool("running") == true -> "运行中"
                    app.runResult?.optBool("busy") == true -> "启动中"
                    app.installed -> if (app.loggedIn) "已装 · 已登录" else "已装"
                    else -> "未装"
                },
                active = app.installed && !hasError,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )

    if (app.note.isNotBlank()) {
        Text(
            text = app.note,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceVariantSummary,
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
        )
    }

    if (app.busy) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(progress = null, strokeWidth = 2.dp, size = 16.dp)
            Text(
                text = "正在执行安装 / 更新 / 卸载，完成后自动刷新状态。",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
        }
    } else if (hasError) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = EgIcons.warning,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.onSurface,
            )
            Text(
                text = app.error.ifBlank { "上次操作失败，可重新安装或查看运行日志。" },
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    val runMsg = app.runResult?.optStr("message").orEmpty()
    val runBusyNow = app.runResult?.optBool("busy") == true
    val runOk = app.runResult?.optBool("ok") == true
    if (runMsg.isNotBlank()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (runBusyNow) {
                CircularProgressIndicator(progress = null, strokeWidth = 2.dp, size = 14.dp)
            }
            Text(
                text = runMsg,
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.footnote1,
                color = when {
                    runBusyNow -> colors.onSurfaceVariantSummary
                    runOk -> colors.primary
                    else -> Color(0xFFD32F2F)
                },
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (app.installed) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        runCatching { Egbox.updateApp(ctx, app.id) }
                        onRefresh()
                    },
                    enabled = !app.busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("更新")
                }
                val isRunActive = app.runResult?.optBool("running") == true || runBusyNow
                TextButton(
                    text = "运行",
                    enabled = !app.busy && !isRunActive && !stopRequested,
                    onClick = {
                        stopRequested = false
                        onRun()
                    },
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = if (stopRequested || runMsg == "正在停止…") "停止中…" else "停止",
                    enabled = !app.busy && (isRunActive || runMsg == "正在停止…") && !stopRequested && runMsg != "正在停止…",
                    onClick = {
                        stopRequested = true
                        runCatching { Egbox.stopApp(ctx, app.id) }
                        onRefresh()
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (app.hasLogin) {
                    TextButton(
                        text = if (app.loggedIn) "重新登录" else "登录",
                        enabled = !app.busy,
                        onClick = onLogin,
                        modifier = Modifier.weight(1f),
                    )
                }
                TextButton(
                    text = "卸载",
                    enabled = !app.busy,
                    onClick = onUninstall,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        runCatching { Egbox.installApp(ctx, app.id) }
                        onRefresh()
                    },
                    enabled = !app.busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("安装")
                }
                if (app.hasLogin) {
                    TextButton(
                        text = if (app.loggedIn) "重新登录" else "登录",
                        enabled = false,
                        onClick = {},
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomAppForm(
    ctx: Context,
    onDone: () -> Unit,
) {
    val nameState = rememberTextFieldState("")
    val installState = rememberTextFieldState("")
    val runState = rememberTextFieldState("")
    val loginState = rememberTextFieldState("")
    var error by remember { mutableStateOf("") }
    val colors = MiuixTheme.colorScheme

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("添加自定义 CLI", style = MiuixTheme.textStyles.headline1, color = colors.onBackground)
        TextField(
            state = nameState,
            label = "名称",
            useLabelAsPlaceholder = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            state = installState,
            label = "安装命令",
            useLabelAsPlaceholder = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            state = runState,
            label = "运行命令",
            useLabelAsPlaceholder = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            state = loginState,
            label = "登录命令（可选）",
            useLabelAsPlaceholder = true,
            modifier = Modifier.fillMaxWidth(),
        )

        if (error.isNotBlank()) {
            Text(
                text = error,
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceVariantActions,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(
                text = "取消",
                onClick = onDone,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    val name = nameState.text.trim().toString()
                    val install = installState.text.trim().toString()
                    val run = runState.text.trim().toString()
                    val login = loginState.text.trim().toString()
                    if (name.isBlank() || install.isBlank() || run.isBlank()) {
                        error = "名称、安装命令、运行命令必填"
                        return@Button
                    }
                    error = ""
                    runCatching {
                        Egbox.addCustomApp(ctx, name, install, run, login)
                    }.onSuccess {
                        onDone()
                    }.onFailure {
                        error = it.message ?: "保存失败"
                    }
                },
                modifier = Modifier.weight(1f),
            ) {
                Text("保存")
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
/**
 * 登录弹窗：点击「登录」后立即在手机屏幕中央显示进度，二维码生成后直接铺在弹窗里。
 * 二维码会自动保存一份到相册 Pictures/EGBox，长按二维码可再次保存并给出 Toast 反馈。
 */
@Composable
private fun LoginQrDialog(
    appId: String,
    appName: String,
    loginResult: JSONObject?,
    baselineJson: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    // 弹窗自行高频轮询 apps.json 中的 loginResult（600ms），不再依赖外层 1.5s 快照，
    // 也不受 baseline 字符串比对影响，重试或旧状态残留都不会卡死。
    var polled by remember(appId) { mutableStateOf(loginResult) }
    var retryTick by remember(appId) { mutableStateOf(0) }
    var elapsedSec by remember(appId) { mutableStateOf(0L) }

    LaunchedEffect(appId, retryTick) {
        val t0 = System.currentTimeMillis()
        while (true) {
            val st = withContext(Dispatchers.IO) {
                runCatching { Egbox.loginState(ctx, appId) }.getOrNull()
            }
            val lr = st?.optJSONObject("loginResult")
            if (lr != null) polled = lr
            elapsedSec = (System.currentTimeMillis() - t0) / 1000
            delay(600)
        }
    }

    val effective = polled ?: loginResult
    val qrPath = effective?.optStr("qrPath").orEmpty()
    val pending = effective?.optBool("pending") == true
    val ok = effective?.optBool("ok") == true && !pending
    val error = effective?.optStr("error").orEmpty()
    val message = effective?.optStr("message").orEmpty()

    var bitmap by remember(qrPath) { mutableStateOf<ImageBitmap?>(null) }
    var autoSaved by remember(qrPath) { mutableStateOf("") }
    var pressedSaved by remember(qrPath) { mutableStateOf("") }

    LaunchedEffect(qrPath) {
        bitmap = if (qrPath.isBlank()) null else withContext(Dispatchers.IO) {
            runCatching { BitmapFactory.decodeFile(qrPath)?.asImageBitmap() }.getOrNull()
        }
        if (qrPath.isNotBlank()) {
            autoSaved = withContext(Dispatchers.IO) {
                runCatching {
                    Egbox.saveQrToPictures(ctx, qrPath, "${appId}_login_qr.png")
                }.getOrDefault("")
            }
        }
    }

    // 仅在真正登录完成（ok 且非 pending）时自动关闭；出码待扫阶段绝不关闭。
    LaunchedEffect(ok) {
        if (ok) {
            delay(1500)
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "$appName 登录",
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurfaceContainer,
                )

                val bmp = bitmap
                when {
                    bmp != null && !ok -> {
                        Box(
                            modifier = Modifier
                                .size(272.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White)
                                .padding(12.dp)
                                .pointerInput(qrPath, appId) {
                                    detectTapGestures(
                                        onLongPress = {
                                            scope.launch {
                                                val saved = withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        Egbox.saveQrToPictures(
                                                            ctx, qrPath, "${appId}_login_qr.png"
                                                        )
                                                    }.getOrNull()
                                                }
                                                if (saved != null) {
                                                    pressedSaved = saved
                                                    Toast.makeText(ctx, "已保存到 $saved", Toast.LENGTH_SHORT).show()
                                                } else {
                                                    Toast.makeText(ctx, "保存失败，请重试", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = bmp,
                                contentDescription = "登录二维码",
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit,
                            )
                        }
                        Text(
                            text = message.ifBlank { "请用手机扫描二维码，有效期约 60 秒" },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceContainer,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "长按二维码可保存到相册",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        val savedPath = pressedSaved.ifBlank { autoSaved }
                        if (savedPath.isNotBlank()) {
                            Text(
                                text = "已保存到 $savedPath",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    ok -> {
                        Text(
                            text = "登录成功",
                            style = MiuixTheme.textStyles.headline1,
                            color = MiuixTheme.colorScheme.primary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = message.ifBlank { "已为你完成登录" },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceContainer,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "窗口将在片刻后自动关闭",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }

                    error.isNotBlank() -> {
                        Text(
                            text = error,
                            style = MiuixTheme.textStyles.body2,
                            color = Color(0xFFD32F2F),
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "已自动检测容器与运行环境；可点击下方「重新获取」立即重试。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            textAlign = TextAlign.Center,
                        )
                    }

                    else -> {
                        CircularProgressIndicator(modifier = Modifier.size(42.dp))
                        Text(
                            text = message.ifBlank { "正在生成登录二维码…" },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceContainer,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "正常约 7~20 秒出码，过期自动换新（已等待 $elapsedSec 秒）",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            textAlign = TextAlign.Center,
                        )
                        if (elapsedSec >= 40) {
                            Text(
                                text = "若长时间未出二维码，可点击下方「重新获取」重新发起",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.primary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!ok) {
                        TextButton(
                            text = "重新获取",
                            onClick = {
                                polled = JSONObject()
                                    .put("ok", false).put("pending", false).put("qrPath", "")
                                    .put("message", "正在重新发起登录…").put("error", "")
                                retryTick += 1
                                onRetry()
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    TextButton(
                        text = if (ok) "完成" else "关闭",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * 容器内 Chromium 浏览器卡片（从容器页迁到「应用」页）。
 *
 * 状态只认核心快照里的 `browser`：任务态（installing/uninstalling/starting/stopping）期间
 * core 返回的就是过渡态 + busy=true，按钮统一禁用并显示「正在…」，不会再出现
 * 「已停止 + 按钮全灰」的矛盾状态。
 */
@Composable
private fun BrowserCard(
    browser: JSONObject?,
    containerReady: Boolean,
    ctx: Context,
    deck: com.elegantgeek.egui.ext.EgPopupDeckState?,
    onOpenSheet: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val installed = browser?.optBool("installed") == true
    val version = browser?.optStr("version").orEmpty()
    val mode = browser?.optStr("mode").orEmpty().ifBlank { "stopped" }
    val busy = browser?.optBool("busy") == true ||
        mode in listOf("installing", "uninstalling", "starting", "stopping")
    val lastError = browser?.optStr("lastError").orEmpty()
    val cdpReady = browser?.optBool("cdpReady") == true
    val running = mode == "headless" || mode == "headed"

    val stateLabel = when (mode) {
        "headless" -> if (cdpReady) "无头运行中" else "无头启动中…"
        "headed" -> "有头登录中"
        "installing" -> "正在安装…"
        "uninstalling" -> "正在卸载…"
        "starting" -> "正在启动…"
        "stopping" -> "正在停止…"
        "error" -> "异常"
        else -> "已停止"
    }
    val stateColor = if (running) colors.primary else colors.onSurfaceVariantSummary

    fun confirmUninstall() {
        deck?.push(
            title = "卸载 Chromium？",
            subtitle = "将移除容器内 Chromium 与相关组件，当前登录状态会一并清除。",
            rows = listOf(EgCardRow(title = "Chromium", subtitle = "卸载后可重新安装")),
            cancelText = "取消",
            confirmText = "卸载",
            onConfirm = {
                runCatching { Egbox.browserUninstall(ctx) }
                onRefresh()
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PrefValue(
            title = "安装状态",
            value = if (!containerReady) "容器未就绪" else if (installed) {
                "已安装" + (if (version.isNotBlank()) " · $version" else "")
            } else "未安装",
        )
        PrefValue(title = "运行状态", value = stateLabel, valueColor = stateColor)
        Text(
            text = "无头模式供 AI Agent 通过 CDP 控制；有头模式打开可视化登录画面（noVNC），两者共用同一份用户数据（登录状态会保留）。",
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceVariantSummary,
        )

        if (!containerReady) {
            Text(
                text = "容器尚未初始化，请先在「容器」页完成初始化后再安装浏览器。",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
        } else if (!installed) {
            Button(
                onClick = {
                    runCatching { Egbox.browserInstall(ctx) }
                    onRefresh()
                },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (mode == "installing") "正在安装…" else "安装 Chromium")
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        runCatching { Egbox.browserStartHeadless(ctx) }
                        onRefresh()
                    },
                    enabled = !busy && mode != "headless",
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (mode == "headless") "无头运行中" else "启动无头")
                }
                Button(
                    onClick = {
                        // 启动由登录弹层同步执行并把真实失败原因显示在弹层里，这里只打开弹层。
                        onOpenSheet()
                    },
                    enabled = !busy && mode != "headed",
                    modifier = Modifier.weight(1f),
                ) {
                    Text("有头登录")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    text = "停止",
                    onClick = {
                        runCatching { Egbox.browserStop(ctx) }
                        onRefresh()
                    },
                    enabled = !busy && running,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "卸载",
                    onClick = { confirmUninstall() },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    text = "更新 Chromium",
                    onClick = {
                        runCatching { Egbox.browserInstall(ctx) }
                        onRefresh()
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (lastError.isNotBlank()) {
            Text(
                text = lastError,
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantActions,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
