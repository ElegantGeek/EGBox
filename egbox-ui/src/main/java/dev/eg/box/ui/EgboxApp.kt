package dev.eg.box.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgPopupDeckHost
import com.elegantgeek.egui.ext.EgPopupDeckState
import com.elegantgeek.egui.ext.EgPopupDeckStrings
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import com.elegantgeek.egui.ext.rememberEgPopupDeckState
import dev.eg.box.core.Egbox
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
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

    /** 宿主附加的返回拦截（如权限页）：返回 true 表示已处理。 */
    @Volatile
    var interceptBack: (() -> Boolean)? = null

    /** Type-erased helpers so the app module can handle the system back key without
     *  needing EgPopupDeckState on its compile classpath. */
    val canHandleBack: Boolean
        get() = state?.canHandleBack == true || interceptBack?.invoke() == true

    fun handleBack(): Boolean {
        if (state?.canHandleBack == true) return state!!.handleBack()
        return interceptBack?.invoke() == true
    }
}

/** 内置 Material 风格图标：egbox-ui 只声明 egui 坐标，不引入 miuix-icons，故用路径手写。 */
internal object EgIcons {
    internal val home: ImageVector = vectorIcon("M10 20v-6h4v6h5v-8h3L12 3 2 12h3v8z")
    internal val apps: ImageVector = vectorIcon(
        "M4 8h4V4H4v4zm6 12h4v-4h-4v4zm-6 0h4v-4H4v4zm0-6h4v-4H4v4zm6 0h4v-4h-4v4zm6-10v4h4V4h-4zm-6 12h4v-4h-4v4zm6-6h4V8h-4v4zm0 8h4v-4h-4v4z",
    )
    internal val article: ImageVector = vectorIcon(
        "M19 3H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2zm-5 14H7v-2h7v2zm3-4H7v-2h10v2zm0-4H7V7h10v2z",
    )
    internal val box: ImageVector = vectorIcon(
        "M12 2 2 7v10l10 5 10-5V7L12 2zm0 2.36 7.5 3.75L12 11.86 4.5 8.11 12 4.36zM4 9.96l7 3.5v6.79l-7-3.5V9.96zm16 0v6.79l-7 3.5v-6.79l7-3.5z",
    )
    internal val settings: ImageVector = vectorIcon(
        "M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58c.18-.14.23-.41.12-.61l-1.92-3.32c-.12-.22-.37-.29-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54c-.04-.24-.24-.41-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58c-.18.14-.23.41-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z",
    )
    internal val arrowBack: ImageVector = vectorIcon(
        "M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z",
    )
}

private fun vectorIcon(pathData: String): ImageVector =
    ImageVector.Builder(
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        addPath(
            PathParser().parsePathString(pathData).toNodes(),
            fill = SolidColor(Color.Black),
        )
    }.build()

private data class EgTab(val label: String, val icon: ImageVector)

private val TABS = listOf(
    EgTab("首页", EgIcons.home),
    EgTab("应用", EgIcons.apps),
    EgTab("日志", EgIcons.article),
    EgTab("容器", EgIcons.box),
    EgTab("设置", EgIcons.settings),
)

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

    // 权限页纳入返回键衔接：牌堆无卡时，系统返回先回到主界面。
    DisposableEffect(showPermissions) {
        EgboxDeckHolder.interceptBack = {
            if (showPermissions) {
                showPermissions = false
                true
            } else {
                false
            }
        }
        onDispose { EgboxDeckHolder.interceptBack = null }
    }

    LaunchedEffect(refreshTick) {
        while (true) {
            val raw = withContext(Dispatchers.IO) {
                runCatching { Egbox.snapshotJson(ctx) }.getOrNull()
            }
            snapshot = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            delay(1500)
        }
    }

    val controller = remember {
        ThemeController(
            colorSchemeMode = ColorSchemeMode.MonetSystem,
            keyColor = Color(0xFF36D167),
            colorSpec = ThemeColorSpec.Spec2021,
            paletteStyle = ThemePaletteStyle.TonalSpot,
        )
    }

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
                                    onOpenContainer = { tab = 3 },
                                    onOpenLogs = { tab = 2 },
                                    onOpenPermissions = { showPermissions = true },
                                )

                                1 -> AppsScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )

                                2 -> LogsScreen(ctx = ctx)

                                3 -> ContainerScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )

                                else -> SettingsScreen(
                                    snapshot = snapshot,
                                    ctx = ctx,
                                    onRefresh = { refreshTick++ },
                                )
                            }
                        }
                    }

                    if (!showPermissions) {
                        FloatingNavigationBar(
                            color = MiuixTheme.colorScheme.surfaceContainer,
                        ) {
                            TABS.forEachIndexed { index, item ->
                                FloatingNavigationBarItem(
                                    selected = tab == index,
                                    onClick = { tab = index },
                                    icon = item.icon,
                                    label = item.label,
                                )
                            }
                        }
                    }
                }

                EgPopupDeckHost(
                    state = deck,
                    strings = EgPopupDeckStrings(
                        add = "再叠一张",
                        closeTop = "关闭最上",
                        closeAll = "全部关闭",
                        collapse = "收起",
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
