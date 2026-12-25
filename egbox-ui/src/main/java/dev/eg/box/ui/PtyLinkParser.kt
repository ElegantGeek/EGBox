package dev.eg.box.ui

/**
 * 纯逻辑：从 PTY 会话输出文本中剥离 ANSI 转义序列 / OSC 超链接，并提取可点击的 http(s) 链接。
 *
 * 不依赖 Android Context，便于离线核对正则行为。
 */
internal object PtyLinkParser {

    /** CSI 序列：ESC [ 参数 中间字节 最终字节。 */
    private val csiRegex = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")

    /** OSC 序列：ESC ] 直到 BEL 或 ST（ESC \\）。 */
    private val oscRegex = Regex("\u001B\\][^\u0007\u001B]*(\u0007|\u001B\\\\)")

    /** OSC 8 超链接：ESC ] 8 ; ; URL BEL，URL 在序列负载里，先单独捕获。 */
    private val osc8LinkRegex = Regex("\u001B\\]8;[^;\u001B]*;([^\u0007\u001B]*)(?:\u0007|\u001B\\\\)")

    /** 字符集切换等 3 字节 ESC 序列（如 ESC(B，ncurses/Ink 输出极常见）。 */
    private val escCharsetRegex = Regex("\u001B[()][0-2A-Z]")

    private val urlRegex = Regex("https?://[^\\s\"'<>()\\[\\]]+")

    private val authKeywords = listOf(
        "auth", "login", "oauth", "callback", "authorize", "code=",
        "token", "claude", "openai", "google", "anthropic",
    )

    private val localHosts = listOf("127.0.0.1", "localhost", "0.0.0.0", "::1")

    private val trailingPunctuation = listOf('.', ',', ';', ':', '\'', '"', ')', ']', '}')

    /** 剥离全部 ANSI / OSC 序列；裸 `\r`（非 `\r\n`）按回车覆盖处理，只取回车后段。 */
    fun stripAnsi(raw: String): String {
        var text = raw
        // OSC 8 超链接成对出现：先把链接 URL 留在文本里便于后续提取，再统一剥除 OSC 序列。
        text = osc8LinkRegex.replace(text) { match ->
            val url = match.groupValues[1]
            if (url.isBlank()) "" else " $url "
        }
        text = oscRegex.replace(text, "")
        text = csiRegex.replace(text, "")
        text = escCharsetRegex.replace(text, "")
        // 处理回车覆盖：先保护 \r\n，再按行对裸 \r 取最后一段，避免误删其它行链接。
        text = text.replace("\r\n", "\n")
        text = text.split('\n').joinToString("\n") { line ->
            if ('\r' in line) line.substringAfterLast('\r') else line
        }
        return text
    }

    /** 提取所有合法 http(s) 链接，去尾标点、去重（保序）。 */
    fun extractSessionUrls(rawText: String): List<String> {
        val cleaned = stripAnsi(rawText)
        val seen = LinkedHashSet<String>()
        urlRegex.findAll(cleaned).forEach { match ->
            var url = match.value
            while (url.isNotEmpty() && url.last() in trailingPunctuation) {
                url = url.dropLast(1)
            }
            if (url.isNotBlank()) seen.add(url)
        }
        return seen.toList()
    }

    /**
     * 选最值得展示的一条链接：优先最后一个含授权关键词的外链；其次最后一个非本机回环地址；
     * 兜底取最后一个链接。返回空串表示当前输出里没有可识别链接。
     */
    fun pickLatestAuthUrl(rawText: String): String {
        val urls = extractSessionUrls(rawText)
        if (urls.isEmpty()) return ""
        val remote = urls.filter { u -> localHosts.none { host -> u.contains("://$host", ignoreCase = true) } }
        val auth = remote.filter { u -> authKeywords.any { u.contains(it, ignoreCase = true) } }
        return when {
            auth.isNotEmpty() -> auth.last()
            remote.isNotEmpty() -> remote.last()
            else -> urls.last()
        }
    }
}
