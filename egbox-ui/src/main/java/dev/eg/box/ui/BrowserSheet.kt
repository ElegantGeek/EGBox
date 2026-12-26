package dev.eg.box.ui

import android.content.Context
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.eg.box.core.EgLog
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 有头模式下的可视化登录弹层：WebView 载入容器内 noVNC 页面（127.0.0.1:6080）。
 *
 * 启动有头浏览器是阻塞等待真实结果的（`browserStartHeadedSync`）：
 * 成功 → 载入 noVNC；失败（缺包 / Xvfb 起不来 / x11vnc / websockify / Chromium 退出等）
 * → 立即把脚本 stderr 里的真实原因显示出来，并给「重试」，绝不无限转圈。
 *
 * [openUrl] 非空时（PTY 面板的授权链接），有头启动后会在容器内 Chromium 里新建标签打开该链接，
 * noVNC 画面随之显示授权页面；PTY 会话由调用方保持，关闭本弹层即回到原登录面板。
 */
@Composable
internal fun BrowserSheet(
    ctx: Context,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    openUrl: String? = null,
) {
    val colors = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()
    val copier = rememberCopier(ctx)

    // starting: 正在启动容器内有头浏览器（Xvfb + x11vnc + websockify + Chromium）
    // loading : noVNC 页面加载中
    // ok      : noVNC 页面已加载
    // error   : 启动失败（errorKind=start）或页面加载失败（errorKind=page）
    var phase by remember { mutableStateOf("starting") }
    var errorKind by remember { mutableStateOf("start") }
    var errorText by remember { mutableStateOf("") }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var retryTick by remember { mutableIntStateOf(0) }
    var pendingLoad by remember { mutableStateOf(false) }

    val loginUrl = "http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=scale"

    fun fail(kind: String, text: String) {
        errorKind = kind
        errorText = text
        phase = "error"
    }

    fun switchToHeadless() {
        runCatching { Egbox.browserStop(ctx) }
        runCatching { Egbox.browserStartHeadless(ctx) }
        onRefresh()
    }

    // 1) 启动有头浏览器（阻塞在 IO 线程，失败原因来自浏览器脚本 stderr，不靠猜）
    LaunchedEffect(retryTick) {
        phase = "starting"
        errorText = ""
        errorKind = "start"
        pendingLoad = false
        val res = withContext(Dispatchers.IO) {
            runCatching { Egbox.browserStartHeadedSync(ctx) }.getOrElse {
                JSONObject().put("ok", false)
                    .put("error", "启动有头浏览器异常：${it.message ?: it.javaClass.simpleName}")
            }
        }
        if (!res.optBoolean("ok", false)) {
            val why = res.optString("error", "").ifBlank { "有头浏览器启动失败（未返回具体原因）" }
            EgLog.event(ctx, "browser.sheet", "fail", "有头启动失败：${why.take(300)}", null)
            fail("start", why)
            return@LaunchedEffect
        }
        // 授权链接：在有头 Chromium 里打开（新建标签，noVNC 画面随 Xvfb 显示）
        if (!openUrl.isNullOrBlank()) {
            val nav = withContext(Dispatchers.IO) {
                runCatching { Egbox.browserOpenUrl(openUrl, true) }.getOrNull()
            }
            val navErr = nav?.optString("error", "").orEmpty()
            if (nav == null || !nav.optBoolean("ok", false)) {
                EgLog.event(ctx, "browser.sheet", "fail", "有头浏览器打开授权链接失败：${navErr.take(200)}", null)
                // 导航失败不拦截：仍打开 noVNC 画面，用户可手动在画面里输入链接
            }
        }
        EgLog.event(ctx, "browser.sheet", "end", "有头浏览器已就绪，开始加载 noVNC 页面", null)
        phase = "loading"
        pendingLoad = true
    }

    // 2) WebView 就绪后载入 noVNC 页面（兼容 WebView 晚于启动完成创建的情况）
    LaunchedEffect(pendingLoad, webView) {
        val wv = webView
        if (pendingLoad && wv != null) {
            pendingLoad = false
            wv.loadUrl(loginUrl)
        }
    }

    // 3) 页面加载超时兜底：不无限转圈
    LaunchedEffect(phase, pendingLoad) {
        if (phase != "loading" || pendingLoad) return@LaunchedEffect
        delay(30_000)
        if (phase == "loading") {
            fail("page", "noVNC 页面 30 秒内未加载完成：http://127.0.0.1:6080 无响应（容器内 websockify 可能已退出）。")
        }
    }

    // 4) 页面重试前先查浏览器是否还活着：进程退出就重新走启动流程，避免无效重载
    fun retry() {
        if (errorKind == "start") {
            retryTick += 1
            return
        }
        scope.launch {
            val st = withContext(Dispatchers.IO) { runCatching { Egbox.browserStatus(ctx) }.getOrNull() }
            val alive = st != null &&
                st.optString("mode", "") == "headed" &&
                st.optBoolean("cdpReady", false)
            if (!alive) {
                retryTick += 1
            } else {
                phase = "loading"
                pendingLoad = true
            }
        }
    }

    fun close() = onDismiss()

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
                                        if (phase == "loading") phase = "ok"
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val desc = error?.description?.toString()?.ifBlank { "未知错误" } ?: "未知错误"
                                            val code = error?.errorCode ?: 0
                                            val u = request?.url?.toString().orEmpty()
                                            fail(
                                                "page",
                                                "WebView 加载 $loginUrl 失败：$desc（错误码 $code${if (u.isNotBlank()) "，请求 $u" else ""}）。容器内 noVNC（127.0.0.1:6080）可能未启动或已退出。"
                                            )
                                        }
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        errorResponse: WebResourceResponse?,
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            val status = errorResponse?.statusCode ?: 0
                                            if (status >= 400) {
                                                fail(
                                                    "page",
                                                    "noVNC 页面返回 HTTP $status：${request?.url}（127.0.0.1:6080 有响应但页面不可用，可尝试重试或重新安装 Chromium）。"
                                                )
                                            }
                                        }
                                    }
                                }
                                webView = this
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        onRelease = { it.destroy(); webView = null },
                    )

                    if (phase == "starting") {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator()
                                Text(
                                    text = "正在启动登录画面（Xvfb + x11vnc + noVNC + Chromium）…",
                                    style = MiuixTheme.textStyles.body2,
                                    color = Color.White,
                                )
                            }
                        }
                    } else if (phase == "loading") {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "正在加载登录画面…",
                                style = MiuixTheme.textStyles.body2,
                                color = Color.White,
                            )
                        }
                    } else if (phase == "error") {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val title = if (errorKind == "start") "有头浏览器启动失败" else "登录画面加载失败"
                            Text(
                                text = title,
                                style = MiuixTheme.textStyles.headline2,
                                color = Color.White,
                            )
                            Text(
                                text = errorText,
                                style = MiuixTheme.textStyles.body2,
                                color = Color(0xFFFFCCCC),
                                modifier = Modifier.padding(top = 8.dp),
                            )
                            Row(
                                modifier = Modifier.padding(top = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextButton(text = "重试", onClick = { retry() })
                                TextButton(
                                    text = "复制原因",
                                    onClick = { copier(errorText) },
                                )
                            }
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
                            onRefresh()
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