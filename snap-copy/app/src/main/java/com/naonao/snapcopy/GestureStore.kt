package com.naonao.snapcopy

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * v2.0 手势存储：不再用已废弃的 android.gesture.GestureLibrary。
 * 模板存在 App 私有文件 gestures.json 里，一个名字存 3 个样本（画 3 遍录的），
 * 识别用 GestureRecognizer（$1 风格）比对，分数 0~1。
 *
 * 迁移：v1 的旧文件 `gestures`（android.gesture 二进制格式）如果还在，
 * 留着不动、不删，v2 只认 gestures.json；首次没有 json 就按默认种子生成。
 * 预置：Z = 截屏，C = 剪贴板。种子是手绘风格的点列（带中间点），
 * 不是 v1 那种只有 4 个角的合成笔画。
 */
data class GestureTemplate(val name: String, val samples: List<List<RecogPoint>>)

object GestureStore {

    private fun storeFile(context: Context): File = File(context.filesDir, "gestures.json")

    /** 旧 v1 文件还在就留着，别删（用户万一要回退 v1 还能用）。 */
    @Suppress("unused")
    fun legacyFileExists(context: Context): Boolean = File(context.filesDir, "gestures").exists()

    fun loadTemplates(context: Context): List<GestureTemplate> {
        val file = storeFile(context)
        if (!file.exists()) {
            val seeded = defaultTemplates()
            saveTemplates(context, seeded)
            return seeded
        }
        return try {
            val json = JSONObject(file.readText())
            val arr = json.optJSONArray("templates") ?: return defaultTemplates()
            val out = mutableListOf<GestureTemplate>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.optString("name", "")
                if (name.isBlank()) continue
                val samplesArr = obj.optJSONArray("samples") ?: JSONArray()
                val samples = mutableListOf<List<RecogPoint>>()
                for (s in 0 until samplesArr.length()) {
                    val ptsArr = samplesArr.optJSONArray(s) ?: continue
                    val pts = mutableListOf<RecogPoint>()
                    for (p in 0 until ptsArr.length()) {
                        val pair = ptsArr.optJSONArray(p) ?: continue
                        if (pair.length() >= 2) {
                            pts.add(RecogPoint(pair.optDouble(0).toFloat(), pair.optDouble(1).toFloat()))
                        }
                    }
                    if (pts.size >= 3) samples.add(pts)
                }
                if (samples.isNotEmpty()) out.add(GestureTemplate(name, samples))
            }
            if (out.isEmpty()) defaultTemplates() else out
        } catch (_: Exception) {
            defaultTemplates()
        }
    }

    fun saveTemplates(context: Context, templates: List<GestureTemplate>) {
        try {
            val root = JSONObject()
            root.put("version", 1)
            val arr = JSONArray()
            for (t in templates) {
                val obj = JSONObject()
                obj.put("name", t.name)
                val samplesArr = JSONArray()
                for (sample in t.samples) {
                    val ptsArr = JSONArray()
                    for (p in sample) {
                        val pair = JSONArray()
                        pair.put(p.x.toDouble())
                        pair.put(p.y.toDouble())
                        ptsArr.put(pair)
                    }
                    samplesArr.put(ptsArr)
                }
                obj.put("samples", samplesArr)
                arr.put(obj)
            }
            root.put("templates", arr)
            storeFile(context).writeText(root.toString())
        } catch (_: Exception) {
        }
    }

    /** 保存/替换一个名字的全部样本（重录就是拿 3 个新样本替换旧的）。 */
    fun putTemplate(context: Context, name: String, samples: List<List<RecogPoint>>) {
        if (name.isBlank() || samples.isEmpty()) return
        val templates = loadTemplates(context).toMutableList()
        templates.removeAll { it.name == name }
        templates.add(GestureTemplate(name, samples))
        saveTemplates(context, templates)
    }

    fun removeGesture(context: Context, name: String) {
        val templates = loadTemplates(context).filter { it.name != name }
        saveTemplates(context, templates)
    }

    fun renameGesture(context: Context, oldName: String, newName: String) {
        if (newName.isBlank() || newName == oldName) return
        val templates = loadTemplates(context).map {
            if (it.name == oldName) GestureTemplate(newName, it.samples) else it
        }
        saveTemplates(context, templates)
    }

    fun ensureSeeded(context: Context) {
        loadTemplates(context)
    }

    /** 用同一套模板识别，返回按分数排好的预测（可能为空）。 */
    fun recognize(context: Context, points: List<RecogPoint>): List<RecogPrediction> {
        val flat = loadTemplates(context).flatMap { t ->
            t.samples.map { sample -> t.name to sample }
        }
        return GestureRecognizer.recognize(points, flat)
    }

    /** Z：上横 → 斜线 → 下横，每段带中间点，像手画的。坐标系 0~1000。 */
    private fun seedZ(): List<List<RecogPoint>> {
        fun line(x1: Float, y1: Float, x2: Float, y2: Float, steps: Int): List<RecogPoint> =
            (0..steps).map { i ->
                val t = i.toFloat() / steps
                RecogPoint(x1 + t * (x2 - x1), y1 + t * (y2 - y1))
            }
        val stroke = line(150f, 150f, 850f, 150f, 6) +
            line(850f, 150f, 150f, 850f, 8).drop(1) +
            line(150f, 850f, 850f, 850f, 6).drop(1)
        // 3 个样本：轻微抖动，模拟三遍手画的差别
        return listOf(
            stroke,
            stroke.map { RecogPoint(it.x + 18f, it.y - 12f) },
            stroke.map { RecogPoint(it.x - 15f, it.y + 20f) }
        )
    }

    /** C：从右上沿弧线到右下，半圆，带中间点。 */
    private fun seedC(): List<List<RecogPoint>> {
        fun arc(cx: Float, cy: Float, r: Float, shiftX: Float, shiftY: Float): List<RecogPoint> {
            val pts = mutableListOf<RecogPoint>()
            for (deg in -70..70 step 10) {
                val rad = Math.toRadians(deg.toDouble())
                pts.add(
                    RecogPoint(
                        (cx + r * Math.cos(rad)).toFloat() + shiftX,
                        (cy + r * Math.sin(rad)).toFloat() + shiftY
                    )
                )
            }
            return pts
        }
        return listOf(
            arc(550f, 500f, 350f, 0f, 0f),
            arc(550f, 500f, 330f, 15f, -10f),
            arc(550f, 500f, 370f, -12f, 12f)
        )
    }

    fun defaultTemplates(): List<GestureTemplate> = listOf(
        GestureTemplate("Z", seedZ()),
        GestureTemplate("C", seedC())
    )

    // ---------- 调试日志 ----------

    private fun debugFile(context: Context): File = File(context.filesDir, "gesture_debug.log")

    /** 调试图：最近 20 条尝试，时间 + 识别名 + 分数 + 是否触发。 */
    fun logAttempt(context: Context, text: String) {
        try {
            val file = debugFile(context)
            val lines = if (file.exists()) file.readLines().toMutableList() else mutableListOf()
            val stamp = java.text.SimpleDateFormat(
                "HH:mm:ss", java.util.Locale.getDefault()
            ).format(java.util.Date())
            lines.add(0, "$stamp $text")
            file.writeText(lines.take(20).joinToString("\n"))
        } catch (_: Exception) {
        }
    }

    fun readLog(context: Context): List<String> {
        return try {
            val file = debugFile(context)
            if (file.exists()) file.readLines() else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
