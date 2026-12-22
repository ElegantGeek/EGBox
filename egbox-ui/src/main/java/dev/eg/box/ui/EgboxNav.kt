package dev.eg.box.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem

/** 底部导航项：图标 + 文案。 */
internal data class EgTab(val label: String, val icon: ImageVector)

/**
 * Miuix 原生可拖动悬浮导航栏 [GlassNavigationBar]：
 * 按下/横向拖动时指示器跟随手指，松手才回调 onSelect；
 * 不传 backdrop 时使用主题 surfaceContainer 纯色胶囊，保留 Miuix 的悬浮边距与底部安全区。
 */
@Composable
internal fun EgFloatingNavBar(
    current: Int,
    tabs: List<EgTab>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = remember(tabs) {
        tabs.map { GlassNavigationItem(icon = it.icon, label = it.label) }
    }
    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        GlassNavigationBar(
            items = items,
            selectedIndex = current,
            onSelect = onSelect,
            backdrop = null,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}
