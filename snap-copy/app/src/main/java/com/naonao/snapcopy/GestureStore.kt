package com.naonao.snapcopy

import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GestureLibrary
import android.gesture.GesturePoint
import android.gesture.GestureStroke
import java.io.File

/**
 * 自定义手势：android.gesture.GestureLibrary，存在 App 私有文件 gestures 里。
 * 首次启动预置两个手势：Z = 截屏，C = 剪贴板（用代码合成笔画，不用用户先画）。
 */
object GestureStore {

    private fun libraryFile(context: Context): File = File(context.filesDir, "gestures")

    fun loadLibrary(context: Context): GestureLibrary {
        val lib = GestureLibraries.fromFile(libraryFile(context))
        try {
            lib.load()
        } catch (_: Exception) {
        }
        return lib
    }

    fun ensureSeeded(context: Context) {
        val lib = loadLibrary(context)
        if (lib.gestureEntries.isEmpty()) {
            lib.addGesture("Z", synthesizeZ())
            lib.addGesture("C", synthesizeC())
            try {
                lib.save()
            } catch (_: Exception) {
            }
        }
    }

    /** Z：左上 → 右上 → 左下 → 右下，三笔折线。坐标系 0~1000。 */
    private fun synthesizeZ(): Gesture {
        val points = arrayListOf(
            GesturePoint(150f, 150f, 0),
            GesturePoint(850f, 150f, 100),
            GesturePoint(150f, 850f, 200),
            GesturePoint(850f, 850f, 300)
        )
        return Gesture().apply { addStroke(GestureStroke(points)) }
    }

    /** C：从右上沿弧线到右下，半圆。 */
    private fun synthesizeC(): Gesture {
        val points = ArrayList<GesturePoint>()
        var t = 0L
        for (deg in -70..70 step 20) {
            val rad = Math.toRadians(deg.toDouble())
            val x = (550 + 350 * Math.cos(rad)).toFloat()
            val y = (500 + 350 * Math.sin(rad)).toFloat()
            points.add(GesturePoint(x, y, t))
            t += 50
        }
        return Gesture().apply { addStroke(GestureStroke(points)) }
    }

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
