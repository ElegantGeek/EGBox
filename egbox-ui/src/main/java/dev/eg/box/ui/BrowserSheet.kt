package dev.eg.box.ui

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceError
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 有头模式下的可视化登录弹层：WebView 载入容器内 noVNC 页面（127.0.0.1:6080）。 */
@Composable
internal fun BrowserSheet(
    ctx: Context,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    var state by remember { mutableStateOf("loading") } // loading | ok | error
    var urlReady by remember { mutableStateOf(false) }
    var webView by remember { mutableStateOf<WebView?>(null) }

    val loginUrl = "http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=scale"

    fun loadLogin(wv: WebView) = wv.loadUrl(loginUrl)

    fun switchToHeadless() {
        runCatching { Egbox.browserStop(ctx) }
        runCatching { Egbox.browserStartHeadless(ctx) }
        onRefresh()
    }

    fun close() = onDismiss()

    LaunchedEffect(Unit) {
        val deadline = System.currentTimeMillis() + 50_000L
        while (System.currentTimeMillis() < deadline) {
            val connected = withContext(Dispatchers.IO) { tcpReady(6080) }
            if (connected) {
                urlReady = true
                webView?.let { loadLogin(it) }
                return@LaunchedEffect
            }
            delay(500)
        }
        state = "error"
    }

    Dialog(
        onDismissRequest = { close() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { close() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainer)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Chromium 浏览器 · 登录",
                            style = MiuixTheme.textStyles.headline1,
                            color = colors.onSurfaceContainer,
                        )
                        Text(
                            text = "在下方页面中完成登录，完成后点底部按钮切回无头模式。",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    TextButton(text = "关闭", onClick = { close() })
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black),
                ) {
                    AndroidView(
                        factory = { c ->
                            WebView(c).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.loadsImagesAutomatically = true
                                settings.allowFileAccess = false
                                settings.mediaPlaybackRequiresUserGesture = false
                                setBackgroundColor(android.graphics.Color.BLACK)
                                webViewClient = object : WebViewClient() {
                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        state = "ok"
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        if (request?.isForMainFrame == true) state = "error"
                                    }
                                }
                                webView = this
                                if (urlReady) loadLogin(this)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        onRelease = { it.destroy(); webView = null },
                    )

                    if (state == "loading") {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "正在启动登录画面…",
                                style = MiuixTheme.textStyles.body2,
                                color = Color.White,
                            )
                        }
                    } else if (state == "error") {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(16.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = "无法连接登录画面，请确认浏览器已启动后重试。",
                                style = MiuixTheme.textStyles.body2,
                                color = Color.White,
                            )
                            TextButton(text = "重试", onClick = {
                                state = "loading"
                                webView?.let { loadLogin(it) }
                            })
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { switchToHeadless(); close() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("完成登录，切回无头")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = "停止浏览器",
                        onClick = {
                            runCatching { Egbox.browserStop(ctx) }
                            close()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "关闭",
                        onClick = { switchToHeadless(); close() },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun tcpReady(port: Int): Boolean = try {
    val s = java.net.Socket()
    s.connect(java.net.InetSocketAddress("127.0.0.1", port), 800)
    s.close()
    true
} catch (_: Throwable) { false }
