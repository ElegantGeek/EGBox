package dev.eg.box.ui

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 纯前端偏好（主题）。
 *
 * 只落在 UI 进程的 SharedPreferences，不触碰 egbox-core 的状态文件；与容器/桥服务等
 * 真实状态无关。所有写入都会立刻更新 Compose 状态并触发重组。
 */
@Stable
internal class EgUiPrefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("egbox_ui", Context.MODE_PRIVATE)

    /** 是否跟随系统深色模式。 */
    var followSystem by mutableStateOf(sp.getBoolean("follow_system", true))
        private set

    /** 手动深色模式（仅当不跟随系统时生效）。 */
    var darkMode by mutableStateOf(sp.getBoolean("dark_mode", false))
        private set

    fun updateFollowSystem(value: Boolean) {
        followSystem = value
        sp.edit().putBoolean("follow_system", value).apply()
    }

    fun updateDarkMode(value: Boolean) {
        darkMode = value
        sp.edit().putBoolean("dark_mode", value).apply()
    }
}

internal val LocalEgUiPrefs = compositionLocalOf<EgUiPrefs> {
    error("LocalEgUiPrefs 只能在 EgboxApp 的 MiuixTheme 内使用")
}