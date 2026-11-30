package com.naonao.snapcopy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

/**
 * 核心：root 截屏 → 私有缓存 → FileProvider URI → 剪贴板。
 * 从不写 Pictures/Screenshots，不进 MediaStore，相册永远看不到。
 */
object ScreenshotHelper {

    fun shotsDir(context: Context): File = File(context.cacheDir, "shots").apply { mkdirs() }

    fun historyDir(context: Context): File =
        File(context.cacheDir, "clip_history").apply { mkdirs() }

    fun hasRoot(): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            proc.waitFor()
            proc.exitValue() == 0
        } catch (_: Exception) {
            false
        }
    }

    /** su 执行 screencap -p 写到私有缓存。成功返回文件，失败返回 null。 */
    fun takeScreenshot(context: Context): File? {
        val out = File(shotsDir(context), "shot_${System.currentTimeMillis()}.png")
        return try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "screencap -p ${out.absolutePath}")
            )
            proc.waitFor()
            if (proc.exitValue() == 0 && out.exists() && out.length() > 1024) out else null
        } catch (_: Exception) {
            null
        }
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "com.naonao.snapcopy.fileprovider", file)

    /**
     * 把图片放到剪贴板。ClipData.newUri 会让系统给接收方临时授权读这个 URI，
     * 不用给每个 App 单独 grant。默认同时存一份到私有历史（最多 30 张）。
     */
    fun copyImageToClipboard(context: Context, file: File, saveHistory: Boolean = true): Boolean {
        return try {
            val uri = uriFor(context, file)
            val clip = ClipData.newUri(context.contentResolver, "screenshot", uri)
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(clip)
            if (saveHistory) ClipboardHistory.add(context, file)
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Toast.makeText(context, "复制失败：${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** Bitmap 先落到私有缓存再复制，内存里不长期留着。 */
    fun copyBitmapToClipboard(context: Context, bitmap: Bitmap): Boolean {
        val out = File(shotsDir(context), "crop_${System.currentTimeMillis()}.png")
        return try {
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            copyImageToClipboard(context, out, saveHistory = true)
        } catch (e: Exception) {
            Toast.makeText(context, "复制失败：${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** 在原图上按像素裁一块，越界自动夹紧；返回 null 说明区域无效。 */
    fun cropBitmap(src: File, left: Int, top: Int, width: Int, height: Int): Bitmap? {
        val full = BitmapFactory.decodeFile(src.absolutePath) ?: return null
        return try {
            val l = left.coerceIn(0, full.width - 1)
            val t = top.coerceIn(0, full.height - 1)
            val w = width.coerceIn(1, full.width - l)
            val h = height.coerceIn(1, full.height - t)
            val cropped = Bitmap.createBitmap(full, l, t, w, h)
            if (cropped != full) full.recycle()
            cropped
        } catch (_: Exception) {
            if (!full.isRecycled) full.recycle()
            null
        }
    }
}
