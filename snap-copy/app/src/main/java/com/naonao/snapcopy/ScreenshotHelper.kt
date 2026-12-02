package com.naonao.snapcopy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

/**
 * 核心：root 截屏 → 私有缓存 → FileProvider URI → 剪贴板。
 * 从不写 Pictures/Screenshots，不进 MediaStore，相册永远看不到。
 * 只有用户在悬浮小图上点“保存”时，才会把那一张写进相册。
 *
 * v2.0 新增：保存到相册（MediaStore，用户主动点才写）、分享、
 * 通知无障碍服务显示悬浮小图 / 钉住 / OCR 的广播。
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

    /** su 执行 screencap -p 写到私有缓存。成功返回文件，失败返回 null。
     * v5.0：截完顺手 chmod 644——screencap 是 root 跑的，文件属主是 root，
     * 个别 su 环境下 umask 会让它变成 600，App 自己读不了、拷进剪贴板
     * 历史那步就会悄悄失败（ClipboardHistory.add 吞异常）。644 后
     * App 一定能读，历史一定写得进去。 */
    fun takeScreenshot(context: Context): File? {
        val out = takeScreenshotFile(context, "shot_")
        if (out != null) {
            // v3.0：记下上次截图，供悬浮球“钉住上次截图”用。
            SnapPrefs.setLastShotPath(context, out.absolutePath)
        }
        return out
    }

    /**
     * v12.1：只截屏、不记“上次截图”——磨砂快照用的临时截屏，不能把
     * “钉住上次截图”指到一张磨砂临时图上。文件调用方自己删。
     */
    fun takeScreenshotRaw(context: Context): File? = takeScreenshotFile(context, "frost_")

    /** su 截屏 + chmod 644 的公共实现（takeScreenshot / takeScreenshotRaw 共用）。 */
    private fun takeScreenshotFile(context: Context, prefix: String): File? {
        val out = File(shotsDir(context), "${prefix}${System.currentTimeMillis()}.png")
        return try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("su", "-c", "screencap -p ${out.absolutePath}")
            )
            proc.waitFor()
            if (proc.exitValue() == 0 && out.exists() && out.length() > 1024) {
                try {
                    val chmod = Runtime.getRuntime().exec(
                        arrayOf("su", "-c", "chmod 644 ${out.absolutePath}")
                    )
                    chmod.waitFor()
                } catch (_: Exception) {
                }
                out
            } else null
        } catch (_: Exception) {
            null
        }
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "com.naonao.snapcopy.fileprovider", file)

    /**
     * 把图片放到剪贴板。ClipData.newUri 会让系统给接收方临时授权读这个 URI，
     * 不用给每个 App 单独 grant。默认同时存一份到私有历史（最多 30 张）。
     * v5.0：历史写失败不再悄悄过去——add() 返回 null 时 toast 说清楚
     * （图已经复制出去了，只是没存进面板历史），并且每次复制都发
     * ACTION_CLIPBOARD_CHANGED 广播，打开的剪贴板面板收到就立刻刷新。
     */
    fun copyImageToClipboard(context: Context, file: File, saveHistory: Boolean = true): Boolean {
        // v7.0：每次复制都记一条——一次截图复制如果在这里出现两次，
        // 说明上游（球手势 / 广播）触发了两次，问题在触发层不在去重层。
        android.util.Log.i(
            "SnapCopyHistory",
            "copyImageToClipboard: ${file.name} saveHistory=$saveHistory " +
                "at=${System.currentTimeMillis()}"
        )
        return try {
            val uri = uriFor(context, file)
            val clip = ClipData.newUri(context.contentResolver, "screenshot", uri)
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(clip)
            var historyOk = true
            if (saveHistory) historyOk = ClipboardHistory.add(context, file) != null
            notifyClipboardChanged(context)
            Toast.makeText(
                context,
                if (historyOk) "已复制" else "已复制，但没存进剪贴板历史",
                Toast.LENGTH_SHORT
            ).show()
            true
        } catch (e: Exception) {
            Toast.makeText(context, "复制失败：${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** v5.0：剪贴板有新内容（图或文字）时广播，面板收到就刷新。 */
    fun notifyClipboardChanged(context: Context) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_CLIPBOARD_CHANGED)
                    .setPackage(context.packageName)
            )
        } catch (_: Exception) {
        }
    }

    /** 把文字放到剪贴板。v5.0：同样发广播，面板收到就刷新（会把这段
     * 文字当临时卡片显示在最前面）。
     * v6.0：同时记进剪贴板历史——之前只放系统剪贴板、不写历史，
     * OCR 复制出来的文字在面板里只是一条临时卡片，再拷别的东西就没了，
     * 用户以为“OCR 复制的文字没进剪贴板记录”。现在每次文字复制都
     * 调 addText（里面自带去重，一模一样的文字不重复存）。 */
    fun copyTextToClipboard(context: Context, text: String): Boolean {
        return try {
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("SnapCopy", text))
            ClipboardHistory.addText(context, text)
            notifyClipboardChanged(context)
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
            true
        } catch (_: Exception) {
            Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** 读当前系统剪贴板里的文字（没有或不是文字就返回 null）。 */
    fun readSystemClipboardText(context: Context): String? {
        return try {
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            clip.getItemAt(0).text?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /** Bitmap 先落到私有缓存，返回文件（不复制、不进历史，调用方自己决定）。 */
    fun saveBitmapFile(context: Context, bitmap: Bitmap): File? {
        val out = File(shotsDir(context), "crop_${System.currentTimeMillis()}.png")
        return try {
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (out.exists() && out.length() > 0) out else null
        } catch (_: Exception) {
            null
        }
    }

    /** Bitmap 先落到私有缓存再复制，内存里不长期留着。 */
    fun copyBitmapToClipboard(context: Context, bitmap: Bitmap): Boolean {
        val out = saveBitmapFile(context, bitmap) ?: return false
        return copyImageToClipboard(context, out, saveHistory = true)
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

    // ---------- v2.0：悬浮小图 / 钉住 / OCR 通知无障碍服务 ----------

    /** 请无障碍服务在当前屏幕上显示悬浮小图（不启动 Activity，不切任务）。 */
    fun notifyThumbnail(context: Context, file: File) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_SHOW_THUMBNAIL)
                    .setPackage(context.packageName)
                    .putExtra(SnapAccessibilityService.EXTRA_PATH, file.absolutePath)
            )
        } catch (_: Exception) {
        }
    }

    /** 请无障碍服务把这张图钉在屏幕上。 */
    fun requestPin(context: Context, file: File) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_PIN_IMAGE)
                    .setPackage(context.packageName)
                    .putExtra(SnapAccessibilityService.EXTRA_PATH, file.absolutePath)
            )
        } catch (_: Exception) {
        }
    }

    /** v4.0：请无障碍服务把这段文字钉在屏幕上（无框，只有文字本身）。 */
    fun requestPinText(context: Context, text: String) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_PIN_TEXT)
                    .setPackage(context.packageName)
                    .putExtra(SnapAccessibilityService.EXTRA_TEXT, text)
            )
        } catch (_: Exception) {
        }
    }

    /** v4.0：请无障碍服务立即截全屏并复制——走服务截，截之前会先藏起
     * 悬浮球 / 悬浮小图 / 钉住图，截出来的图里不会有自己的悬浮窗。 */
    fun requestScreenshotNow(context: Context) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_SCREENSHOT_NOW)
                    .setPackage(context.packageName)
            )
        } catch (_: Exception) {
        }
    }

    /** 请无障碍服务打开剪贴板 overlay。 */
    fun requestClipboardOverlay(context: Context) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_SHOW_CLIPBOARD)
                    .setPackage(context.packageName)
            )
        } catch (_: Exception) {
        }
    }

    /** 请无障碍服务对这张图做 OCR / 扫码，结果用 overlay 面板显示。 */
    fun requestOcr(context: Context, file: File) {
        try {
            context.sendBroadcast(
                Intent(SnapAccessibilityService.ACTION_OCR)
                    .setPackage(context.packageName)
                    .putExtra(SnapAccessibilityService.EXTRA_PATH, file.absolutePath)
            )
        } catch (_: Exception) {
        }
    }

    /** 分享图片（调系统分享面板）。 */
    fun shareImage(context: Context, file: File) {
        try {
            val uri = uriFor(context, file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                Intent.createChooser(intent, "分享截图")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, "分享失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** v7.0：分享文字（OCR 结果页的“分享”用）。只调系统分享面板，
     * 不写剪贴板、不进剪贴板历史——分享不是复制。 */
    fun shareText(context: Context, text: String) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(
                Intent.createChooser(intent, "分享文字")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(context, "分享失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 用户主动点的“保存到相册”：把这一张写进 Pictures/SnapCopy。
     * 平时截屏、复制、裁剪都不会走这里，相册看不到。
     */
    fun saveToGallery(context: Context, file: File): Boolean {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/SnapCopy"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            Toast.makeText(context, "已保存到相册", Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Toast.makeText(context, "保存失败：${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }
}
