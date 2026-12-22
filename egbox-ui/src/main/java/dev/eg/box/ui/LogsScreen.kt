package dev.eg.box.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.elegantgeek.egui.ext.EgCardRow
import com.elegantgeek.egui.ext.LocalEgPopupDeck
import dev.eg.box.core.Egbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 日志页：统计 / 现场结论 / 筛选 / 操作 / 日志记录，统一用 demo 的分组卡片 + SmallTitle 排布。
 * 数据仍走 Egbox.logQuery / logStats / logTriage / logExport / logClear。
 */
@Composable
internal fun LogsScreen(ctx: Context) {
    val deck = LocalEgPopupDeck.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme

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

    EgPage(
        title = "日志",
        subtitle = "EGLC 结构化运行日志",
        actions = {
            TopBarTextAction(text = "刷新", enabled = !busy, onClick = { refreshAll() })
        },
    ) {
        item { EgGroupTitle("统计") }
        item {
            EgCardGroup {
                StatsCard(stats = stats, dir = stats?.optStr("dir").orEmpty())
            }
        }

        item { EgGroupTitle("现场结论") }
        item {
            EgCardGroup {
                TriageCard(
                    triage = triage,
                    expanded = triageExpanded,
                    onToggle = { if (triage != null) triageExpanded = !triageExpanded },
                )
            }
        }

        item { EgGroupTitle("筛选") }
        item {
            EgCardGroup {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SegChip("全部", kind == "", Modifier.weight(1f)) {
                            kind = ""
                            runQuery(null, false)
                        }
                        SegChip("事件", kind == "event", Modifier.weight(1f)) {
                            kind = "event"
                            runQuery(null, false)
                        }
                        SegChip("诊断", kind == "diag", Modifier.weight(1f)) {
                            kind = "diag"
                            runQuery(null, false)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SegChip("全部级别", minLevel == "", Modifier.weight(1f)) {
                            minLevel = ""
                            runQuery(null, false)
                        }
                        SegChip("错误及以上", minLevel == "error", Modifier.weight(1f)) {
                            minLevel = "error"
                            runQuery(null, false)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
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

        item { EgGroupTitle("操作") }
        item {
            EgCardGroup {
                BasicComponent(
                    title = "导出日志",
                    summary = "导出为 JSONL 文件到导出目录",
                    enabled = !busy,
                    endActions = { ChevronIcon(enabled = !busy, modifier = Modifier.align(Alignment.CenterVertically)) },
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val res = runCatching { JSONObject(Egbox.logExport(ctx)) }.getOrNull()
                            val ok = res?.optBool("ok") == true
                            val path = res?.optStr("path").orEmpty()
                            val count = res?.optLong("count", 0L) ?: 0L
                            withContext(Dispatchers.Main) {
                                deck?.push(
                                    title = if (ok) "日志已导出" else "导出失败",
                                    subtitle = if (ok) "可在导出目录查看 JSONL 文件" else res?.optStr("error").orEmpty(),
                                    rows = listOf(
                                        EgCardRow(title = "路径", subtitle = path.ifBlank { "—" }),
                                        EgCardRow(title = "记录数", subtitle = count.toString()),
                                    ),
                                    confirmText = "完成",
                                )
                            }
                        }
                    },
                )
                BasicComponent(
                    title = "复制当前页",
                    summary = if (records.isEmpty()) "当前筛选结果为空" else "复制当前筛选结果 ${records.size} 条",
                    enabled = records.isNotEmpty(),
                    endActions = { ChevronIcon(enabled = records.isNotEmpty(), modifier = Modifier.align(Alignment.CenterVertically)) },
                    onClick = {
                        val text = records.joinToString("\n") { rec ->
                            "${formatNs(rec.optLong("ts_ns"))} [${rec.optStr("level")}] ${rec.optStr("action")} ${rec.optStr("message")}"
                        }
                        clipboard.setText(AnnotatedString(text))
                    },
                )
                BasicComponent(
                    title = "清空日志",
                    summary = "删除本机全部 EGLC 分段记录，不可恢复",
                    enabled = !busy,
                    endActions = { ChevronIcon(enabled = !busy, modifier = Modifier.align(Alignment.CenterVertically)) },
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
                )
            }
        }

        item { EgGroupTitle("日志记录 · ${records.size} 条") }

        if (errorMsg.isNotBlank()) {
            item {
                Text(
                    text = errorMsg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 28.dp, vertical = 6.dp),
                    style = MiuixTheme.textStyles.body2,
                    color = colors.onSurfaceVariantActions,
                )
            }
        }

        if (records.isEmpty() && !busy) {
            item {
                EgCardGroup {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("暂无日志", style = MiuixTheme.textStyles.headline1, color = colors.onBackground)
                        Text(
                            "启动桥服务或操作后会在此出现。",
                            style = MiuixTheme.textStyles.body2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        items(
            items = records,
            key = { rec -> rec.optLong("seq", rec.hashCode().toLong()) },
        ) { rec ->
            EgCardGroup {
                LogRecordRow(rec)
            }
        }

        if (busy && records.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(progress = null, strokeWidth = 2.dp, size = 22.dp)
                }
            }
        }

        if (nextCursor != null) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    TextButton(text = "加载更多", enabled = !busy, onClick = { runQuery(nextCursor, true) })
                }
            }
        }
    }
}

@Composable
private fun StatsCard(stats: JSONObject?, dir: String) {
    val inner = stats?.let { st ->
        if (st.has("stats") && !st.isNull("stats")) st.optJSONObject("stats") ?: st else st
    } ?: JSONObject()
    val dirValue = dir.ifBlank { inner.optStr("dir") }

    PrefValue("记录数", inner.optLong("records", 0L).toString())
    PrefValue("占用空间", formatBytes(inner.optLong("bytes", 0L)))
    PrefValue("分段数", inner.optInt("segments", 0).toString())
    PrefValue("丢弃数", inner.optLong("dropped", 0L).toString())
    if (dirValue.isNotBlank()) {
        PrefInfo(title = "日志目录", summary = dirValue, mono = true)
    }
}

@Composable
private fun TriageCard(
    triage: JSONObject?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    if (triage == null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Text("现场结论", style = MiuixTheme.textStyles.headline1, color = MiuixTheme.colorScheme.onBackground)
            Text(
                "暂无现场结论数据，刷新后可查看。",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        return
    }
    val colors = MiuixTheme.colorScheme
    val coverage = triage.optJSONObject("coverage")
    val fatal = triage.optJSONArray("fatal") ?: JSONArray()
    val errors = triage.optJSONArray("errors") ?: JSONArray()
    val health = triage.optJSONObject("health")

    BasicComponent(
        title = "现场结论",
        summary = buildString {
            if (coverage != null) {
                append("覆盖 ${formatNs(coverage.optLong("from_ns"))} ~ ${formatNs(coverage.optLong("to_ns"))}")
                append(" · ")
            }
            append("fatal ${fatal.length()} · error ${errors.length()}")
        },
        onClick = onToggle,
        endActions = {
            Text(
                text = if (expanded) "收起" else "展开",
                style = MiuixTheme.textStyles.body2,
                color = colors.primary,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
        },
    )

    if (expanded) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (coverage != null) {
                InfoLine("覆盖时段", "${formatNs(coverage.optLong("from_ns"))} ~ ${formatNs(coverage.optLong("to_ns"))}")
                InfoLine("覆盖记录", coverage.optLong("records", 0L).toString())
            }
            InfoLine("fatal 条数", fatal.length().toString())
            InfoLine("error 条数", errors.length().toString())
            health?.let {
                InfoLine("健康状态", it.toString().ifBlank { "—" }, mono = true)
            }
            RecentErrorList(title = "最近 fatal", records = fatal)
            RecentErrorList(title = "最近 error", records = errors)
        }
    }
}

@Composable
private fun RecentErrorList(title: String, records: JSONArray) {
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurfaceVariantSummary,
        )
        if (records.length() == 0) {
            Text(
                text = "无",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
        }
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MonoText(formatNs(rec.optLong("ts_ns")), color = colors.onSurfaceVariantSummary)
                    Text(
                        text = rec.optStr("action"),
                        style = MiuixTheme.textStyles.body1,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    text = rec.optStr("message").ifBlank { "—" },
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun LogRecordRow(rec: JSONObject) {
    val colors = MiuixTheme.colorScheme
    val level = rec.optStr("level")
    val phase = rec.optStr("phase")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MonoText(formatNs(rec.optLong("ts_ns")), color = colors.onSurfaceVariantSummary)
            Text(
                text = level.ifBlank { "info" }.uppercase(),
                style = MiuixTheme.textStyles.footnote1,
                color = levelTextColor(level),
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            if (phase.isNotBlank() && phase != "none") {
                Text(
                    text = phase,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
        Text(
            text = rec.optStr("action").ifBlank { "—" },
            style = MiuixTheme.textStyles.headline1,
            color = colors.onBackground,
            overflow = TextOverflow.Ellipsis,
            maxLines = 1,
        )
        Text(
            text = rec.optStr("message").ifBlank { "—" },
            style = MiuixTheme.textStyles.body2,
            color = colors.onSurface,
            overflow = TextOverflow.Ellipsis,
            maxLines = 4,
        )
        val fields = rec.optJSONObject("fields")
        if (fields != null && fields.length() > 0) {
            MonoText(
                text = fields.toString(),
                color = colors.onSurfaceVariantSummary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}