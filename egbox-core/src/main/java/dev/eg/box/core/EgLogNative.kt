package dev.eg.box.core

/**
 * JNI 桥到 libegbox_log.so（Rust EGLC 内核）。
 *
 * 契约 §2：所有方法都是 external；so 由 rust/egbox-log 工作包编译，可能晚于本模块到达，
 * 因此加载失败必须优雅降级，不能崩进程。调用方（[EgLog]）在 native 未就绪时全部走 no-op。
 */
object EgLogNative {

    @Volatile
    var loaded: Boolean = false
        private set

    @Volatile
    var loadError: String = ""
        private set

    init {
        try {
            System.loadLibrary("egbox_log")
            loaded = true
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    external fun nOpen(appId: String, dir: String, version: String): Int

    external fun nEvent(action: String, phase: String, message: String, fieldsJson: String): Int

    external fun nDiag(target: String, level: String, message: String, fieldsJson: String): Int

    external fun nQuery(queryJson: String): String

    external fun nStats(): String

    external fun nExport(host: String, outDir: String): String

    external fun nClear(beforeNs: Long): String

    external fun nTriage(): String

    external fun nVersion(): String

    external fun nLastError(): String
}
