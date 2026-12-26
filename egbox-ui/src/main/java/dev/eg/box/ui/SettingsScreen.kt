package dev.eg.box.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置页：demo SettingsPage 同款分组结构（SmallTitle + 连体卡片 + Switch / Arrow 行）。
 * 覆盖：保活、ColorOS 三步引导、桥服务（开关 / 端口 / 端点 / 令牌 / 提示词）、容器入口、
 * 权限入口、外观（深色模式）、日志导出 / 清空、设备与关于。
 */
@Composable
internal fun SettingsScreen(
    snapshot: JSONObject?,
    ctx: Context,
    onRefresh: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenContainer: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val deck = LocalEgPopupDeck.current
    val prefs = LocalEgUiPrefs.current
    val copier = rememberCopier(ctx)
    val scope = rememberCoroutineScope()

    val version = snapshot?.optStr("version").orEmpty().ifBlank { "1.0.0-egbox" }
    val keepAlive = snapshot?.optJSONObject("keepAlive")
    val server = snapshot?.optJSONObject("server")
    val logs = snapshot?.optJSONObject("logs")
    val perms = snapshot?.optJSONObject("perms")
    val root = perms?.optJSONObject("root")
    val device = snapshot?.optJSONObject("device")

    val aliveEnabled = keepAlive?.optBool("enabled") == true
    val aliveRunning = keepAlive?.optBool("running") == true
    val serverRunning = server?.optBool("running") == true
    val serverStarting = server?.optBool("starting") == true
    val mcpPort = server?.optInt("mcpPort", 0) ?: 0
    val restPort = server?.optInt("restPort", 0) ?: 0
    val mcpUrl = server?.optStr("mcpUrl").orEmpty()
    val restUrl = server?.optStr("restUrl").orEmpty()
    val token = server?.optStr("token").orEmpty()
    val tools = server?.optInt("tools", 0) ?: 0
    val prompt = server?.optStr("prompt").orEmpty().ifBlank {
        runCatching { Egbox.aiPrompt(ctx) }.getOrDefault("")
    }

    val remoteEnabled = server?.optBool("remoteEnabled") == true
    val remoteIps: List<String> = server?.optArr("remoteIps")?.let { arr ->
        buildList {
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
    } ?: emptyList()
    val modeName = server?.optStr("mode").orEmpty()
    val endpoints: List<String> = server?.optArr("endpoints")?.let { arr ->
        buildList {
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
    } ?: emptyList()
    val tokenMasked = server?.optStr("tokenMasked").orEmpty().ifBlank { maskToken(token) }
    val cloudPrompt = server?.optStr("cloudPrompt").orEmpty().ifBlank {
        runCatching { Egbox.cloudAgentPrompt(ctx) }.getOrDefault("")
    }
    val remoteUrl = endpoints.firstOrNull { !it.startsWith("http://127.0.0.1") } ?: ""

    var netTick by remember { mutableIntStateOf(0) }
    val netAddrs = remember(netTick) {
        runCatching { Egbox.mcpNetAddresses() }.getOrDefault(emptyList()).filter { !it.isLoopback }
    }

    val progress = parseContainerProgress(snapshot?.optJSONObject("container"))
    val rootGranted = root?.optBool("granted") == true
    val permChecks = listOf(
        "无障碍" to (perms?.optBool("a11y") == true),
        "root" to rootGranted,
        "Shizuku" to (perms?.optBool("shizuku") == true),
        "通知" to (perms?.optBool("notif") == true),
        "电池优化" to (perms?.optBool("batteryIgnored") == true),
        "使用情况" to (perms?.optBool("usage") == true),
        "应用列表" to (perms?.optBool("installedApps") == true),
    )
    val permReady = permChecks.count { it.second }

    val systemDark = isSystemInDarkTheme()
    val darkSwitchChecked = if (prefs.followSystem) systemDark else prefs.darkMode

    EgPage(
        title = "设置",
        subtitle = version,
        actions = {
            TopBarTextAction(text = "刷新", onClick = onRefresh)
        },
    ) {
        // ------------------------------------------------------------ 保活
        item { EgGroupTitle("后台保活") }
        item {
            EgCardGroup {
                PrefSwitch(
                    title = "后台保活",
                    summary = if (aliveRunning) "EGK 前台服务运行中" else "EGK 前台服务未运行",
                    checked = aliveEnabled,
                    onCheckedChange = { on ->
                        runCatching { Egbox.setKeepAlive(ctx, on) }
                        onRefresh()
                    },
                )
            }
        }

        item { EgGroupTitle("保活引导 · ColorOS") }
        item {
            EgCardGroup {
                PrefArrow(
                    title = "允许后台运行",
                    summary = "应用管理 → 权限管理 → 后台运行：允许",
                    onClick = { openPermission(ctx, "keepalive_step_0") },
                )
                PrefArrow(
                    title = "允许自启动",
                    summary = "应用管理 → 自启动管理：开启 EGBox",
                    onClick = { openPermission(ctx, "keepalive_step_1") },
                )
                PrefArrow(
                    title = "最近任务加锁",
                    summary = "最近任务卡片下滑加锁，防止被系统清理",
                    onClick = { openPermission(ctx, "keepalive_step_2") },
                )
            }
        }

        // ------------------------------------------------------------ 桥服务
        item { EgGroupTitle("桥服务 · MCP + REST") }
        item {
            EgCardGroup {
                PrefSwitch(
                    title = "桥服务",
                    summary = when {
                        serverStarting -> "正在启动…"
                        serverRunning -> "运行中 · 已注册 $tools 个工具"
                        else -> "已停止"
                    },
                    checked = serverRunning,
                    enabled = !serverStarting,
                    onCheckedChange = { on ->
                        runCatching { if (on) Egbox.startServer(ctx) else Egbox.stopServer(ctx) }
                        onRefresh()
                    },
                )
                PrefValue(
                    title = "运行状态",
                    value = when {
                        serverStarting -> "启动中"
                        serverRunning -> "运行中"
                        else -> "已停止"
                    },
                    valueColor = if (serverRunning) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                PrefValue("MCP 端口", portText(mcpPort))
                PrefValue("REST 端口", portText(restPort))
                PrefInfo("MCP 端点", mcpUrl.ifBlank { "—" }, mono = true)
                PrefInfo("REST 端点", restUrl.ifBlank { "—" }, mono = true)
                PrefValue("访问令牌", tokenMasked, mono = true)
                ActionRow(
                    title = "复制 MCP 端点",
                    summary = mcpUrl.ifBlank { "尚未生成" },
                    actionLabel = "复制",
                    enabled = mcpUrl.isNotBlank(),
                    onClick = { copier(mcpUrl) },
                )
                ActionRow(
                    title = "复制 REST 端点",
                    summary = restUrl.ifBlank { "尚未生成" },
                    actionLabel = "复制",
                    enabled = restUrl.isNotBlank(),
                    onClick = { copier(restUrl) },
                )
                ActionRow(
                    title = "复制访问令牌",
                    summary = "完整令牌；请勿发给不可信的第三方",
                    actionLabel = "复制",
                    enabled = token.isNotBlank(),
                    onClick = { copier(token) },
                )
                ActionRow(
                    title = "复制 AI 提示词",
                    summary = "包含端点、令牌与使用说明，可直接粘贴给 AI 客户端",
                    actionLabel = "复制",
                    enabled = prompt.isNotBlank(),
                    onClick = { copier(prompt) },
                )
                PrefArrow(
                    title = "轮换访问令牌",
                    summary = "生成新令牌，旧令牌与旧 AI 提示词立即失效",
                    onClick = {
                        deck?.push(
                            title = "轮换访问令牌？",
                            subtitle = "生成新令牌后旧令牌与旧 AI 提示词立即失效，需要重新复制给 AI 客户端。",
                            rows = listOf(
                                EgCardRow(title = "MCP + REST 令牌", subtitle = maskToken(token)),
                            ),
                            cancelText = "取消",
                            confirmText = "换令牌",
                            onConfirm = {
                                runCatching { Egbox.rotateToken(ctx) }
                                onRefresh()
                            },
                        )
                    },
                )
            }
        }

        // ------------------------------------------------------------ EasyTier 远程访问
        item { EgGroupTitle("EasyTier 远程访问") }
        item {
            EgCardGroup {
                PrefInfo(
                    "说明",
                    "开启后允许同一 EasyTier 网络内的设备访问 MCP；仅勾选 EasyTier 网段时不会暴露到公网或 Wi-Fi。",
                )
                PrefSwitch(
                    title = "EasyTier 远程访问",
                    summary = when {
                        !remoteEnabled -> "关闭 · 仅本机回环访问"
                        modeName == "selected" -> "已开启 · ${remoteIps.size} 个网卡地址"
                        else -> "已开启 · 未选择可用网卡，当前仅回环"
                    },
                    checked = remoteEnabled,
                    enabled = !serverStarting,
                    onCheckedChange = { on ->
                        val nextIps = if (on) {
                            if (remoteIps.isNotEmpty()) remoteIps
                            else netAddrs.filter { it.address.startsWith("10.144.144.") }
                                .map { it.address }
                        } else {
                            remoteIps
                        }
                        runCatching { Egbox.setMcpRemote(ctx, on, nextIps) }
                        onRefresh()
                    },
                )
                ActionRow(
                    title = "网卡地址列表",
                    summary = if (netAddrs.isEmpty()) "暂未枚举到可用网卡地址"
                    else "已枚举 ${netAddrs.size} 个非回环地址",
                    actionLabel = "刷新",
                    enabled = true,
                    onClick = { netTick++ },
                )
                if (netAddrs.isEmpty()) {
                    BasicComponent(title = "暂未枚举到可用网卡地址")
                } else {
                    netAddrs.forEach { addr ->
                        val selected = addr.address in remoteIps
                        BasicComponent(
                            title = addr.address,
                            summary = buildString {
                                append("接口 ").append(addr.iface)
                                if (addr.label.isNotBlank() && addr.label != addr.iface) {
                                    append(" · ").append(addr.label)
                                }
                            },
                            endActions = {
                                TextButton(
                                    text = if (selected) "已选" else "选择",
                                    enabled = !serverStarting,
                                    onClick = {
                                        val next = if (selected) remoteIps - addr.address
                                        else remoteIps + addr.address
                                        runCatching { Egbox.setMcpRemote(ctx, remoteEnabled, next) }
                                        onRefresh()
                                    },
                                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    minHeight = 36.dp,
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                )
                            },
                        )
                    }
                }
                endpoints.forEach { ep -> PrefInfo("MCP 端点", ep, mono = true) }
                ActionRow(
                    title = "复制远程 MCP 端点",
                    summary = remoteUrl.ifBlank { "未开启" },
                    actionLabel = "复制",
                    enabled = remoteUrl.isNotBlank(),
                    onClick = { copier(remoteUrl) },
                )
                PrefInfo("风险提示", "仅同一 EasyTier 网络内可访问，需持有令牌")
                ActionRow(
                    title = "复制云端 Agent 提示词",
                    summary = "含 MCP 地址、令牌与工具组说明，可直接粘贴给远程 AI",
                    actionLabel = "复制",
                    enabled = cloudPrompt.isNotBlank(),
                    onClick = { copier(cloudPrompt) },
                )
            }
        }

        // ------------------------------------------------------------ 容器
        item { EgGroupTitle("容器") }
        item {
            EgCardGroup {
                PrefArrow(
                    title = "Debian 容器",
                    summary = progress.briefText,
                    value = containerStateLabel(progress.state),
                    onClick = onOpenContainer,
                )
            }
        }

        // ------------------------------------------------------------ 权限
        item { EgGroupTitle("权限与安全") }
        item {
            EgCardGroup {
                PrefArrow(
                    title = "权限管理",
                    summary = "无障碍 · root · Shizuku · 通知 · 电池优化 · 使用情况 · 应用列表 · Phantom",
                    value = "就绪 $permReady / ${permChecks.size}",
                    onClick = onOpenPermissions,
                )
                PrefArrow(
                    title = "Phantom 进程限制",
                    summary = if (rootGranted) "已有 root，可一键关闭幻影进程监控" else "需 root 或按页面手动引导",
                    onClick = { openPermission(ctx, "phantom") },
                )
            }
        }

        // ------------------------------------------------------------ 外观与导航
        item { EgGroupTitle("外观与导航") }
        item {
            EgCardGroup {
                PrefSwitch(
                    title = "跟随系统深色模式",
                    summary = "关闭后可手动选择浅色 / 深色",
                    checked = prefs.followSystem,
                    onCheckedChange = { prefs.updateFollowSystem(it) },
                )
                PrefSwitch(
                    title = "深色模式",
                    summary = if (prefs.followSystem) "跟随系统时由系统决定" else if (prefs.darkMode) "已固定深色主题" else "已固定浅色主题",
                    checked = darkSwitchChecked,
                    enabled = !prefs.followSystem,
                    onCheckedChange = { prefs.updateDarkMode(it) },
                )
            }
        }

        // ------------------------------------------------------------ 日志
        item { EgGroupTitle("日志") }
        item {
            EgCardGroup {
                PrefValue("日志级别", logs?.optStr("level").orEmpty().ifBlank { "info" })
                PrefValue("记录数", (logs?.optLong("records", 0L) ?: 0L).toString())
                PrefArrow(
                    title = "打开日志页",
                    summary = "筛选 · 统计 · 现场结论 · 分页查看",
                    onClick = onOpenLogs,
                )
                PrefArrow(
                    title = "导出日志",
                    summary = "导出为 JSONL 文件到导出目录",
                    onClick = {
                        deck?.push(
                            title = "导出日志",
                            subtitle = "导出为 JSONL 文件到导出目录。",
                            rows = listOf(EgCardRow(title = "EGBox 日志", subtitle = "导出全部已落盘记录")),
                            cancelText = "取消",
                            confirmText = "导出",
                            onConfirm = {
                                scope.launch {
                                    val raw = withContext(Dispatchers.IO) {
                                        runCatching { Egbox.logExport(ctx) }
                                            .getOrElse { JSONObject().put("ok", false).put("error", it.message ?: "异常").toString() }
                                    }
                                    val obj = runCatching { JSONObject(raw) }.getOrNull()
                                    val msg = if (obj?.optBoolean("ok") == true) {
                                        "日志已导出（${obj.optInt("count")} 条）：\n${obj.optString("path")}"
                                    } else {
                                        "导出失败：${obj?.optString("error")?.ifBlank { null } ?: raw}"
                                    }
                                    Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                                    onRefresh()
                                }
                            },
                        )
                    },
                )
                PrefArrow(
                    title = "清空日志",
                    summary = "删除本机全部 EGLC 分段记录，不可恢复",
                    onClick = {
                        deck?.push(
                            title = "清空日志？",
                            subtitle = "将删除本机全部 EGLC 分段记录，不可恢复。",
                            rows = listOf(EgCardRow(title = "EGBox 日志", subtitle = "清空后仅保留新写入记录")),
                            cancelText = "取消",
                            confirmText = "清空",
                            onConfirm = {
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        runCatching { Egbox.logClear(ctx) }.isSuccess
                                    }
                                    Toast.makeText(
                                        ctx,
                                        if (ok) "已清空全部日志" else "清空日志失败，请查看诊断日志",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    onRefresh()
                                }
                            },
                        )
                    },
                )
            }
        }

        // ------------------------------------------------------------ 设备与关于
        item { EgGroupTitle("设备与关于") }
        item {
            EgCardGroup {
                PrefValue("版本", version)
                PrefValue("设备", device?.optStr("model").orEmpty().ifBlank { "—" })
                PrefValue(
                    "Android",
                    buildString {
                        val name = device?.optStr("android").orEmpty()
                        val sdk = device?.optInt("sdk", 0) ?: 0
                        if (name.isNotBlank()) append(name)
                        if (sdk > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("API $sdk")
                        }
                        if (isEmpty()) append("—")
                    },
                )
                PrefInfo("数据前缀", snapshot?.optStr("prefix").orEmpty().ifBlank { "—" }, mono = true)
                PrefValue("许可证", "GPLv3")
                PrefValue("EGUI", "0.6.1")
                PrefValue("Miuix", "0.9.5")
                PrefValue("EGM", "0.4.0")
                PrefValue("EGK", "3.1.2")
                PrefValue("EGLC", "0.16.0")
                PrefArrow(
                    title = "重新加载快照",
                    summary = "立即刷新一次状态数据",
                    onClick = onRefresh,
                )
            }
        }

        item {
            Text(
                text = "EGBox 在上游 Termux 基础上修改而来，遵循 GPLv3 许可，修改部分随源码一并提供。\nsource: github.com/ElegantGeek/EGBox",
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
private fun ActionRow(
    title: String,
    summary: String,
    actionLabel: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    BasicComponent(
        title = title,
        summary = summary,
        enabled = enabled,
        endActions = {
            TextButton(
                text = actionLabel,
                enabled = enabled,
                onClick = onClick,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                minHeight = 36.dp,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )
}

private fun portText(port: Int): String = if (port > 0) port.toString() else "—"