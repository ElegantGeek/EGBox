package dev.eg.box.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgPopupDeckHost
import com.elegantgeek.egui.ext.EgPopupDeckState
import com.elegantgeek.egui.ext.EgPopupDeckStrings
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import com.elegantgeek.egui.ext.rememberEgPopupDeckState
import dev.eg.box.core.Egbox
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 牌堆状态槽位：根 Composable 持有一次，app 层的 BackHandler 通过它把系统返回键
 * 交给 EGUI 牌堆（先收起展开、再关顶卡，无卡返回 false 交还系统）。
 */
object EgboxDeckHolder {
    @Volatile
    var state: EgPopupDeckState? = null

    /** Type-erased helpers so the app module can handle the system back key without
     *  needing EgPopupDeckState on its compile classpath. */
    val canHandleBack: Boolean get() = state?.canHandleBack == true
    fun handleBack(): Boolean = state?.handleBack() ?: false
}

private val TABS = listOf("首页", "应用", "容器", "日志", "设置")

/**
 * EGBox 界面层唯一入口。app 模块的 EgboxMainActivity 直接：setContent { EgboxApp() }。
 *
 * - 根级只建一份 [EgPopupDeckState]，经 [LocalEgPopupDeck] 提供给各页面 push 确认卡；
 * - 状态经 [Egbox.snapshotJson] 每 1500ms 轮询一次，操作后调 [refreshTick] 立即刷新；
 * - 所有业务调用只走 [Egbox] 门面，UI 不碰 HTTP / 文件 / 配置解析。
 */
@Composable
fun EgboxApp() {
    val ctx = LocalContext.current
    val deck = rememberEgPopupDeckState()

    DisposableEffect(deck) {
        EgboxDeckHolder.state = deck
        onDispose { EgboxDeckHolder.state = null }
    }

    var snapshot by remember { mutableStateOf<JSONObject?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(0) }
    var showPermissions by remember { mutableStateOf(false) }

    LaunchedEffect(refreshTick) {
        while (true) {
            val raw = withContext(Dispatchers.IO) {
                runCatching { Egbox.snapshotJson(ctx) }.getOrNull()
            }
            snapshot = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            delay(1500)
        }
    }

    val controller = remember { ThemeController() }

    MiuixTheme(controller = controller) {
        CompositionLocalProvider(LocalEgPopupDeck provides deck) {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) {
                        when {
                            showPermissions -> PermissionsScreen(
                                snapshot = snapshot,
                                ctx = ctx,
                                onBack = { showPermissions = false },
                            )

                            else -> when (tab) {
                                0 -> HomeScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                    onOpenApps = { tab = 1 },
                                    onOpenContainer = { tab = 2 },
                                    onOpenLogs = { tab = 3 },
                                    onOpenPermissions = { showPermissions = true },
                                )

                                1 -> AppsScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )

                                2 -> ContainerScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )

                                3 -> LogsScreen(ctx = ctx)
                                else -> SettingsScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )
                            }
                        }
                    }
                    if (!showPermissions) {
                        BottomBar(
                            selected = tab,
                            onSelect = { tab = it },
                        )
                    }
                }

                EgPopupDeckHost(
                    state = deck,
                    strings = EgPopupDeckStrings(
                        add = "再叠一张",
                        closeTop = "关闭最上",
                        closeAll = "全部关闭",
                        hiddenHint = "牌堆已收起 · 点击空白恢复",
                        countLabel = { badge, title, total ->
                            "牌堆 $total 张 · 顶卡 ${badge ?: title ?: "#$total"}"
                        },
                    ),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun BottomBar(selected: Int, onSelect: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TABS.forEachIndexed { index, label ->
                val isSelected = index == selected
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = 4.dp)
                        .clickable { onSelect(index) },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        textAlign = TextAlign.Center,
                        style = MiuixTheme.textStyles.body1,
                        color = if (isSelected) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                    )
                }
            }
        }
    }
}
