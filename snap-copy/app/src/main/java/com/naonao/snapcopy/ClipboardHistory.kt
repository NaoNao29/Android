package com.naonao.snapcopy

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * v2.0 剪贴板历史：图片 + 文字两种卡片，最多 30 条。
 *
 * - 图片：存在私有缓存 clip_history/ 里（和 v1 一样，不进相册）。
 * - 文字：只存用户在面板里点“保存文字”主动存进来的系统剪贴板文字，
 *   不跑后台剪贴板监听。存在 clip_history/meta.json 里。
 * - 收藏：id 集合也存在 meta.json 里，图片和文字都能收藏。
 * - id：图片用文件名（不含 .png），文字用 text_<时间戳>。
 */
enum class ClipType { IMAGE, TEXT }

data class ClipItem(
    val id: String,
    val type: ClipType,
    val filePath: String?,
    val text: String?,
    val timeMs: Long,
    val favorite: Boolean
)

object ClipboardHistory {
    const val MAX_ITEMS = 30
    private const val TAG = "SnapCopyHistory"

    /**
     * v5.0：从系统剪贴板同步一张图片进历史（面板每次打开都调一次）。
     * 只认 URI 指向的图片（ClipData.getItemAt(0).uri）。同一条 URI
     * 只同步一次（记在 prefs 里），避免每次打开面板都重复存一张。
     * 读不到流（对方 App 没给权限）就跳过、不报错、不造假条目。
     * 返回 true 表示新存了一张。
     */
    fun syncFromSystemClipboard(context: Context): Boolean {
        return try {
            val clipboard =
                context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: return false
            if (clip.itemCount == 0) return false
            val uri: Uri = clip.getItemAt(0).uri ?: return false
            val uriStr = uri.toString()
            if (uriStr == SnapPrefs.lastSyncedClipUri(context)) return false
            val bytes = try {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (e: Exception) {
                Log.w(TAG, "sync clip image unreadable: $e")
                null
            } ?: return false
            if (bytes.size < 1024) return false
            val dir = ScreenshotHelper.historyDir(context)
            val dest = File(dir, "clip_${System.currentTimeMillis()}.png")
            FileOutputStream(dest).use { it.write(bytes) }
            if (!dest.exists() || dest.length() == 0L) return false
            SnapPrefs.setLastSyncedClipUri(context, uriStr)
            trim(context)
            true
        } catch (e: Exception) {
            Log.w(TAG, "syncFromSystemClipboard failed", e)
            false
        }
    }

    /** 系统剪贴板里当前文字（面板用它当一条“临时卡片”，不写入历史）。 */
    fun systemClipboardText(context: Context): String? =
        ScreenshotHelper.readSystemClipboardText(context)

    private fun metaFile(context: Context): File =
        File(ScreenshotHelper.historyDir(context), "meta.json")

    private data class Meta(
        val favorites: MutableSet<String>,
        val texts: MutableList<ClipItem>
    )

    private fun readMeta(context: Context): Meta {
        val favorites = mutableSetOf<String>()
        val texts = mutableListOf<ClipItem>()
        try {
            val file = metaFile(context)
            if (file.exists()) {
                val json = JSONObject(file.readText())
                val favArr = json.optJSONArray("favorites") ?: JSONArray()
                for (i in 0 until favArr.length()) favorites.add(favArr.optString(i))
                val textArr = json.optJSONArray("texts") ?: JSONArray()
                for (i in 0 until textArr.length()) {
                    val obj = textArr.getJSONObject(i)
                    val id = obj.optString("id", "")
                    val text = obj.optString("text", "")
                    if (id.isNotBlank() && text.isNotBlank()) {
                        texts.add(
                            ClipItem(
                                id = id,
                                type = ClipType.TEXT,
                                filePath = null,
                                text = text,
                                timeMs = obj.optLong("timeMs", 0L),
                                favorite = favorites.contains(id)
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
        return Meta(favorites, texts)
    }

    private fun writeMeta(context: Context, meta: Meta) {
        try {
            val json = JSONObject()
            val favArr = JSONArray()
            meta.favorites.forEach { favArr.put(it) }
            json.put("favorites", favArr)
            val textArr = JSONArray()
            for (item in meta.texts) {
                val obj = JSONObject()
                obj.put("id", item.id)
                obj.put("text", item.text ?: "")
                obj.put("timeMs", item.timeMs)
                textArr.put(obj)
            }
            json.put("texts", textArr)
            metaFile(context).writeText(json.toString())
        } catch (_: Exception) {
        }
    }

    /** 图片文件列表（v1 的 API，保留给旧调用方）。 */
    fun list(context: Context): List<File> {
        return ScreenshotHelper.historyDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    /** 全部条目（图片 + 文字），按时间倒序，最多 30 条。 */
    fun listItems(context: Context): List<ClipItem> {
        val meta = readMeta(context)
        val items = mutableListOf<ClipItem>()
        for (file in list(context)) {
            val id = file.nameWithoutExtension
            items.add(
                ClipItem(
                    id = id,
                    type = ClipType.IMAGE,
                    filePath = file.absolutePath,
                    text = null,
                    timeMs = file.lastModified(),
                    favorite = meta.favorites.contains(id)
                )
            )
        }
        items.addAll(meta.texts)
        return items.sortedByDescending { it.timeMs }.take(MAX_ITEMS)
    }

    fun count(context: Context): Int = listItems(context).size

    fun favoriteCount(context: Context): Int = listItems(context).count { it.favorite }

    /** 把一张图存进历史（已在历史目录里的不重复拷）。
     * v5.0：文件名加随机后缀——同一毫秒内连拷两张也不会互相覆盖
     * （之前都是 shot_<毫秒>.png，同一毫秒会丢一张）。
     * 存失败不再悄悄吞掉：Log.e 留一条，调用方能知道历史没写进去
     * （v4 之前这里 catch 后返回 null、调用方也不检查返回值，
     * 历史写失败了用户只看到“已复制”，面板里却永远没图）。 */
    fun add(context: Context, src: File): File? {
        return try {
            val dir = ScreenshotHelper.historyDir(context)
            if (src.parentFile == dir) {
                trim(context)
                return src
            }
            val dest = File(
                dir,
                "shot_${System.currentTimeMillis()}_${(1000..9999).random()}.png"
            )
            src.copyTo(dest, overwrite = true)
            trim(context)
            dest
        } catch (e: Exception) {
            Log.e(TAG, "add failed for ${src.absolutePath}", e)
            null
        }
    }

    /** 存一条文字（去重：和上一条一模一样就不重复存）。 */
    fun addText(context: Context, text: String): ClipItem? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val meta = readMeta(context)
        if (meta.texts.any { it.text == clean }) return null
        val item = ClipItem(
            id = "text_${System.currentTimeMillis()}",
            type = ClipType.TEXT,
            filePath = null,
            text = clean,
            timeMs = System.currentTimeMillis(),
            favorite = false
        )
        meta.texts.add(0, item)
        // 文字太多时删最旧的（收藏的也照删，文字卡不像图片那样占地方，
        // 但总数仍要守 30 条上限）
        while (meta.texts.size > MAX_ITEMS) meta.texts.removeAt(meta.texts.lastIndex)
        writeMeta(context, meta)
        trim(context)
        return item
    }

    fun toggleFavorite(context: Context, id: String): Boolean {
        val meta = readMeta(context)
        val nowFav = if (meta.favorites.contains(id)) {
            meta.favorites.remove(id)
            false
        } else {
            meta.favorites.add(id)
            true
        }
        writeMeta(context, meta)
        return nowFav
    }

    fun isFavorite(context: Context, id: String): Boolean =
        readMeta(context).favorites.contains(id)

    fun trim(context: Context) {
        val items = list(context)
        if (items.size > MAX_ITEMS) {
            val meta = readMeta(context)
            items.drop(MAX_ITEMS).forEach {
                if (!meta.favorites.contains(it.nameWithoutExtension)) it.delete()
            }
        }
    }

    fun delete(context: Context, file: File) {
        try {
            file.delete()
        } catch (_: Exception) {
        }
        val meta = readMeta(context)
        meta.favorites.remove(file.nameWithoutExtension)
        writeMeta(context, meta)
    }

    fun deleteItem(context: Context, item: ClipItem) {
        when (item.type) {
            ClipType.IMAGE -> item.filePath?.let { delete(context, File(it)) }
            ClipType.TEXT -> {
                val meta = readMeta(context)
                meta.texts.removeAll { it.id == item.id }
                meta.favorites.remove(item.id)
                writeMeta(context, meta)
            }
        }
    }

    fun clear(context: Context) {
        list(context).forEach { it.delete() }
        writeMeta(context, Meta(mutableSetOf(), mutableListOf()))
    }
}

/**
 * 相对时间，和用户截图里一样：刚刚 / 5分钟前 / 2小时前 / 昨天 / 周四 / 11-15。
 */
fun formatRelativeTime(timeMs: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timeMs
    if (diff < 60_000L) return "刚刚"
    if (diff < 60 * 60_000L) return "${diff / 60_000L}分钟前"
    val calNow = Calendar.getInstance()
    val calThen = Calendar.getInstance().apply { timeInMillis = timeMs }
    val sameDay = calNow.get(Calendar.YEAR) == calThen.get(Calendar.YEAR) &&
        calNow.get(Calendar.DAY_OF_YEAR) == calThen.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return "${diff / (60 * 60_000L)}小时前"
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    val isYesterday = yesterday.get(Calendar.YEAR) == calThen.get(Calendar.YEAR) &&
        yesterday.get(Calendar.DAY_OF_YEAR) == calThen.get(Calendar.DAY_OF_YEAR)
    if (isYesterday) return "昨天"
    if (diff < 7 * 24 * 60 * 60_000L) {
        val week = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        return week[calThen.get(Calendar.DAY_OF_WEEK) - 1]
    }
    return SimpleDateFormat("MM-dd", Locale.getDefault()).format(java.util.Date(timeMs))
}
