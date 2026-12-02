package com.naonao.snapcopy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import java.io.File

/**
 * v12.1：局部快照磨砂——Figma Frost 100 的本地实现（图一/图二）。
 *
 * 做法：给面板拍一张“背后”的图（root 截屏，悬浮层先藏起来），只取面板
 * 那块矩形，1/8 下采样 + 3 遍 box blur 再放大回来——背景变成柔和的色块
 * （图一里绿/蓝光晕透出来的样子就是这么来的），再盖一层 60% 不透明
 * 的深色 + 高光描边（GlassKit），就是 Figma 玻璃。
 *
 * 和 v12.0 的系统 blurBehind 的区别：那是系统级的、ColorOS 一认账就
 * 整屏都糊（v12.0 翻车）；这是我们自己截一张、只模糊面板那一小块，
 * 别的区域一个像素都不动。代价：快照不是实时的——面板开着的时候底下
 * App 滚了、视频动了，磨砂还是开那一刻的样子，要等下次打开/移动/
 * 改大小重拍才更新（诚实说明，写在 README 里）。
 *
 * boxBlur 是从 ImageEditorView 搬过来的（原私有方法，算法一字不动），
 * 两边共用一份，不再各写一份。
 */
object PanelBlur {

    /** 一遍可分离 box blur：横向 + 纵向各一次滑动窗口均值滤波，O(w*h)。
     * 边缘用夹取复制（clamp），四个通道分别求和再除。 */
    fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        val div = radius * 2 + 1
        // 横向：每行滑动窗口
        for (y in 0 until h) {
            val row = y * w
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = pixels[row + i.coerceIn(0, w - 1)]
                aSum += c ushr 24
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = ((aSum / div) shl 24) or ((rSum / div) shl 16) or
                    ((gSum / div) shl 8) or (bSum / div)
                val remove = pixels[row + (x - radius).coerceIn(0, w - 1)]
                val add = pixels[row + (x + radius + 1).coerceIn(0, w - 1)]
                aSum += (add ushr 24) - (remove ushr 24)
                rSum += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
                bSum += (add and 0xFF) - (remove and 0xFF)
            }
        }
        // 纵向：每列滑动窗口
        for (x in 0 until w) {
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = tmp[i.coerceIn(0, h - 1) * w + x]
                aSum += c ushr 24
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (y in 0 until h) {
                pixels[y * w + x] = ((aSum / div) shl 24) or ((rSum / div) shl 16) or
                    ((gSum / div) shl 8) or (bSum / div)
                val remove = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                val add = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                aSum += (add ushr 24) - (remove ushr 24)
                rSum += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
                bSum += (add and 0xFF) - (remove and 0xFF)
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * 对内存位图里的一块区域做强磨砂。rect 是 src 内的像素坐标。
     * 边距向外多取 min(w,h)/6（边缘模糊才不会露生边）；1/8 下采样后
     * 3 遍半径 12 的 box blur（在 1/8 分辨率下相当于全尺寸约 96px
     * 的模糊半径，字和图标全糊成色块，Frost 100 的强度），再放大回
     * 矩形尺寸。返回 null 说明区域无效（调用方用半透明底兜底）。
     */
    fun frostFromBitmap(src: Bitmap, rect: Rect): Bitmap? {
        if (src.isRecycled || rect.width() <= 0 || rect.height() <= 0) return null
        return try {
            val margin = maxOf(8, minOf(rect.width(), rect.height()) / 6)
            val crop = Rect(
                (rect.left - margin).coerceAtLeast(0),
                (rect.top - margin).coerceAtLeast(0),
                (rect.right + margin).coerceAtMost(src.width),
                (rect.bottom + margin).coerceAtMost(src.height)
            )
            if (crop.width() <= 0 || crop.height() <= 0) return null
            var small = Bitmap.createBitmap(src, crop.left, crop.top, crop.width(), crop.height())
            small = Bitmap.createScaledBitmap(
                small,
                maxOf(1, crop.width() / 8),
                maxOf(1, crop.height() / 8),
                true
            )
            repeat(3) {
                val blurred = boxBlur(small, 12)
                if (blurred !== small) small.recycle()
                small = blurred
            }
            val out = Bitmap.createScaledBitmap(small, rect.width(), rect.height(), true)
            if (out !== small) small.recycle()
            out
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 从整屏截图文件做磨砂。rect 是屏幕像素坐标（物理屏），screenW/H
     * 是物理屏尺寸。先按最长边 720px 降采样解码（够磨砂用，不用全尺寸），
     * 再把矩形按同一比例换算进去。返回的位图正好是矩形大小。
     */
    fun frostFromFile(file: File, rect: Rect, screenW: Int, screenH: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 720) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val full = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val scale = full.width.toFloat() / screenW
            val r = Rect(
                (rect.left * scale).toInt(),
                (rect.top * scale).toInt(),
                (rect.right * scale).toInt(),
                (rect.bottom * scale).toInt()
            )
            val out = frostFromBitmap(full, r)
            full.recycle()
            out
        } catch (_: Exception) {
            null
        }
    }
}
