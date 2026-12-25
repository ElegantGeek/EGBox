@file:OptIn(ExperimentalScrollBarApi::class)

package dev.eg.box.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.VerticalScrollBar
import top.yukonga.miuix.kmp.basic.rememberScrollBarAdapter
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

// ---------------------------------------------------------------------------
// JSON 安全读取
// ---------------------------------------------------------------------------

internal fun JSONObject.optStr(key: String, def: String = ""): String =
    if (has(key) && !isNull(key)) optString(key, def) else def

internal fun JSONObject.optBool(key: String, def: Boolean = false): Boolean =
    if (has(key) && !isNull(key)) optBoolean(key, def) else def

internal fun JSONObject.optLong(key: String, def: Long = 0L): Long =
    if (has(key) && !isNull(key)) optLong(key, def) else def

internal fun JSONObject.optInt(key: String, def: Int = 0): Int =
    if (has(key) && !isNull(key)) optInt(key, def) else def

internal fun JSONObject.optArr(key: String): JSONArray =
    if (has(key) && !isNull(key)) optJSONArray(key) ?: JSONArray() else JSONArray()

internal fun JSONArray.optObj(i: Int): JSONObject? =
    if (i in 0 until length()) optJSONObject(i) else null

// ---------------------------------------------------------------------------
// 格式化
// ---------------------------------------------------------------------------

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 1024 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format(java.util.Locale.getDefault(), "%.1f %s", value, units[unit])
}

private val nsFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.getDefault())

/** 由 ns 时间戳换算本地时区 HH:mm:ss.SSS；<= 0 返回占位。 */
internal fun formatNs(ns: Long): String {
    if (ns <= 0L) return "—"
    return runCatching { nsFmt.format(java.util.Date(ns / 1_000_000L)) }.getOrDefault("—")
}

/**
 * 日志级别文字色：全部取自 Miuix 主题色板，不使用 error / 红色常量。
 * 级别越高越用主色强调，普通级别退为次级文字色。
 */
@Composable
internal fun levelTextColor(level: String): Color = when (level.lowercase()) {
    "fatal" -> MiuixTheme.colorScheme.primary
    "error" -> MiuixTheme.colorScheme.onSurfaceVariantActions
    "warn" -> MiuixTheme.colorScheme.onSurfaceSecondary
    "debug", "trace" -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    else -> MiuixTheme.colorScheme.onSurface
}

// ---------------------------------------------------------------------------
// Shell 入口 / 权限跳转（经 Egbox 门面）
// ---------------------------------------------------------------------------

internal fun launchTerminal(ctx: Context, command: String? = null) {
    runCatching {
        if (command == null) dev.eg.box.core.Egbox.openTerminal(ctx)
        else dev.eg.box.core.Egbox.openTerminal(ctx, command)
    }
}

internal fun openPermission(ctx: Context, target: String) {
    runCatching { dev.eg.box.core.Egbox.openPermissionPage(ctx, target) }
}

// ---------------------------------------------------------------------------
// 剪贴板
// ---------------------------------------------------------------------------

/** 复制并弹 Toast 反馈；空串直接忽略。 */
@Composable
internal fun rememberCopier(ctx: Context): (String) -> Unit {
    val clipboard = LocalClipboardManager.current
    val appCtx = ctx.applicationContext
    return remember(clipboard, appCtx) {
        copy@{ text: String ->
            if (text.isBlank()) return@copy
            clipboard.setText(AnnotatedString(text))
            runCatching { Toast.makeText(appCtx, "已复制", Toast.LENGTH_SHORT).show() }
        }
    }
}

// ---------------------------------------------------------------------------
// 间距 / 尺寸（对齐 demo：分组卡片左右 12dp、SmallTitle 28/8、卡片圆角 16dp）
// ---------------------------------------------------------------------------

internal object UiDimens {
    /** 分组卡片左右外边距（demo groupedCardItems：start/end 12dp）。 */
    val CardMargin = 12.dp

    /** 分组卡片圆角（demo cardSegmentSurface：16dp）。 */
    val CardRadius = 16.dp

    /** 卡片内边距（BasicComponentDefaults.InsideMargin：16dp）。 */
    val CardInside = 16.dp

    /** 悬浮导航栏底部为页面内容预留的额外高度（滚动到底时不遮挡最后一项）。 */
    val NavClearance = 88.dp
}

// ---------------------------------------------------------------------------
// 页面骨架：Scaffold + TopAppBar（可折叠大标题）+ LazyColumn + 滚动条 + 外溢阻尼
// 与 demo MainPage / SettingsPage 完全同构。
// ---------------------------------------------------------------------------

@Composable
internal fun EgPage(
    title: String,
    subtitle: String = "",
    actions: @Composable RowScope.() -> Unit = {},
    navigationIcon: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()
    val appBarState = scrollBehavior.state

    Scaffold(
        topBar = {
            TopAppBar(
                title = title,
                subtitle = subtitle,
                scrollBehavior = scrollBehavior,
                navigationIcon = navigationIcon,
                actions = actions,
            )
        },
    ) { innerPadding ->
        val contentPadding = egPageContentPadding(innerPadding)
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .scrollEndHaptic()
                    .overScrollVertical(onOffsetChanged = { appBarState.overscrollOffset = it })
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                overscrollEffect = null,
                contentPadding = contentPadding,
            ) {
                content()
            }
            VerticalScrollBar(
                adapter = rememberScrollBarAdapter(listState),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
                trackPadding = contentPadding,
                topAppBarScrollBehavior = scrollBehavior,
            )
        }
    }
}

/** 在 Scaffold innerPadding（已含系统导航栏 inset）之上，为底部悬浮导航栏再留出滚动余量。 */
@Composable
private fun egPageContentPadding(innerPadding: PaddingValues): PaddingValues {
    val extraBottom = UiDimens.NavClearance
    return remember(innerPadding, extraBottom) {
        object : PaddingValues {
            override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
                innerPadding.calculateLeftPadding(layoutDirection)

            override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
                innerPadding.calculateRightPadding(layoutDirection)

            override fun calculateTopPadding(): Dp = innerPadding.calculateTopPadding()

            override fun calculateBottomPadding(): Dp =
                innerPadding.calculateBottomPadding() + extraBottom
        }
    }
}

// ---------------------------------------------------------------------------
// 分组标题 / 分组卡片（复刻 demo GroupedCardItems 观感：surfaceContainer、16dp 圆角、行连体）
// ---------------------------------------------------------------------------

/** 分组小标题：Miuix SmallTitle，默认内边距 (28, 8) 与行内文字 12+16 对齐。 */
@Composable
internal fun EgGroupTitle(text: String, modifier: Modifier = Modifier) {
    SmallTitle(text = text, modifier = modifier.fillMaxWidth())
}

/** 一组连体设置行：整组落在 surfaceContainer 的 16dp 圆角 squircle 卡片上。 */
@Composable
internal fun EgCardGroup(
    modifier: Modifier = Modifier,
    bottomSpacing: Dp = 12.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    CompositionLocalProvider(LocalContentColor provides colors.onSurfaceContainer) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .padding(start = UiDimens.CardMargin, end = UiDimens.CardMargin, bottom = bottomSpacing)
                .squircleSurface(colors.surfaceContainer, UiDimens.CardRadius),
            content = content,
        )
    }
}

// ---------------------------------------------------------------------------
// 设置行（复刻 miuix-preference 的 SwitchPreference / ArrowPreference 观感）
// ---------------------------------------------------------------------------

/** 开关行：整行可点，右侧 Miuix Switch。 */
@Composable
internal fun PrefSwitch(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val currentOnChange by rememberUpdatedState(onCheckedChange)
    val currentChecked by rememberUpdatedState(checked)
    val currentEnabled by rememberUpdatedState(enabled)
    BasicComponent(
        modifier = modifier,
        title = title,
        summary = summary,
        onClick = { if (currentEnabled) currentOnChange(!currentChecked) },
        role = Role.Switch,
        enabled = enabled,
        endActions = {
            Switch(
                checked = checked,
                onCheckedChange = { if (currentEnabled) currentOnChange(it) },
                enabled = enabled,
            )
        },
    )
}

/** 跳转行：标题 + 可选摘要 + 可选值 + 右侧箭头。 */
@Composable
internal fun PrefArrow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    value: String? = null,
    enabled: Boolean = true,
    endContent: (@Composable () -> Unit)? = null,
) {
    BasicComponent(
        modifier = modifier,
        title = title,
        summary = summary,
        onClick = onClick,
        enabled = enabled,
        endActions = {
            if (endContent != null) {
                Box(Modifier.align(Alignment.CenterVertically).padding(end = 6.dp)) { endContent() }
            }
            if (!value.isNullOrBlank()) {
                Text(
                    text = value,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.align(Alignment.CenterVertically).padding(end = 6.dp),
                )
            }
            ChevronIcon(
                enabled = enabled,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )
}

/** 键值行：左侧标题、右侧值（单行省略）。 */
@Composable
internal fun PrefValue(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    valueColor: Color = Color.Unspecified,
) {
    BasicComponent(
        modifier = modifier,
        title = title,
        endActions = {
            Text(
                text = value.ifBlank { "—" },
                style = MiuixTheme.textStyles.body1.copy(
                    fontFamily = if (mono) FontFamily.Monospace else null,
                ),
                color = if (valueColor == Color.Unspecified) {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                } else {
                    valueColor
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )
}

/** 两行信息行：标题在上、摘要在下（长文本/端点/提示词用，支持等宽摘要）。 */
@Composable
internal fun PrefInfo(
    title: String,
    summary: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
) {
    BasicComponent(modifier = modifier) {
        Text(
            text = title,
            fontSize = MiuixTheme.textStyles.headline1.fontSize,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onBackground,
        )
        Text(
            text = summary.ifBlank { "—" },
            style = MiuixTheme.textStyles.body2.copy(
                fontFamily = if (mono) FontFamily.Monospace else null,
            ),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 自定义内容列里的紧凑键值行（在已带 16dp 内边距的 Column 中使用）。 */
@Composable
internal fun InfoLine(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    valueColor: Color = Color.Unspecified,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.weight(1f).padding(start = 12.dp))
        Text(
            text = value.ifBlank { "—" },
            style = MiuixTheme.textStyles.body1.copy(
                fontFamily = if (mono) FontFamily.Monospace else null,
            ),
            color = if (valueColor == Color.Unspecified) MiuixTheme.colorScheme.onSurface else valueColor,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// ---------------------------------------------------------------------------
// 通用小部件
// ---------------------------------------------------------------------------

/** 状态小圆点 + 文案；颜色全部来自主题色板。 */
@Composable
internal fun StatusPill(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(
                    if (active) MiuixTheme.colorScheme.primary
                    else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.5f),
                ),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = if (active) MiuixTheme.colorScheme.onSurface
            else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}

/** 右向箭头（ArrowPreference 同款色调）。 */
@Composable
internal fun ChevronIcon(
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = EgIcons.chevronRight,
        contentDescription = null,
        modifier = modifier.size(20.dp),
        tint = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantActions
        else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
    )
}

/** 分选胶囊（筛选 / 单选选项），选中态用 primaryContainer。 */
@Composable
internal fun SegChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TextButton(
        text = label,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        colors = ButtonDefaults.textButtonColors(
            color = if (selected) MiuixTheme.colorScheme.primaryContainer
            else MiuixTheme.colorScheme.surfaceContainerHigh,
            textColor = if (selected) MiuixTheme.colorScheme.onPrimaryContainer
            else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        ),
    )
}

/** 等宽字体文本（日志 / 命令）。 */
@Composable
internal fun MonoText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    Text(
        text = text,
        modifier = modifier,
        style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
        color = color,
        maxLines = maxLines,
        overflow = overflow,
    )
}

/** 页面右上角顶栏动作按钮的统一外观（TextButton 紧凑尺寸）。 */
@Composable
internal fun TopBarTextAction(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TextButton(
        text = text,
        onClick = onClick,
        enabled = enabled,
        insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        minHeight = 36.dp,
    )
}