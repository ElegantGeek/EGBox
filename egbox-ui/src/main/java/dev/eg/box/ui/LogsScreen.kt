package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LogsScreen(ctx: Context) {
    val deck = LocalEgPopupDeck.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var stats by remember { mutableStateOf<JSONObject?>(null) }
    var triage by remember { mutableStateOf<JSONObject?>(null) }
    var records by remember { mutableStateOf(listOf<JSONObject>()) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var kind by remember { mutableStateOf("") }
    var minLevel by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    val keywordState = rememberTextFieldState("")
    var busy by remember { mutableStateOf(false) }
    var triageExpanded by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf("") }

    fun runQuery(cursor: String?, append: Boolean) {
        scope.launch(Dispatchers.IO) {
            busy = true
            errorMsg = ""
            try {
                val q = JSONObject().apply {
                    put("limit", 100)
                    put("order", "newest")
                    put("kind", kind)
                    put("min_level", minLevel)
                    if (keyword.isNotBlank()) put("keyword", keyword)
                    if (!cursor.isNullOrBlank()) put("cursor", cursor)
                }
                val page = JSONObject(Egbox.logQuery(ctx, q.toString()))
                val items = page.optJSONArray("items") ?: JSONArray()
                val parsed = buildList {
                    for (i in 0 until items.length()) {
                        items.optJSONObject(i)?.let { add(it) }
                    }
                }
                withContext(Dispatchers.Main) {
                    records = if (append) records + parsed else parsed
                    nextCursor = if (page.isNull("next_cursor")) {
                        null
                    } else {
                        page.optString("next_cursor", "")
                    }.takeIf { !it.isNullOrBlank() }
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) { errorMsg = t.message ?: "查询失败" }
            } finally {
                withContext(Dispatchers.Main) { busy = false }
            }
        }
    }

    fun refreshAll() {
        scope.launch(Dispatchers.IO) {
            busy = true
            try {
                val st = runCatching { JSONObject(Egbox.logStats(ctx)) }.getOrNull()
                val tr = runCatching { JSONObject(Egbox.logTriage(ctx)) }.getOrNull()
                withContext(Dispatchers.Main) { stats = st; triage = tr }
            } finally {
                withContext(Dispatchers.Main) { busy = false }
            }
            runQuery(null, false)
        }
    }

    LaunchedEffect(Unit) { refreshAll() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = "日志",
                actions = {
                    TextButton(text = "刷新", enabled = !busy, onClick = { refreshAll() })
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = innerPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { StatsCard(stats = stats, dir = stats?.optStr("dir").orEmpty()) }

            item { TriageCard(triage = triage, expanded = triageExpanded, onToggle = { triageExpanded = !triageExpanded }) }

            item {
                Card(Modifier.padding(horizontal = 12.dp)) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip("全部", kind == "", Modifier.weight(1f)) { kind = "" }
                            FilterChip("事件", kind == "event", Modifier.weight(1f)) { kind = "event" }
                            FilterChip("诊断", kind == "diag", Modifier.weight(1f)) { kind = "diag" }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip("全部级别", minLevel == "", Modifier.weight(1f)) { minLevel = "" }
                            FilterChip("错误及以上", minLevel == "error", Modifier.weight(1f)) { minLevel = "error" }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextField(
                                state = keywordState,
                                label = "关键词",
                                useLabelAsPlaceholder = true,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "搜索",
                                onClick = {
                                    keyword = keywordState.text.trim().toString()
                                    runQuery(null, false)
                                },
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        text = "导出日志",
                        enabled = !busy,
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                val res = runCatching { JSONObject(Egbox.logExport(ctx)) }.getOrNull()
                                val ok = res?.optBool("ok") == true
                                val path = res?.optStr("path").orEmpty()
                                val count = res?.optLong("count", 0L) ?: 0L
                                withContext(Dispatchers.Main) {
                                    deck?.push(
                                        title = if (ok) "日志已导出" else "导出失败",
                                        subtitle = if (ok) "可在导出目录查看 JSONL 文件" else (res?.optStr("error").orEmpty()),
                                        rows = listOf(
                                            EgCardRow(title = "路径", subtitle = path.ifBlank { "—" }),
                                            EgCardRow(title = "记录数", subtitle = count.toString()),
                                        ),
                                        confirmText = "完成",
                                    )
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "复制当前页",
                        enabled = records.isNotEmpty(),
                        onClick = {
                            val text = records.joinToString("\n") { rec ->
                                "${formatNs(rec.optLong("ts_ns"))} [${rec.optStr("level")}] ${rec.optStr("action")} ${rec.optStr("message")}"
                            }
                            clipboard.setText(AnnotatedString(text))
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        text = "清空日志",
                        enabled = !busy,
                        onClick = {
                            deck?.push(
                                title = "清空日志？",
                                subtitle = "将删除本机全部 EGLC 分段记录，不可恢复。",
                                rows = listOf(EgCardRow(title = "EGBox 日志", subtitle = "清空后仅保留新写入记录")),
                                cancelText = "取消",
                                confirmText = "清空",
                                onConfirm = {
                                    scope.launch(Dispatchers.IO) {
                                        runCatching { Egbox.logClear(ctx) }
                                        withContext(Dispatchers.Main) { refreshAll() }
                                    }
                                },
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (errorMsg.isNotBlank()) {
                item {
                    Text(
                        errorMsg,
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
            }

            if (records.isEmpty() && !busy) {
                item {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            "暂无日志，启动桥服务或操作后会在此出现。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            items(records, key = { it.optLong("seq", it.hashCode().toLong()) }) { rec ->
                LogRecordRow(rec)
            }

            if (nextCursor != null) {
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        TextButton(text = "加载更多", enabled = !busy, onClick = { runQuery(nextCursor, true) })
                    }
                }
            }
        }
    }
}

@Composable
private fun StatsCard(stats: JSONObject?, dir: String) {
    val st = stats ?: JSONObject()
    val inner = if (st.has("stats") && !st.isNull("stats")) st.optJSONObject("stats") ?: st else st
    Card(Modifier.padding(horizontal = 12.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("统计", style = MiuixTheme.textStyles.title2)
            InfoRow("记录数", inner.optLong("records", 0L).toString())
            InfoRow("占用", formatBytes(inner.optLong("bytes", 0L)), mono = true)
            InfoRow("分段数", inner.optInt("segments", 0).toString())
            InfoRow("丢弃数", inner.optLong("dropped", 0L).toString())
            if (dir.isNotBlank()) {
                Text(dir, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
private fun TriageCard(triage: JSONObject?, expanded: Boolean, onToggle: () -> Unit) {
    if (triage == null) return
    val coverage = triage.optJSONObject("coverage")
    val fatal = triage.optJSONArray("fatal") ?: JSONArray()
    val errors = triage.optJSONArray("errors") ?: JSONArray()
    val health = triage.optJSONObject("health")

    Card(
        Modifier.padding(horizontal = 12.dp),
        onClick = onToggle,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("现场结论", style = MiuixTheme.textStyles.title2)
                Text(
                    if (expanded) "收起" else "展开",
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
            if (coverage != null) {
                InfoRow(
                    "覆盖时段",
                    "${formatNs(coverage.optLong("from_ns"))} ~ ${formatNs(coverage.optLong("to_ns"))}",
                )
                InfoRow("覆盖记录", coverage.optLong("records", 0L).toString())
            }
            InfoRow("fatal 条数", fatal.length().toString())
            InfoRow("error 条数", errors.length().toString())
            health?.let {
                InfoRow("健康状态", it.toString().ifBlank { "—" }, mono = true)
            }
            if (expanded) {
                RecentErrorList(title = "最近 fatal", records = fatal)
                RecentErrorList(title = "最近 error", records = errors)
            }
        }
    }
}

@Composable
private fun RecentErrorList(title: String, records: JSONArray) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        if (records.length() == 0) {
            Text("无", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "${formatNs(rec.optLong("ts_ns"))} · ${rec.optStr("action")}",
                    style = MiuixTheme.textStyles.body1,
                )
                Text(
                    rec.optStr("message"),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun LogRecordRow(rec: JSONObject) {
    val level = rec.optStr("level")
    val phase = rec.optStr("phase")
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            MonoText(formatNs(rec.optLong("ts_ns")))
            Text(
                level.ifBlank { "info" },
                style = MiuixTheme.textStyles.footnote1,
                color = levelColor(level),
            )
            if (phase.isNotBlank() && phase != "none") {
                Text(
                    phase,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Text(
                rec.optStr("action"),
                style = MiuixTheme.textStyles.body1,
                overflow = TextOverflow.Ellipsis,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            rec.optStr("message").ifBlank { "—" },
            style = MiuixTheme.textStyles.body2,
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
        )
        val fields = rec.optJSONObject("fields")
        if (fields != null && fields.length() > 0) {
            MonoText(
                fields.toString(),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun FilterChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    TextButton(
        text = label,
        onClick = onClick,
        modifier = modifier,
        colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.textButtonColors(
            color = if (selected) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.surfaceContainer,
            textColor = if (selected) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
        ),
    )
}
