package dev.eg.box.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 身体的感觉与手：无障碍服务（从 EGBody 0.9.7 BodyA11y.java 忠实移植到 Kotlin）。
 * 读控件树、按节点或坐标点击、长按、滑动、输入、全局动作、截图（免 MediaProjection 授权）。
 */
class EgBodyA11y : AccessibilityService() {

    // ------------------------------------------------------------ 实例状态

    private val nodes = LinkedHashMap<String, AccessibilityNodeInfo>()
    private var dumpCount = 0
    private var dumpLimit = 300
    private var dumpDepth = 40
    private var dumpSb = StringBuilder()

    @Volatile private var fgPkg = ""
    @Volatile private var fgCls = ""
    private var lastWin = ""

    // ------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        I = this
        EgLog.event(this, "a11y.connected", "start", "无障碍已连接", null)
        EgLog.diag(this, "a11y", "info", "无障碍服务已连接")
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (e == null) return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val p = e.packageName
        val c = e.className
        val np = p?.toString() ?: ""
        val nc = c?.toString() ?: ""
        if (np.isNotEmpty()) fgPkg = np
        if (nc.isNotEmpty()) fgCls = nc
        val key = "$np/$nc"
        if (key != lastWin) {
            lastWin = key
            push("window", "$np ${shortCls(nc)}")
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        EgLog.event(this, "a11y.disconnected", "end", "无障碍已断开", null)
        I = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ 事件流

    private fun push(type: String, detail: String) {
        synchronized(EVENTS) {
            SEQ++
            EVENTS.addLast(arrayOf(SEQ.toString(), System.currentTimeMillis().toString(), type, detail))
            while (EVENTS.size > 200) EVENTS.removeFirst()
        }
    }

    // ------------------------------------------------------------ 读树

    private fun dump(max: Int, depth: Int) = dump(max, depth, null)

    private fun dump(max: Int, depth: Int, query: String?): String = synchronized(this) {
        val root: AccessibilityNodeInfo? = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (root == null) return@synchronized "当前没有可读窗口（屏幕可能已灭或被系统遮挡）"

        dumpLimit = if (max <= 0) 300 else max
        dumpDepth = if (depth <= 0) 40 else depth
        dumpCount = 0
        dumpSb = StringBuilder()
        nodes.clear()

        val pkg = root.packageName?.toString() ?: ""
        if (pkg.isNotEmpty()) fgPkg = pkg
        if (query == null) {
            dumpSb.append("窗口 ").append(pkg).append(" · 上限 ").append(dumpLimit).append(" 节点\n")
        }
        walk(root, 0, query)

        when {
            dumpCount == 0 -> dumpSb.append(
                if (query == null) "（没有语义节点，考虑 screenshot 走视觉）"
                else "没有匹配「$query」的节点"
            )
            query == null && dumpCount >= dumpLimit -> dumpSb.append("… 已截断，缩小 max 或先 find(q)\n")
        }
        dumpSb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int, query: String?) {
        if (n == null || dumpCount >= dumpLimit || depth > dumpDepth) return

        val text = str(n.text)
        val desc = str(n.contentDescription)
        val hint = if (Build.VERSION.SDK_INT >= 26) str(n.hintText) else ""
        val cls = n.className?.toString() ?: ""
        val sc = shortCls(cls)
        val click = n.isClickable
        val edit = n.isEditable
        val scroll = n.isScrollable
        val checkable = n.isCheckable
        val focused = n.isFocused
        val visual = visualClass(sc) && text.isEmpty() && desc.isEmpty()

        val semantic = text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty()
            || click || edit || scroll || checkable || visual

        var id: String? = null
        if (semantic) {
            val blob = (text + " " + desc + " " + hint + " " + sc).lowercase()
            val hit = query == null || blob.contains(query.lowercase())
            dumpCount++
            id = "n$dumpCount"
            if (hit) {
                nodes[id] = n
                dumpSb.append(indent(depth)).append(id).append(' ').append(sc)
                if (text.isNotEmpty()) dumpSb.append(" \"").append(clip(text, 120)).append('"')
                if (desc.isNotEmpty()) dumpSb.append(" desc=\"").append(clip(desc, 80)).append('"')
                if (hint.isNotEmpty()) dumpSb.append(" hint=\"").append(clip(hint, 40)).append('"')
                val r = Rect()
                n.getBoundsInScreen(r)
                dumpSb.append(" [").append(r.left).append(',').append(r.top).append("][")
                    .append(r.right).append(',').append(r.bottom).append(']')
                val vid = n.viewIdResourceName
                if (vid != null) {
                    val i = vid.lastIndexOf('/')
                    dumpSb.append(' ').append('@').append(if (i >= 0) vid.substring(i + 1) else vid)
                }
                if (click) dumpSb.append(" click")
                if (edit) dumpSb.append(" edit")
                if (scroll) dumpSb.append(" scroll")
                if (checkable) dumpSb.append(if (n.isChecked) " checked" else " checkable")
                if (focused) dumpSb.append(" focus")
                dumpSb.append('\n')
            } else {
                dumpCount--
            }
        }

        val childDepth = if (semantic) depth + 1 else depth
        for (i in 0 until n.childCount) {
            val c: AccessibilityNodeInfo? = try { n.getChild(i) } catch (_: Throwable) { null }
            if (c != null) walk(c, childDepth, query)
            if (dumpCount >= dumpLimit) return
        }
    }

    // ------------------------------------------------------------ 动作

    private fun nodeTap(id: String, longPress: Boolean): String = synchronized(this) {
        val n = nodes[id] ?: return@synchronized "节点 $id 不存在，先调 ui_tree 拿最新 id"
        try {
            if (!n.refresh()) return@synchronized "节点已失效，先重新 ui_tree"
        } catch (_: Throwable) {
        }

        if (!longPress) {
            var c: AccessibilityNodeInfo? = n
            for (i in 0 until 6) {
                if (c == null) break
                if (c.isClickable && perform(c, AccessibilityNodeInfo.ACTION_CLICK)) {
                    return@synchronized "已通过 ACTION_CLICK 点击 $id"
                }
                c = c.parent
            }
        }

        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.isEmpty) return@synchronized "节点 $id 没有可见区域"
        val x = r.centerX()
        val y = r.centerY()
        val ok = if (longPress) longPressAt(x, y) else tapAt(x, y)
        return@synchronized (if (ok) "已" else "未能") + (if (longPress) "长按 " else "点击 ") + id + " @$x,$y"
    }

    private fun perform(n: AccessibilityNodeInfo, action: Int): Boolean = try {
        n.performAction(action)
    } catch (_: Throwable) {
        false
    }

    private fun performWithArgs(n: AccessibilityNodeInfo, action: Int, args: android.os.Bundle): Boolean = try {
        n.performAction(action, args)
    } catch (_: Throwable) {
        false
    }

    private fun tapAt(x: Int, y: Int): Boolean {
        val p = Path()
        p.moveTo(x.toFloat(), y.toFloat())
        return gesture(p, 0, 60)
    }

    private fun longPressAt(x: Int, y: Int): Boolean {
        val p = Path()
        p.moveTo(x.toFloat(), y.toFloat())
        return gesture(p, 0, 650)
    }

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        val p = Path()
        p.moveTo(x1.toFloat(), y1.toFloat())
        p.lineTo(x2.toFloat(), y2.toFloat())
        return gesture(p, 0, ms.toLong())
    }

    private fun gesture(path: Path, start: Long, duration: Long): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val latch = CountDownLatch(1)
        val ok = booleanArrayOf(false)
        val task = Runnable {
            try {
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, start, duration))
                    .build()
                val sent = dispatchGesture(g, object : GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription?) {
                        ok[0] = true
                        latch.countDown()
                    }

                    override fun onCancelled(d: GestureDescription?) {
                        latch.countDown()
                    }
                }, MAIN)
                if (!sent) latch.countDown()
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else MAIN.post(task)
        try {
            latch.await(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        return ok[0]
    }

    private fun setText(id: String?, text: String): String = synchronized(this) {
        val auto = id.isNullOrEmpty()
        val n = if (auto) editable() else nodes[id]
        if (n == null) {
            return@synchronized if (auto) "没找到可编辑输入框：先 tap 一下输入框，或 ui_tree 后传节点 id"
            else "节点 $id 不存在，先 ui_tree"
        }
        val effId = if (auto) "焦点框" else id!!
        try {
            if (!n.refresh()) return@synchronized "节点已失效，先重新 ui_tree"
        } catch (_: Throwable) {
        }
        val args = android.os.Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        perform(n, AccessibilityNodeInfo.ACTION_FOCUS)
        // ACTION_SET_TEXT 必须把文本包在 args 里传给 performAction，否则写入为空。
        performWithArgs(n, AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (same(n, text)) return@synchronized "已写入 $effId"
        if (paste(n, text)) return@synchronized "已粘贴 $effId"
        return@synchronized "写入未生效：该输入框不接受 ACTION_SET_TEXT，也不是可粘贴控件"
    }

    private fun same(n: AccessibilityNodeInfo, text: String): Boolean = try {
        val cur = n.text
        cur != null && cur.toString() == text
    } catch (_: Throwable) {
        false
    }

    /** 兜底：写剪贴板 + ACTION_PASTE。部分自绘输入框只认粘贴。 */
    private fun paste(n: AccessibilityNodeInfo, text: String): Boolean = try {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager? ?: return false
        cm.setPrimaryClip(android.content.ClipData.newPlainText("egbox", text))
        if (perform(n, AccessibilityNodeInfo.ACTION_FOCUS)) {
            if (perform(n, AccessibilityNodeInfo.ACTION_PASTE) && same(n, text)) return true
        }
        same(n, text)
    } catch (_: Throwable) {
        false
    }

    /** 当前窗口里的可编辑节点，优先取有焦点的那个。 */
    private fun editable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var fallback: AccessibilityNodeInfo? = null
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var guard = 0
        while (q.isNotEmpty() && guard++ < 800) {
            val n = q.poll() ?: continue
            if (n.isEditable) {
                if (n.isFocused) return n
                if (fallback == null) fallback = n
            }
            for (i in 0 until n.childCount) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null) q.add(c)
            }
        }
        return fallback
    }

    // ------------------------------------------------------------ 伴生对象（静态状态/方法）

    companion object {
        @Volatile private var I: EgBodyA11y? = null
        private val MAIN = Handler(Looper.getMainLooper())
        private val EVENTS = ArrayDeque<Array<String>>()
        @Volatile private var SEQ: Long = 0

        fun connected(): Boolean = I != null

        fun pkg(): String = I?.fgPkg ?: ""

        /** 直接问当前活动窗口，比事件缓存准。 */
        fun activePkg(): String {
            val s = I ?: return ""
            try {
                val r = s.rootInActiveWindow
                if (r != null && r.packageName != null) {
                    s.fgPkg = r.packageName.toString()
                    return s.fgPkg
                }
            } catch (_: Throwable) {
            }
            return s.fgPkg
        }

        fun cls(): String = I?.fgCls ?: ""

        fun cursor(): Long = synchronized(EVENTS) { SEQ }

        fun eventsSince(from: Long): String {
            val sb = StringBuilder()
            synchronized(EVENTS) {
                for (e in EVENTS) {
                    if ((e[0].toLongOrNull() ?: 0L) <= from) continue
                    sb.append('#').append(e[0]).append(' ').append(e[2]).append(' ').append(e[3]).append('\n')
                }
                sb.append("cursor=").append(SEQ)
            }
            return sb.toString()
        }

        fun tree(max: Int, depth: Int): String {
            val s = I ?: return "无障碍未开启，先让用户在系统设置里打开 EGBox 的无障碍服务"
            return s.dump(if (max <= 0) 300 else max, if (depth <= 0) 40 else depth)
        }

        fun find(q: String): String {
            val s = I ?: return "无障碍未开启"
            if (q.isBlank()) return "缺少关键词 q"
            return s.dump(0, 0, q.trim())
        }

        fun tapNode(id: String): String {
            val s = I ?: return "无障碍未开启"
            return s.nodeTap(id, false)
        }

        fun longPressNode(id: String): String {
            val s = I ?: return "无障碍未开启"
            return s.nodeTap(id, true)
        }

        fun tapXY(x: Int, y: Int): String {
            val s = I ?: return "无障碍未开启"
            return if (s.tapAt(x, y)) "已点击 $x,$y" else "点击失败"
        }

        fun longPressXY(x: Int, y: Int): String {
            val s = I ?: return "无障碍未开启"
            return if (s.longPressAt(x, y)) "已长按 $x,$y" else "长按失败"
        }

        fun swipeXY(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): String {
            val s = I ?: return "无障碍未开启"
            return if (s.swipe(x1, y1, x2, y2, ms.coerceAtLeast(80))) "已滑动" else "滑动失败"
        }

        fun typeInto(id: String?, text: String): String {
            val s = I ?: return "无障碍未开启"
            return s.setText(id, text)
        }

        fun global(action: String): String {
            val s = I ?: return "无障碍未开启"
            val a = when (action?.lowercase() ?: "") {
                "back" -> GLOBAL_ACTION_BACK
                "home" -> GLOBAL_ACTION_HOME
                "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                "quick" -> GLOBAL_ACTION_QUICK_SETTINGS
                "lock" -> {
                    if (Build.VERSION.SDK_INT < 28) return "锁屏需要 Android 9+"
                    GLOBAL_ACTION_LOCK_SCREEN
                }
                else -> return "未知动作，可用 back / home / recents / notifications / quick / lock"
            }
            return if (s.performGlobalAction(a)) "已执行 $action" else "执行失败 $action"
        }

        fun screenshot(maxWidth: Int, quality: Int): String {
            val b = grab() ?: return "截图失败：无障碍未开启或系统拒绝"
            return encode(scale(b, if (maxWidth <= 0) 720 else maxWidth), if (quality <= 0) 72 else quality)
        }

        fun screenshotNode(id: String, quality: Int): String {
            val s = I ?: return "无障碍未开启"
            val r = Rect()
            synchronized(s) {
                val node = s.nodes[id] ?: return "节点 $id 不存在，先 ui_tree"
                try { node.refresh() } catch (_: Throwable) {}
                node.getBoundsInScreen(r)
            }
            if (r.isEmpty) return "节点没有可见区域"
            val full = grab() ?: return "截图失败"
            val l = r.left.coerceAtLeast(0)
            val t = r.top.coerceAtLeast(0)
            val w = (full.width - l).coerceAtMost(r.width())
            val h = (full.height - t).coerceAtMost(r.height())
            if (w <= 0 || h <= 0) return "节点超出屏幕"
            val crop = Bitmap.createBitmap(full, l, t, w, h)
            return encode(scale(crop, 720), if (quality <= 0) 78 else quality)
        }

        fun waitFor(q: String, timeoutMs: Int): String {
            val end = System.currentTimeMillis() + maxOf(500, timeoutMs)
            while (System.currentTimeMillis() < end) {
                if (contains(q)) return "已出现：$q"
                try { Thread.sleep(250) } catch (_: InterruptedException) {}
            }
            return "超时未出现：$q"
        }

        // -------------------------------------------------------- 静态工具

        private fun grab(): Bitmap? {
            val s = I ?: return null
            if (Build.VERSION.SDK_INT < 30) return null
            val ref = AtomicReference<Bitmap>()
            val latch = CountDownLatch(1)
            try {
                s.takeScreenshot(Display.DEFAULT_DISPLAY, s.mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(r: ScreenshotResult) {
                        var hb: HardwareBuffer? = null
                        try {
                            hb = r.hardwareBuffer
                            val b = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                            if (b != null) ref.set(b.copy(Bitmap.Config.ARGB_8888, false))
                        } catch (_: Throwable) {
                        } finally {
                            hb?.close()
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                })
            } catch (_: Throwable) {
                return null
            }
            try {
                latch.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            return ref.get()
        }

        private fun scale(b: Bitmap, maxW: Int): Bitmap {
            if (b.width <= maxW) return b
            val h = (b.height * (maxW / b.width.toFloat())).toInt()
            return Bitmap.createScaledBitmap(b, maxW, h, true)
        }

        private fun encode(b: Bitmap?, q: Int): String {
            if (b == null) return "截图失败"
            val out = ByteArrayOutputStream()
            b.compress(Bitmap.CompressFormat.JPEG, q, out)
            val b64 = android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            return "IMG|image/jpeg|$b64"
        }

        private fun contains(q: String): Boolean {
            val s = I ?: return false
            if (q.isEmpty()) return false
            val root = try { s.rootInActiveWindow } catch (_: Throwable) { null } ?: return false
            return scan(root, q.lowercase())
        }

        private fun scan(n: AccessibilityNodeInfo, q: String): Boolean {
            val text = str(n.text)
            val desc = str(n.contentDescription)
            if (text.lowercase().contains(q) || desc.lowercase().contains(q)) return true
            for (i in 0 until n.childCount) {
                val c = try { n.getChild(i) } catch (_: Throwable) { null }
                if (c != null && scan(c, q)) return true
            }
            return false
        }

        private fun str(c: CharSequence?): String = c?.toString()?.trim() ?: ""

        private fun shortCls(cls: String?): String {
            if (cls == null) return ""
            val i = cls.lastIndexOf('.')
            return if (i >= 0) cls.substring(i + 1) else cls
        }

        private fun visualClass(sc: String): Boolean =
            sc.contains("Image") || sc.contains("Video") || sc.contains("WebView")
                || sc.contains("Surface") || sc.contains("Canvas") || sc.contains("Texture")

        private fun indent(d: Int): String = StringBuilder().apply {
            repeat(d) { append("  ") }
        }.toString()

        private fun clip(s: String, n: Int): String {
            val t = s.replace("\n", " ").replace("\"", "'")
            return if (t.length <= n) t else t.substring(0, n) + "…"
        }
    }
}
