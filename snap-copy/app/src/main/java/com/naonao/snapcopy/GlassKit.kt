package com.naonao.snapcopy

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.WindowManager

/**
 * v12.0：按用户发的 Figma Glass 参数重做（图二/图三，她 2026-11-28
 * 发的同一套参数，微信插件那时也用过）：
 *   Refraction（折射）31 —— 边缘轻微扭曲：真折射 overlay 做不到
 *     （拿不到底下画面的像素），用一圈更亮、稍宽（2px、15% 白、
 *     往里收 1px）的内描边近似“边缘弯了一下”的亮边。
 *   Depth（深度）20 —— 立体厚度：面板 elevation 16dp 柔和投影
 *     （applyDepth；只在窗口有富余空间的面板上生效，见下）。
 *   Dispersion（色散）0 —— 避免彩虹色：高光只用白色，不带任何彩色。
 *   Frost（磨砂）100 —— 毛玻璃核心：面板底色大幅透亮（v11 是
 *     0xD8 = 84% 不透明，这版 0x99 = 60%），再叠加系统级背后模糊
 *     blurBehindRadius 28（applyBehindBlur，API 31+，ColorOS 未必
 *     认账——best-effort，见 applyBehindBlur 的注释）。
 *   Light（光强）45 —— 边缘高光亮度：顶部高光 45% 白、描边 35% 白。
 *
 * 诚实上限：overlay 窗口拿不到底下画面的实时像素，真折射/真磨砂
 * 做不到；blurBehind 是 Android 唯一的系统级背后模糊（ColorOS
 * 可能忽略，忽略时退回半透明 + 高光的近似，不报错、不自己截屏
 * 造假模糊）。小图/剪贴板窗口是紧包内容的，elevation 投影会被
 * 窗口边裁掉，所以 Depth 只给 OCR 卡片、编辑器工具栏、裁剪条
 * （都在全屏根里，周围有地方落投影）。
 */
object GlassKit {
    /** Frost 100 的系统级背后模糊半径（px；28px 在 3 倍屏上约 9dp，
     * 系统自己还会再柔化）。 */
    const val BLUR_BEHIND_RADIUS = 28

    /** 面板底色：60% 不透明深灰（v11：0xD8 = 84%，底下几乎透不过来）。 */
    private val FILL = 0x991F1F22.toInt()
    /** 描边：35% 白（Light 45；v11：25%）。 */
    private val STROKE = 0x59FFFFFF.toInt()
    /** 顶部高光：45% 白渐变到透明（Light 45；v11：18%）。 */
    private val TOP_HIGHLIGHT = 0x73FFFFFF.toInt()
    /** 折射近似：2px 内描边 15% 白（Refraction 31；Dispersion 0，只用白）。 */
    private val RIM = 0x26FFFFFF.toInt()

    /** 液态玻璃面板底：半透明底 + 描边 + 顶部高光 + 折射亮边。 */
    fun panelBackground(
        context: Context,
        radiusDp: Int,
        cornerRadii: FloatArray? = null
    ): LayerDrawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        val fill = GradientDrawable().apply {
            setColor(FILL)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
        }
        val stroke = GradientDrawable().apply {
            setColor(0x00000000)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            setStroke(dp(context, 1), STROKE)
        }
        val highlight = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(TOP_HIGHLIGHT, 0x00FFFFFF)
        }
        val rim = GradientDrawable().apply {
            setColor(0x00000000)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            setStroke(dp(context, 2), RIM)
        }
        return LayerDrawable(arrayOf(fill, stroke, highlight, rim)).apply {
            // 折射亮边往里收 1px，亮边更贴合面板边缘。
            setLayerInset(3, dp(context, 1), dp(context, 1), dp(context, 1), dp(context, 1))
        }
    }

    /** 玻璃按钮底：选中蓝底 / 未选 60% 不透明灰（v11：84% 不透明灰）。 */
    fun buttonBackground(
        context: Context,
        radiusDp: Int,
        selected: Boolean = false
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (selected) 0xFF0A84FF.toInt() else 0x993A3A3C.toInt())
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), 0x40FFFFFF.toInt())
        }
    }

    /**
     * v12.0：Frost 100 的真模糊——Android 12+ 的系统级背后模糊
     * （blurBehindRadius + FLAG_BLUR_BEHIND）。ColorOS 未必认账
     * （系统厂商可以忽略 blurBehind），认不认账都不报错；不认账时
     * 退回半透明 + 高光的近似。绝不自己截屏造假模糊。
     * 在 overlayParams / fullScreenOverlayParams 里统一调，所有
     * overlay 窗口（球、小图、裁剪条、剪贴板、OCR、编辑器、钉住）
     * 都带上。
     */
    fun applyBehindBlur(params: WindowManager.LayoutParams) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        try {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            params.blurBehindRadius = BLUR_BEHIND_RADIUS
        } catch (_: Exception) {
        }
    }

    /**
     * v12.0：Depth 20——立体厚度，面板 16dp 柔和投影。只在窗口有
     * 富余空间的面板上调（OCR 卡、编辑器工具栏、裁剪条都在全屏根里，
     * 周围有地方落投影；小图/剪贴板窗口紧包内容，投影会被窗口边裁掉，
     * 那两处不调）。背景是 LayerDrawable，第一层圆角矩形提供 outline。
     */
    fun applyDepth(view: View, context: Context) {
        view.elevation = dp(context, 16).toFloat()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
