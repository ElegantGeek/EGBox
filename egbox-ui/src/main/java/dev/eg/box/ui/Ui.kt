package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.eg.box.core.Egbox
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    return String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}

private val nsFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

/** 由 ns 时间戳换算本地时区 HH:mm:ss.SSS；<= 0 返回占位。 */
internal fun formatNs(ns: Long): String {
    if (ns <= 0L) return "—"
    return runCatching { nsFmt.format(Date(ns / 1_000_000L)) }.getOrDefault("—")
}

internal fun levelColor(level: String): Color = when (level.lowercase()) {
    "fatal" -> Color(0xFFD81E06)
    "error" -> Color(0xFFE5484D)
    "warn" -> Color(0xFFFFB21D)
    "debug" -> Color(0xFF8E8E93)
    "trace" -> Color(0xFF8E8E93)
    else -> Color(0xFF3482FF)
}

// ---------------------------------------------------------------------------
// 终端 / 权限跳转（唯一经 Egbox 门面）
// ---------------------------------------------------------------------------

internal fun launchTerminal(ctx: Context, command: String? = null) {
    runCatching {
        if (command == null) Egbox.openTerminal(ctx)
        else Egbox.openTerminal(ctx, command)
    }
}

internal fun openPermission(ctx: Context, target: String) {
    runCatching { Egbox.openPermissionPage(ctx, target) }
}

// ---------------------------------------------------------------------------
// 剪贴板
// ---------------------------------------------------------------------------

@Composable
internal fun rememberCopyFeedback(): Pair<(String) -> Unit, String?> {
    val clipboard = LocalClipboardManager.current
    var feedback by remember { mutableStateOf<String?>(null) }
    val copy: (String) -> Unit = copy@{ text ->
        if (text.isBlank()) return@copy
        clipboard.setText(AnnotatedString(text))
        feedback = "已复制"
    }
    return copy to feedback
}

// ---------------------------------------------------------------------------
// 共享小部件
// ---------------------------------------------------------------------------

/** 分组标题。 */
@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.subtitle,
            color = MiuixTheme.colorScheme.onBackgroundVariant,
        )
    }
}

/** 状态小圆点 + 文案。 */
@Composable
internal fun StatusPill(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    activeColor: Color = MiuixTheme.colorScheme.primary,
    inactiveColor: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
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
                .background(if (active) activeColor else inactiveColor),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = if (active) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/** 键值信息行。 */
@Composable
internal fun InfoRow(
    key: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = false,
    valueColor: Color = Color.Unspecified,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = key,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value.ifBlank { "—" },
            style = MiuixTheme.textStyles.body1.copy(
                fontFamily = if (mono) FontFamily.Monospace else null,
            ),
            color = valueColor,
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
        )
    }
}

/** 等宽字体日志行（可滚动容器内使用）。 */
@Composable
internal fun MonoText(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    Text(
        text = text,
        modifier = modifier,
        style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
        color = color,
        overflow = TextOverflow.Ellipsis,
    )
}

internal object UiDimens {
    val CardMargin = 12.dp
    val CardInside = 16.dp
}
