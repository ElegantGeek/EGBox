package dev.eg.box.ui

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.WindowInsetsController
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.elegantgeek.egui.ext.EgPopupDeckHost
import com.elegantgeek.egui.ext.EgPopupDeckStrings
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import com.elegantgeek.egui.ext.rememberEgPopupDeckState
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle

private val TABS = listOf(
    EgTab("首页", EgIcons.home),
    EgTab("应用", EgIcons.apps),
    EgTab("日志", EgIcons.article),
    EgTab("容器", EgIcons.box),
    EgTab("设置", EgIcons.settings),
)

/** EGBox 主题种子色：与 demo 默认绿色一致（Monet 派生，不出现任何红色常量）。 */
private val EGBoxSeedColor = Color(0xFF36D167)

private const val TAB_HOME = 0
private const val TAB_APPS = 1
private const val TAB_LOGS = 2
private const val TAB_CONTAINER = 3
private const val TAB_SETTINGS = 4

/**
 * EGBox 界面层唯一入口。app 模块的 EgboxMainActivity 直接：setContent { EgboxApp() }。
 *
 * 结构对齐 EGUI demo：
 * - MiuixTheme(ThemeController) 包裹整棵 UI 树；偏好经 [LocalEgUiPrefs] 下发；
 * - 页面各自持有 Miuix Scaffold + TopAppBar(可折叠大标题) + LazyColumn + VerticalScrollBar；
 * - 悬浮导航栏浮在页面之上（Box 叠加），可左右拖动并吸附三档停靠点；
 * - 根级只建一份 [EgPopupDeckState]，经 [LocalEgPopupDeck] 提供给各页面 push 确认卡；
 * - 状态经 [Egbox.snapshotJson] 每 1500ms 轮询一次，操作后调 [refreshTick] 立即刷新；
 * - 所有业务调用只走 [Egbox] 门面，UI 不碰 HTTP / 文件 / 配置解析。
 */
@Composable
fun EgboxApp() {
    val ctx = LocalContext.current
    val deck = rememberEgPopupDeckState()
    val prefs = remember(ctx) { EgUiPrefs(ctx) }

    var snapshot by remember { mutableStateOf<JSONObject?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var tab by remember { mutableIntStateOf(TAB_HOME) }
    var showPermissions by remember { mutableStateOf(false) }
    val refresh: () -> Unit = { refreshTick++ }

    // 直接在组合作用域读取 deck.canHandleBack（底层为 SnapshotState 订阅）：
    // 牌堆弹卡/收起状态变化即刻重组 BackHandler 的 enabled，避免返回键穿透弹层退出应用。
    val backEnabled = deck.canHandleBack || showPermissions || tab != TAB_HOME
    BackHandler(enabled = backEnabled) {
        when {
            deck.canHandleBack -> deck.handleBack()
            showPermissions -> showPermissions = false
            tab != TAB_HOME -> tab = TAB_HOME
        }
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

    // 主题：默认跟随系统；关闭后按用户开关固定浅色 / 深色，色板仍由绿色种子派生。
    val systemDark = isSystemInDarkTheme()
    val followSystem = prefs.followSystem
    val manualDark = prefs.darkMode
    val resolvedDark = if (followSystem) systemDark else manualDark

    // 应用内手动切深色时，同步状态栏 / 导航栏图标深浅（跟随系统时与系统保持一致）。
    SideEffect {
        val window = (ctx as? Activity)?.window ?: return@SideEffect
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(
                if (resolvedDark) 0 else lightBars,
                lightBars,
            )
        } else {
            @Suppress("DEPRECATION")
            var flags = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            val lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            flags = if (resolvedDark) flags and lightFlags.inv() else flags or lightFlags
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }
    val controller = remember(followSystem, manualDark, systemDark) {
        when {
            followSystem -> ThemeController(
                colorSchemeMode = ColorSchemeMode.MonetSystem,
                keyColor = EGBoxSeedColor,
                colorSpec = ThemeColorSpec.Spec2021,
                paletteStyle = ThemePaletteStyle.TonalSpot,
            )

            manualDark -> ThemeController(
                colorSchemeMode = ColorSchemeMode.MonetDark,
                keyColor = EGBoxSeedColor,
                colorSpec = ThemeColorSpec.Spec2021,
                paletteStyle = ThemePaletteStyle.TonalSpot,
                isDark = true,
            )

            else -> ThemeController(
                colorSchemeMode = ColorSchemeMode.MonetLight,
                keyColor = EGBoxSeedColor,
                colorSpec = ThemeColorSpec.Spec2021,
                paletteStyle = ThemePaletteStyle.TonalSpot,
                isDark = false,
            )
        }
    }

    MiuixTheme(controller = controller) {
        CompositionLocalProvider(
            LocalEgPopupDeck provides deck,
            LocalEgUiPrefs provides prefs,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MiuixTheme.colorScheme.surface),
            ) {
                when {
                    showPermissions -> PermissionsScreen(
                        snapshot = snapshot,
                        ctx = ctx,
                        onBack = { showPermissions = false },
                    )

                    else -> when (tab) {
                        TAB_HOME -> HomeScreen(
                            snapshot = snapshot,
                            ctx = ctx,
                            onRefresh = refresh,
                            onOpenApps = { tab = TAB_APPS },
                            onOpenLogs = { tab = TAB_LOGS },
                            onOpenContainer = { tab = TAB_CONTAINER },
                            onOpenPermissions = { showPermissions = true },
                        )

                        TAB_APPS -> AppsScreen(
                            snapshot = snapshot,
                            ctx = ctx,
                            onRefresh = refresh,
                        )

                        TAB_LOGS -> LogsScreen(ctx = ctx)

                        TAB_CONTAINER -> ContainerScreen(
                            snapshot = snapshot,
                            ctx = ctx,
                            onRefresh = refresh,
                            onOpenLogs = { tab = TAB_LOGS },
                        )

                        else -> SettingsScreen(
                            snapshot = snapshot,
                            ctx = ctx,
                            onRefresh = refresh,
                            onOpenPermissions = { showPermissions = true },
                            onOpenContainer = { tab = TAB_CONTAINER },
                            onOpenLogs = { tab = TAB_LOGS },
                        )
                    }
                }

                if (!showPermissions) {
                    EgFloatingNavBar(
                        current = tab,
                        tabs = TABS,
                        onSelect = { tab = it },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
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