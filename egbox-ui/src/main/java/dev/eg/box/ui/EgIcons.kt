package dev.eg.box.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * 内置 Material 风格图标（24dp 视口、纯色填充，由 Icon 的 tint 着色）。
 *
 * egbox-ui 的编译期只有 Miuix 公共样式，不引用 miuix-icons-symbol 的 MiuixIcons，
 * 所以这里统一用矢量路径手写，保证与 Miuix `Icon` 组件观感一致。
 */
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
    internal val chevronRight: ImageVector = vectorIcon("M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z")
    internal val check: ImageVector = vectorIcon("M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z")
    internal val warning: ImageVector = vectorIcon(
        "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-2h2v2zm0-4h-2V7h2v6z",
    )
    internal val terminal: ImageVector = vectorIcon(
        "M20 4H4c-1.11 0-2 .9-2 2v12c0 1.1.89 2 2 2h16c1.1 0 2-.9 2-2V6c0-1.1-.89-2-2-2zm0 14H4V8h16v10zm-2-1h-6v-2h6v2zM7.5 17l-1.41-1.41L8.67 13l-2.59-2.59L7.5 9l4 4-4 4z",
    )
    internal val shield: ImageVector = vectorIcon(
        "M12 1L3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4zm-1 16l-4-4 1.41-1.41L11 14.17l6.59-6.59L19 9l-8 8z",
    )
    internal val copy: ImageVector = vectorIcon(
        "M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm0 16H8V7h11v14z",
    )
    internal val add: ImageVector = vectorIcon("M19 13h-6v6h-2v-6H5v-2h6V5h2v6h6v2z")
    internal val refresh: ImageVector = vectorIcon(
        "M17.65 6.35C16.2 4.9 14.21 4 12 4c-4.42 0-7.99 3.58-8 8s3.58 8 8 8c3.73 0 6.84-2.55 7.73-6h-2.08c-.82 2.33-3.04 4-5.65 4-3.31 0-6-2.69-6-6s2.69-6 6-6c1.66 0 3.14.69 4.22 1.78L13 11h7V4l-2.35 2.35z",
    )
    internal val play: ImageVector = vectorIcon("M8 5v14l11-7z")
    internal val login: ImageVector = vectorIcon(
        "M11 7L9.6 8.4l2.6 2.6H2v2h10.2l-2.6 2.6L11 17l5-5-5-5zm9 12h-8v2h8c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2h-8v2h8v14z",
    )
    internal val delete: ImageVector = vectorIcon(
        "M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12zM19 4h-3.5l-1-1h-5l-1 1H5v2h14V4z",
    )
    internal val install: ImageVector = vectorIcon("M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z")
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