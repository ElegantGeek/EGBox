package dev.eg.box.ui

import org.json.JSONObject
import kotlin.math.roundToInt

/** 容器初始化步骤的状态。 */
internal enum class StepStatus { PENDING, RUNNING, DONE, FAILED }

/** 容器初始化的单个步骤（名称 + 说明 + 状态）。 */
internal data class ContainerStep(
    val key: String,
    val title: String,
    val summary: String,
    val status: StepStatus,
)

/**
 * 容器初始化的进度模型（纯 UI 推导，不修改 egbox-core）。
 *
 * 数据来源：`snapshot.container`（state / detail / logTail / rootfs / qemu / node / updatedAt）。
 * 主线若在 state.json 追加 `progress`、`percent`、`step`、`step_index` 等字段会优先采用；
 * 未追加时按 init-container.sh 的 4 个阶段与 detail 文案做稳定映射：
 * 准备 proot 环境 → 下载并解包 rootfs → 安装容器内运行时 → 校验运行时版本。
 */
internal data class ContainerProgress(
    val state: String,
    val steps: List<ContainerStep>,
    val fraction: Float?,
    val currentIndex: Int,
    val detail: String,
    val error: String,
    val rootfs: Boolean,
    val qemu: Boolean,
    val node: Boolean,
) {
    val isNone: Boolean get() = state.isBlank() || state == "none"
    val isInstalling: Boolean get() = state == "installing"
    val isReady: Boolean get() = state == "ready"
    val hasError: Boolean get() = state == "error"

    /** 百分比文本；无法确定时为「进行中」（配合不定进度条 / 转圈）。 */
    val percentText: String
        get() = fraction?.let { "${(it * 100f).roundToInt().coerceIn(0, 100)}%" } ?: "进行中"

    /** 当前进行中 / 失败的步骤标题。 */
    val currentTitle: String
        get() = when {
            hasError -> steps.getOrNull(currentIndex)?.title ?: "初始化失败"
            isInstalling -> steps.getOrNull(currentIndex)?.title ?: "正在初始化"
            else -> ""
        }

    /** 当前步骤的编号文本，如「2 / 4」。 */
    val stepIndexText: String
        get() = "${currentIndex.coerceAtLeast(0) + 1} / ${steps.size}"

    /** 首页 / 设置页的简要进度摘要。 */
    val briefText: String
        get() = when {
            isReady -> "已就绪"
            isInstalling -> "步骤 $stepIndexText · $percentText · ${currentTitle.ifBlank { "正在初始化" }}"
            hasError -> "初始化失败 · 步骤 $stepIndexText"
            else -> "尚未初始化"
        }
}

private val CONTAINER_STEP_DEFS = listOf(
    Triple("prepare", "准备 proot 运行环境", "内置 proot 二进制与执行器自检"),
    Triple("rootfs", "下载并解包 Debian rootfs", "内置 proot-distro 拉取 Debian trixie"),
    Triple("runtime", "安装容器内运行时", "qemu · Node 24 · Python3 · git · curl"),
    Triple("verify", "校验运行时版本", "确认容器内工具链可用"),
)

private val PERCENT_REGEX = Regex("""(\d{1,3})(?:\.\d+)?\s*%""")

internal fun parseContainerProgress(container: JSONObject?): ContainerProgress {
    val state = container?.optStr("state").orEmpty().ifBlank { "none" }
    val rootfs = container?.optBool("rootfs") == true
    val qemu = container?.optBool("qemu") == true
    val node = container?.optBool("node") == true
    val detailRaw = container?.optStr("detail").orEmpty().trim()
    val logTail = container?.optStr("logTail").orEmpty()
    val lastLogLine = logTail.lineSequence().map { it.trim() }.lastOrNull { it.isNotBlank() }.orEmpty()
    val detail = detailRaw.ifBlank { lastLogLine }
    val text = (detailRaw + "\n" + lastLogLine).trim()

    // 1) 若主线在 state.json 写入显式进度字段则优先采用（兼容 progress 为数字或嵌套对象）。
    val nested = container?.opt("progress") as? JSONObject
    val explicitFraction = normalizeFraction(
        firstNumber(container, nested, listOf("progress", "percent", "progressPercent", "progress_percent")),
    )
    val explicitStep = resolveExplicitStep(container, nested)

    // 2) 推导 4 个步骤的状态。
    val count = CONTAINER_STEP_DEFS.size
    val statuses: List<StepStatus>
    var currentIndex: Int
    when (state) {
        "ready" -> {
            statuses = List(count) { StepStatus.DONE }
            currentIndex = count - 1
        }

        "none", "" -> {
            statuses = List(count) { StepStatus.PENDING }
            currentIndex = -1
        }

        "error" -> {
            currentIndex = inferFailedStep(text, rootfs, qemu, node)
            statuses = List(count) { i ->
                when {
                    i < currentIndex -> StepStatus.DONE
                    i == currentIndex -> StepStatus.FAILED
                    else -> StepStatus.PENDING
                }
            }
        }

        else -> {
            // installing（或主线新增的其它进行中状态）
            val (runIdxRaw, _) = inferRunningStep(text, explicitStep, rootfs, qemu, node)
            val runIdx = runIdxRaw.coerceIn(0, count)
            currentIndex = if (runIdx >= count) count - 1 else runIdx
            statuses = List(count) { i ->
                when {
                    runIdx >= count -> StepStatus.DONE
                    i < runIdx -> StepStatus.DONE
                    i == runIdx -> StepStatus.RUNNING
                    else -> StepStatus.PENDING
                }
            }
        }
    }

    val doneCount = statuses.count { it == StepStatus.DONE }
    val runningIndex = statuses.indexOfFirst { it == StepStatus.RUNNING }

    // 3) 整体进度：显式值 > 离散步骤估算（进行中步骤按 50% 计算；detail 带百分比时按真实细化）。
    val fraction: Float? = when {
        explicitFraction != null -> explicitFraction
        state == "ready" -> 1f
        state == "none" || state == "" -> 0f
        state == "error" -> doneCount / count.toFloat()
        runningIndex >= 0 -> {
            val inline = extractPercent(text)
            if (inline != null && doneCount == runningIndex) {
                (doneCount + inline) / count.toFloat()
            } else {
                (doneCount + 0.5f) / count.toFloat()
            }
        }

        doneCount >= count -> 1f
        else -> null
    }?.coerceIn(0f, 1f)

    val steps = CONTAINER_STEP_DEFS.mapIndexed { i, def ->
        ContainerStep(
            key = def.first,
            title = def.second,
            summary = def.third,
            status = statuses[i],
        )
    }

    val error = if (state == "error") {
        detailRaw.ifBlank { lastLogLine }
            .ifBlank { "容器初始化失败，请查看安装日志了解详情。" }
    } else {
        ""
    }

    return ContainerProgress(
        state = state,
        steps = steps,
        fraction = fraction,
        currentIndex = currentIndex,
        detail = detail,
        error = error,
        rootfs = rootfs,
        qemu = qemu,
        node = node,
    )
}

/** 推导进行中阶段：返回（运行中步骤下标，当前步骤下标）。 */
private fun inferRunningStep(
    text: String,
    explicitStep: Int?,
    rootfs: Boolean,
    qemu: Boolean,
    node: Boolean,
): Pair<Int, Int> {
    explicitStep?.let { return it to it }
    if (text.contains("初始化完成")) return CONTAINER_STEP_DEFS.size to CONTAINER_STEP_DEFS.size - 1
    return when {
        text.contains("校验") -> 3 to 3
        text.contains("容器内安装通用运行时") || text.contains("安装通用运行时") || text.contains("运行时引导") -> 2 to 2
        text.contains("rootfs 安装完成") || text.contains("rootfs 已存在") || text.contains("跳过下载") -> 2 to 2
        text.contains("下载并解包") || text.contains("rootfs 安装") || text.contains("Debian rootfs") -> 1 to 1
        text.contains("proot 运行环境就绪") -> 1 to 1
        text.contains("准备 proot") || text.contains("开始初始化") || text.contains("正在初始化") -> 0 to 0
        rootfs && (qemu || node) -> 3 to 3
        rootfs -> 2 to 2
        else -> 0 to 0
    }
}

/** 推导失败阶段下标（0..3）。 */
private fun inferFailedStep(text: String, rootfs: Boolean, qemu: Boolean, node: Boolean): Int = when {
    text.contains("校验") -> 3
    text.contains("运行时") || text.contains("Node") && text.contains("失败") -> 2
    text.contains("rootfs") || text.contains("解包") || text.contains("Debian") -> 1
    text.contains("proot") || text.contains("bash") -> 0
    !rootfs -> 0
    !(qemu || node) -> 2
    else -> 3
}

private fun extractPercent(text: String): Float? =
    PERCENT_REGEX.findAll(text).lastOrNull()
        ?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?.takeIf { it in 0..100 }
        ?.let { it / 100f }

private fun resolveExplicitStep(container: JSONObject?, nested: JSONObject?): Int? {
    val raw = firstString(container, nested, listOf("step", "stage", "phase")).lowercase()
    val byKey = when (raw) {
        "prepare", "proot", "env" -> 0
        "rootfs", "download", "extract" -> 1
        "runtime", "bootstrap" -> 2
        "verify", "check", "validate" -> 3
        else -> null
    }
    if (byKey != null) return byKey
    val index = firstNumber(container, nested, listOf("step_index", "stepIndex"))
    if (index != null) {
        val i = index.toInt()
        if (i in CONTAINER_STEP_DEFS.indices) return i
    }
    return null
}

private fun firstString(container: JSONObject?, nested: JSONObject?, keys: List<String>): String {
    for (o in listOfNotNull(container, nested)) {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            if (v is String && v.isNotBlank()) return v.trim()
        }
    }
    return ""
}

private fun firstNumber(container: JSONObject?, nested: JSONObject?, keys: List<String>): Double? {
    for (o in listOfNotNull(container, nested)) {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            when (val v = o.opt(k)) {
                is Number -> return v.toDouble()
                is String -> v.toDoubleOrNull()?.let { return it }
            }
        }
    }
    return null
}

private fun normalizeFraction(v: Double?): Float? {
    if (v == null || v.isNaN() || v.isInfinite()) return null
    return when {
        v < 0.0 -> null
        v <= 1.0 -> v.toFloat()
        v <= 100.0 -> (v / 100.0).toFloat()
        else -> null
    }
}