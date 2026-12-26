package dev.eg.box.ui

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 容器页：把 `snapshot.container` 的真实状态接入为 4 步进度条 + 步骤清单 + 失败原因 + 日志入口。
 *
 * 进度全部来自 [parseContainerProgress]（只读 egbox-core 快照，不修改核心）。
 */
@Composable
internal fun ContainerScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val container = snapshot?.optJSONObject("container")
    val progress = parseContainerProgress(container)
    val tail = container?.optStr("logTail").orEmpty().trim()
    val updatedAt = container?.optLong("updatedAt", 0L) ?: 0L
    val busy = progress.isInstalling || container?.optBool("installing") == true
    val browser = snapshot?.optJSONObject("browser")
    val containerReady = Egbox.isContainerReady(ctx)
    var showBrowser by remember { mutableStateOf(false) }

    LaunchedEffect(containerReady) {
        if (containerReady) withContext(Dispatchers.IO) { runCatching { Egbox.browserRefresh(ctx) } }
        onRefresh()
    }

    fun startInstall() {
        if (busy) return
        runCatching { Egbox.containerInstall(ctx) }
        onRefresh()
    }

    Box(Modifier.fillMaxSize()) {
    EgPage(
        title = "容器",
        subtitle = "Debian trixie · proot",
        actions = {
            TopBarTextAction(text = "刷新", onClick = onRefresh)
        },
    ) {
        item { EgGroupTitle("总览") }
        item {
            EgCardGroup {
                ContainerHero(progress = progress, busy = busy, onInstall = { startInstall() })
            }
        }

        if (progress.hasError) {
            item { EgGroupTitle("失败原因") }
            item {
                EgCardGroup {
                    ContainerFailure(
                        progress = progress,
                        busy = busy,
                        onRetry = { startInstall() },
                        onOpenLogs = onOpenLogs,
                    )
                }
            }
        }

        item { EgGroupTitle("初始化步骤") }
        item {
            EgCardGroup {
                progress.steps.forEachIndexed { index, step ->
                    StepRow(index = index, step = step)
                }
            }
        }

        item { EgGroupTitle("运行环境") }
        item {
            EgCardGroup {
                PrefValue(
                    title = "rootfs 根文件系统",
                    value = if (progress.rootfs) "已就位" else "未就位",
                    valueColor = if (progress.rootfs) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                PrefValue(
                    title = "qemu 模拟",
                    value = if (progress.qemu) "已安装" else "未安装",
                    valueColor = if (progress.qemu) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                PrefValue(
                    title = "Node 运行时",
                    value = if (progress.node) "已安装" else "未安装",
                    valueColor = if (progress.node) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }

        item { EgGroupTitle("Chromium 浏览器") }
        item {
            EgCardGroup {
                ContainerBrowserCard(
                    browser = browser,
                    containerReady = containerReady,
                    ctx = ctx,
                    deck = deck,
                    onOpenSheet = { showBrowser = true },
                    onRefresh = onRefresh,
                )
            }
        }

        item { EgGroupTitle("操作") }
        item {
            EgCardGroup {
                ContainerActions(
                    progress = progress,
                    ctx = ctx,
                    busy = busy,
                    deck = deck,
                    onInstall = { startInstall() },
                    onRefresh = onRefresh,
                    onOpenLogs = onOpenLogs,
                )
            }
        }

        item { EgGroupTitle("安装日志") }
        item {
            EgCardGroup(bottomSpacing = 24.dp) {
                ContainerLogTail(tail = tail, updatedAt = updatedAt, onOpenLogs = onOpenLogs)
            }
        }

    }
    if (showBrowser) {
        BrowserSheet(
            ctx = ctx,
            onDismiss = { showBrowser = false; onRefresh() },
            onRefresh = onRefresh,
        )
    }
    }
}

@Composable
private fun ContainerHero(
    progress: ContainerProgress,
    busy: Boolean,
    onInstall: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val stateText = when {
        progress.isNone -> "尚未初始化"
        progress.isInstalling -> "正在初始化 · 请保持应用在前台"
        progress.isReady -> "容器已就绪，可安装并运行 CLI"
        progress.hasError -> "初始化中断，可重试或重建"
        else -> progress.state
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Debian 容器", style = MiuixTheme.textStyles.title1)
                Text(
                    text = stateText,
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            StatusPill(containerStateLabel(progress.state), progress.isReady)
        }

        Spacer(Modifier.height(16.dp))

        if (progress.isNone) {
            Text(
                text = "初始化会下载 Debian trixie rootfs（约数百 MB）并安装 Node 24 / Python3 / qemu 等通用运行时，需要网络与足够存储空间。",
                style = MiuixTheme.textStyles.body2,
                color = colors.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onInstall,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("一键初始化容器")
            }
        } else {
            val fraction = progress.fraction
            val animated by animateFloatAsState(
                targetValue = fraction ?: 0f,
                label = "containerProgress",
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = when {
                            progress.isReady -> "初始化完成 · ${progress.steps.size} 步全部就绪"
                            progress.hasError -> "初始化中断 · 步骤 ${progress.stepIndexText}"
                            else -> "初始化进度 · 步骤 ${progress.stepIndexText}"
                        },
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurfaceVariantSummary,
                    )
                    if (progress.currentTitle.isNotBlank()) {
                        Text(
                            text = progress.currentTitle,
                            style = MiuixTheme.textStyles.title3,
                            color = colors.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.size(12.dp))
                Text(
                    text = progress.percentText,
                    style = MiuixTheme.textStyles.title2,
                    color = if (progress.isInstalling || progress.isReady) colors.primary else colors.onSurface,
                )
            }
            Spacer(Modifier.height(8.dp))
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
            if (progress.detail.isNotBlank() && progress.detail != progress.currentTitle) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = progress.detail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StepRow(index: Int, step: ContainerStep) {
    val colors = MiuixTheme.colorScheme
    val statusText = when (step.status) {
        StepStatus.DONE -> "已完成"
        StepStatus.RUNNING -> "进行中"
        StepStatus.FAILED -> "失败"
        StepStatus.PENDING -> "待执行"
    }
    val statusColor = when (step.status) {
        StepStatus.DONE, StepStatus.RUNNING -> colors.primary
        StepStatus.FAILED -> colors.onSurface
        StepStatus.PENDING -> colors.onSurfaceVariantSummary
    }
    BasicComponent(
        title = step.title,
        summary = step.summary,
        startAction = { StepIndicator(index = index, status = step.status) },
        endActions = {
            Text(
                text = statusText,
                style = MiuixTheme.textStyles.footnote1,
                color = statusColor,
                fontWeight = if (step.status == StepStatus.RUNNING || step.status == StepStatus.FAILED) {
                    FontWeight.Medium
                } else {
                    null
                },
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )
}

@Composable
private fun StepIndicator(index: Int, status: StepStatus) {
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (status) {
            StepStatus.DONE -> Icon(
                imageVector = EgIcons.check,
                contentDescription = "已完成",
                modifier = Modifier.size(20.dp),
                tint = colors.primary,
            )

            StepStatus.RUNNING -> CircularProgressIndicator(
                progress = null,
                strokeWidth = 2.dp,
                size = 20.dp,
            )

            StepStatus.FAILED -> Icon(
                imageVector = EgIcons.warning,
                contentDescription = "失败",
                modifier = Modifier.size(20.dp),
                tint = colors.onSurface,
            )

            StepStatus.PENDING -> Text(
                text = "${index + 1}",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun ContainerFailure(
    progress: ContainerProgress,
    busy: Boolean,
    onRetry: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = EgIcons.warning,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = colors.onSurface,
            )
            Text("初始化未完成", style = MiuixTheme.textStyles.headline1, color = colors.onBackground)
        }
        Text(
            text = progress.error.ifBlank { "请查看下方安装日志或日志页定位具体原因。" },
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceVariantSummary,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onRetry,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) {
                Text("重试初始化")
            }
            TextButton(
                text = "查看日志",
                onClick = onOpenLogs,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ContainerActions(
    progress: ContainerProgress,
    ctx: Context,
    busy: Boolean,
    deck: com.elegantgeek.egui.ext.EgPopupDeckState?,
    onInstall: () -> Unit,
    onRefresh: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val canDelete = !busy && !progress.isNone

    fun confirmRebuild() {
        deck?.push(
            title = "重建容器？",
            subtitle = "将删除现有 rootfs 并重新下载安装，过程不可中断，重建后需重新初始化运行时。",
            rows = listOf(EgCardRow(title = "Debian trixie", subtitle = "删除后重新下载并安装")),
            cancelText = "取消",
            confirmText = "重建",
            onConfirm = {
                runCatching { Egbox.containerRebuild(ctx) }
                onRefresh()
            },
        )
    }

    fun confirmDelete() {
        deck?.push(
            title = "删除容器？",
            subtitle = "rootfs 与容器内数据将被清除，此操作不可恢复。",
            rows = listOf(EgCardRow(title = "Debian trixie", subtitle = "删除后回到未初始化状态")),
            cancelText = "取消",
            confirmText = "删除",
            onConfirm = {
                runCatching { Egbox.containerDelete(ctx) }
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
        when {
            progress.isInstalling || busy -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(
                        progress = null,
                        strokeWidth = 2.dp,
                        size = 18.dp,
                    )
                    Text(
                        text = "正在初始化（步骤 ${progress.stepIndexText} · ${progress.percentText}），期间请勿关闭应用。",
                        style = MiuixTheme.textStyles.body2,
                        color = colors.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (!progress.isInstalling) {
                    TextButton(
                        text = "查看日志",
                        onClick = onOpenLogs,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            progress.isReady -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = "重建容器",
                        onClick = { confirmRebuild() },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "删除容器",
                        onClick = { confirmDelete() },
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = "重建会重新下载 rootfs 并安装运行时；删除会清空容器内全部数据。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                )
            }

            else -> {
                // none / error
                if (!progress.isNone) {
                    // 失败页的「重试初始化」在失败原因卡片里已提供，这里补充重建 / 删除
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(
                            text = "重建容器",
                            onClick = { confirmRebuild() },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "删除容器",
                            enabled = canDelete,
                            onClick = { confirmDelete() },
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    Text(
                        text = "尚未初始化：点击上方「一键初始化容器」开始，完成后可在这里管理运行时、重建或删除。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
private fun ContainerBrowserCard(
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
            text = "无头模式供 AI Agent 通过 CDP 控制浏览器；有头模式打开可视化登录画面，两者共用同一份用户数据（登录状态会保留）。",
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceVariantSummary,
        )

        if (!containerReady) {
            Text(
                text = "容器尚未初始化，请先在上方完成初始化后再安装浏览器。",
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
                Text("安装 Chromium")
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
                        runCatching { Egbox.browserStartHeaded(ctx) }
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
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ContainerLogTail(
    tail: String,
    updatedAt: Long,
    onOpenLogs: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("日志尾部", style = MiuixTheme.textStyles.headline1, color = colors.onBackground)
                if (updatedAt > 0L) {
                    Text(
                        text = "更新于 ${formatNs(updatedAt * 1_000_000L)}",
                        style = MiuixTheme.textStyles.footnote1,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            TextButton(
                text = "查看全部日志",
                onClick = onOpenLogs,
                insideMargin = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                minHeight = 36.dp,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 96.dp, max = 220.dp)
                .squircleSurface(colors.surfaceContainerHigh, 12.dp)
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
        ) {
            MonoText(
                text = if (tail.isBlank()) "暂无日志，初始化后会在此显示尾部输出。" else tail,
                color = if (tail.isBlank()) colors.onSurfaceVariantSummary else colors.onSurface,
            )
        }
    }
}