package dev.eg.box.core

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 把容器/私有目录里的二维码图片保存到系统相册 Pictures/EGBox。
 * Android 10+ 走 MediaStore（不需要存储权限）；旧系统退回公共 Pictures 目录直接写文件。
 */
object QrStore {

    fun saveToPictures(ctx: Context, srcPath: String, fileName: String): String {
        val src = File(srcPath)
        if (!src.exists() || src.length() <= 0L) throw IllegalStateException("二维码文件不存在: $srcPath")
        val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "egbox_qr.png" }
        val relDir = Environment.DIRECTORY_PICTURES + "/EGBox"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            // 同名旧图先删掉，避免相册里堆出一串 (1)(2)。
            runCatching {
                resolver.delete(
                    collection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                    arrayOf(safeName, "$relDir/"),
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("无法在相册创建图片")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("无法打开相册输出流")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
            return "$relDir/$safeName"
        }

        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "EGBox")
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("无法创建目录: ${dir.absolutePath}")
        val dst = File(dir, safeName)
        src.inputStream().use { input -> dst.outputStream().use { out -> input.copyTo(out) } }
        return "${Environment.DIRECTORY_PICTURES}/EGBox/$safeName"
    }
}