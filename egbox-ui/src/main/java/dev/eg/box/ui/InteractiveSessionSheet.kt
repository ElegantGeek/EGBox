package dev.eg.box.ui

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.system.Os
import android.system.OsConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.eg.box.core.EgLog
import dev.eg.box.core.Egbox
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** App 内嵌 PTY 交互面板的启动参数。 */
internal data class PtySheetRequest(
    val appId: String,
    val appName: String,
    val innerCommand: String,
    val isLogin: Boolean,
)

/**
 * App 内嵌的交互会话面板（登录 / 运行共用）。
 *
 * 弹层机制与扫码弹窗一致，使用独立 Dialog 窗口渲染于底层牌堆之上：
 * 面板内的滑动查看历史输出不会被牌堆手势抢走，触摸也不会穿透到底层页面。
 *
 * 会话进程在 DisposableEffect 退出时整组回收（SIGKILL 整个进程组 + finishIfRunning）。
 */
@Composable
internal fun InteractiveSessionSheet(
    request: PtySheetRequest,
    onDismiss: () -> Unit,
    onLoginStateChanged: () -> Unit,
    onOpenInContainerBrowser: (String) -> Unit = {},
) {
    val ctx = LocalContext.current.applicationContext
    val colors = MiuixTheme.colorScheme

    var session by remember(request) { mutableStateOf<TerminalSession?>(null) }
    var finished by remember(request) { mutableStateOf(false) }
    var exitCode by remember(request) { mutableIntStateOf(-1) }
    var markedLoggedIn by remember(request) { mutableStateOf(false) }
    var detectedUrl by remember(request) { mutableStateOf("") }
    var textSizeSp by remember { mutableIntStateOf(14) }
    var ctrlActive by remember { mutableStateOf(false) }
    var restartTick by remember { mutableIntStateOf(0) }

    val inputState = rememberTextFieldState("")
    val viewHolder = remember { mutableStateOf<TerminalView?>(null) }
    val pidHolder = remember { intArrayOf(-1) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val copier = rememberCopier(ctx)

    fun terminateSessionTree(target: TerminalSession?) {
        target ?: return
        val ownPid = runCatching { target.pid }.getOrDefault(-1)
        val pid = if (ownPid > 0) ownPid else pidHolder[0].takeIf { it > 0 } ?: -1
        if (pid > 0) runCatching { Os.kill(-pid, OsConstants.SIGKILL) }
        runCatching { target.finishIfRunning() }
    }

    fun closeSheet() {
        terminateSessionTree(session)
        session = null
        onDismiss()
    }

    // 关键：TerminalSession 只在有新输出时回调 onTextChanged，真正触发 TerminalView 重绘的是
    // onScreenUpdated()（Termux 原版在 TermuxTerminalSessionActivityClient.onTextChanged 里调用）。
    // 之前这里是空实现，导致会话画面冻结在首次绘制，按键已写入 pty 但界面看起来毫无反应。
    fun requestRedraw() {
        val v = viewHolder.value ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            v.onScreenUpdated()
        } else {
            mainHandler.post { viewHolder.value?.onScreenUpdated() }
        }
    }

    val sessionClient = remember(request) {
        object : TerminalSessionClient {
            override fun onTextChanged(changedSession: TerminalSession) {
                requestRedraw()
            }
            override fun onTitleChanged(changedSession: TerminalSession) {}
            override fun onSessionFinished(finishedSession: TerminalSession) {
                mainHandler.post {
                    val code = runCatching { finishedSession.exitStatus }.getOrDefault(-1)
                    finished = true
                    exitCode = code
                    viewHolder.value?.onScreenUpdated()
                    if (request.isLogin && code == 0 && !markedLoggedIn) {
                        markedLoggedIn = true
                        runCatching { Egbox.markAppLoggedIn(ctx, request.appId, true) }
                        onLoginStateChanged()
                    }
                }
            }
            override fun onCopyTextToClipboard(session: TerminalSession, text: String) {}
            override fun onPasteTextFromClipboard(session: TerminalSession?) {
                val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val pasted = clip?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(ctx)
                    ?.toString()
                    .orEmpty()
                if (pasted.isNotEmpty()) {
                    val bytes = pasted.toByteArray(Charsets.UTF_8)
                    session?.write(bytes, 0, bytes.size)
                }
            }
            override fun onBell(session: TerminalSession) { requestRedraw() }
            override fun onColorsChanged(session: TerminalSession) { requestRedraw() }
            override fun onTerminalCursorStateChange(state: Boolean) {}
            override fun setTerminalShellPid(session: TerminalSession, pid: Int) {
                pidHolder[0] = pid
            }
            override fun getTerminalCursorStyle(): Int? = null
            override fun logError(tag: String, message: String) {}
            override fun logWarn(tag: String, message: String) {}
            override fun logInfo(tag: String, message: String) {}
            override fun logDebug(tag: String, message: String) {}
            override fun logVerbose(tag: String, message: String) {}
            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
            override fun logStackTrace(tag: String, e: Exception) {}
            override fun hasLogLevelDebug(): Boolean = false
            override fun hasLogLevelVerbose(): Boolean = false
        }
    }

    val viewClient = remember(request) {
        object : TerminalViewClient {
            override fun onScale(scale: Float): Float = 1.0f
            override fun onSingleTapUp(e: MotionEvent) {
                viewHolder.value?.requestFocus()
                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(viewHolder.value, InputMethodManager.SHOW_IMPLICIT)
            }
            override fun shouldBackButtonBeMappedToEscape() = false
            override fun shouldEnforceCharBasedInput() = false
            override fun shouldUseCtrlSpaceWorkaround() = false
            override fun isTerminalViewSelected() = true
            override fun copyModeChanged(b: Boolean) {}
            override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
            override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
            override fun onLongPress(event: MotionEvent) = false
            override fun readControlKey() = ctrlActive
            override fun readAltKey() = false
            override fun readShiftKey() = false
            override fun readFnKey() = false
            override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false
            override fun onEmulatorSet() { requestRedraw() }
            override fun logError(tag: String, message: String) {}
            override fun logWarn(tag: String, message: String) {}
            override fun logInfo(tag: String, message: String) {}
            override fun logDebug(tag: String, message: String) {}
            override fun logVerbose(tag: String, message: String) {}
            override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
            override fun logStackTrace(tag: String, e: Exception) {}
        }
    }

    // 构建启动规格并创建会话；会话创建不 fork 子进程，fork 由视图 attachSession 后的 updateSize 触发。
    LaunchedEffect(request, restartTick) {
        val launch = runCatching { Egbox.buildContainerPtyLaunch(ctx, request.innerCommand) }.getOrNull()
        if (launch != null) {
            val s = TerminalSession(
                launch.shellPath,
                launch.cwd,
                launch.args,
                launch.env,
                1000,
                sessionClient,
            )
            session = s
        }
    }

    // 退出时整组回收会话。
    DisposableEffect(session) {
        val ownedSession = session
        onDispose { terminateSessionTree(ownedSession) }
    }

    // 轮询输出文本，识别最新授权链接。
    LaunchedEffect(session) {
        while (isActive) {
            val text = runCatching { session?.emulator?.screen?.getTranscriptText() }.getOrNull().orEmpty()
            detectedUrl = PtyLinkParser.pickLatestAuthUrl(text)
            delay(800)
        }
    }

    fun writeRaw(data: ByteArray) {
        val active = session
        if (active == null) {
            EgLog.event(ctx, "input.write.skip", "none", "会话尚未就绪，丢弃 ${data.size} 字节", null)
            return
        }
        active.write(data, 0, data.size)
        EgLog.event(ctx, "input.write.raw", "none", "写入 ${data.size} 字节（ctrl=$ctrlActive）", null)
        viewHolder.value?.requestFocus()
    }

    // Ctrl 开关：打开后下一个可打印字符按控制码发送（c→0x03、[→ESC 等）并复位。
    fun applyCtrlIfNeeded(text: String): String {
        if (!ctrlActive) return text
        ctrlActive = false
        if (text.isEmpty()) return text
        val c = text[0]
        val mapped: Char = when {
            c in 'a'..'z' -> (c.code - 96).toChar()
            c == '@' || c == ' ' || c == '`' -> '\u0000'
            c in '['..'_' -> (c.code - 64).toChar()
            c == '?' -> '\u007f'
            else -> c
        }
        return if (mapped == c) text else mapped + text.substring(1)
    }

    fun writeText(text: String) {
        val payload = applyCtrlIfNeeded(text)
        writeRaw(payload.toByteArray(Charsets.UTF_8))
    }

    fun restart() {
        terminateSessionTree(session)
        session = null
        finished = false
        exitCode = -1
        markedLoggedIn = false
        detectedUrl = ""
        ctrlActive = false
        inputState.edit { replace(0, length, "") }
        restartTick += 1
    }

    val titlePrefix = if (request.isLogin) "登录" else "运行"

    Dialog(
        onDismissRequest = { closeSheet() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler { closeSheet() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainer)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$titlePrefix · ${request.appName}",
                        style = MiuixTheme.textStyles.headline1,
                        color = colors.onSurfaceContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(text = "关闭", onClick = { closeSheet() })
                }

                Text(
                    text = "在下方区域完成交互授权；出现链接可点「打开浏览器」，会在容器内 Chromium 浏览器画面中打开该链接（不会关闭当前会话）。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                )

                val url = detectedUrl
                if (url.isNotBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.primary.copy(alpha = 0.12f))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "检测到授权链接",
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.primary,
                        )
                        Text(
                            text = url,
                            style = TextStyle(fontFamily = FontFamily.Monospace),
                            color = colors.onSurfaceContainer,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = "复制链接",
                                onClick = {
                                    copier(url)
                                    EgLog.event(ctx, "input.link.copy", "none", "已复制授权链接", null)
                                },
                            )
                            TextButton(
                                text = "打开浏览器",
                                onClick = {
                                    EgLog.event(ctx, "input.browser.open", "none", "打开容器内浏览器授权链接（${url.take(120)}）", null)
                                    onOpenInContainerBrowser(url)
                                },
                            )
                        }
                    }
                }

                AndroidView(
                    factory = { view ->
                        val v = TerminalView(view, null)
                        v.setTerminalViewClient(viewClient)
                        v.setTextSize(textSizeSp)
                        v.setTypeface(Typeface.MONOSPACE)
                        v.tag = textSizeSp
                        v.isFocusable = true
                        v.isFocusableInTouchMode = true
                        session?.let { v.attachSession(it) }
                        viewHolder.value = v
                        v
                    },
                    update = { v ->
                        if (v.tag != textSizeSp) {
                            v.setTextSize(textSizeSp)
                            v.setTypeface(Typeface.MONOSPACE)
                            v.tag = textSizeSp
                        }
                        val current = session
                        if (current != null && v.mTermSession !== current) {
                            v.attachSession(current)
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF1E1E1E)),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PtyChip("Esc", onClick = { writeText("\u001b") })
                    PtyChip("Tab", onClick = { writeText("\t") })
                    PtyChip("↑", onClick = { writeText("\u001b[A") })
                    PtyChip("↓", onClick = { writeText("\u001b[B") })
                    PtyChip("←", onClick = { writeText("\u001b[D") })
                    PtyChip("→", onClick = { writeText("\u001b[C") })
                    PtyChip("Enter", onClick = { writeText("\r") })
                    PtyChip(
                        "Ctrl",
                        active = ctrlActive,
                        onClick = { ctrlActive = !ctrlActive },
                    )
                    PtyChip("Ctrl+C", onClick = { writeText("\u0003") })
                    PtyChip("Y", onClick = { writeText("y") })
                    PtyChip("N", onClick = { writeText("n") })
                    PtyChip(
                        "A-",
                        onClick = {
                            textSizeSp = (textSizeSp - 2).coerceAtLeast(10)
                        },
                    )
                    PtyChip(
                        "A+",
                        onClick = {
                            textSizeSp = (textSizeSp + 2).coerceAtMost(26)
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        state = inputState,
                        label = "输入内容后发送…",
                        useLabelAsPlaceholder = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "发送",
                        onClick = {
                            val text = inputState.text.toString()
                            if (text.isNotEmpty()) {
                                val payload = if (text.endsWith("\r")) text else "$text\r"
                                EgLog.event(ctx, "input.send", "none", "发送输入框内容（${text.length} 字符）", null)
                                writeText(payload)
                                inputState.edit { replace(0, length, "") }
                            }
                        },
                    )
                }

                if (finished) {
                    val message = when {
                        exitCode == 0 ->
                            if (request.isLogin) "登录流程已正常结束（可点击关闭）"
                            else "进程已结束（退出码 0）"
                        else -> "进程已结束（退出码 $exitCode），退出码非 0，请检查上方输出后重试或关闭。"
                    }
                    Text(
                        text = message,
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (exitCode == 0) colors.primary else Color(0xFFD32F2F),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "重新开始",
                            onClick = { restart() },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "完成",
                            onClick = { closeSheet() },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PtyChip(
    label: String,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    TextButton(
        text = label,
        onClick = onClick,
        insideMargin = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        minHeight = 32.dp,
        colors = ButtonDefaults.textButtonColors(
            color = if (active) colors.primaryContainer else colors.surfaceContainerHigh,
            textColor = if (active) colors.onPrimaryContainer else colors.onSurfaceVariantSummary,
        ),
    )
}
