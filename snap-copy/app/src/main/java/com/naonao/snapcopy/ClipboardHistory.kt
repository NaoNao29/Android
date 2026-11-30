package com.naonao.snapcopy

import android.content.Context
import java.io.File

/** 剪贴板历史：只存在 App 私有缓存 clip_history/ 里，最多 30 张，旧的自动删。 */
object ClipboardHistory {
    const val MAX_ITEMS = 30

    fun list(context: Context): List<File> {
        val files = ScreenshotHelper.historyDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        return files
    }

    /** 把一张图存进历史（已在历史目录里的不重复拷）。 */
    fun add(context: Context, src: File): File? {
        return try {
            val dir = ScreenshotHelper.historyDir(context)
            if (src.parentFile == dir) {
                trim(context)
                return src
            }
            val dest = File(dir, "shot_${System.currentTimeMillis()}.png")
            src.copyTo(dest, overwrite = true)
            trim(context)
            dest
        } catch (_: Exception) {
            null
        }
    }

    fun trim(context: Context) {
        val items = list(context)
        if (items.size > MAX_ITEMS) {
            items.drop(MAX_ITEMS).forEach { it.delete() }
        }
    }

    fun delete(context: Context, file: File) {
        try {
            file.delete()
        } catch (_: Exception) {
        }
    }

    fun clear(context: Context) {
        list(context).forEach { it.delete() }
    }
}
