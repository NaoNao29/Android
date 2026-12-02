package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory

/**
 * v12.1：按用户发的 Figma Glass 参数重做（图二/图三，她 2026-11-28
 * 发的同一套参数，微信插件那时也用过），这次再按图一的登录卡统一
 * 全悬浮层的玻璃语言 + 主色（范围：全部悬浮层——球、小图、裁剪条、
 * 剪贴板、OCR、编辑器、钉住；App 内的设置页不动）：
 *   Refraction（折射）31 —— 边缘轻微扭曲：真折射 overlay 做不到
 *     （拿不到底下画面的像素），用一圈更亮、稍宽（2px、15% 白、
 *     往里收 1px）的内描边近似“边缘弯了一下”的亮边。
 *   Depth（深度）20 —— 立体厚度：面板 elevation 16dp 柔和投影
 *     （applyDepth；只在窗口有富余空间的面板上生效，见下）。
 *   Dispersion（色散）0 —— 避免彩虹色：高光只用白色，不带任何彩色。
 *   Frost（磨砂）100 —— 毛玻璃核心：面板底色大幅透亮（v11 是
 *     0xD8 = 84% 不透明，这版 0x99 = 60%），底下画面透过来就是磨砂感；
 *     v12.1 再加局部快照磨砂（PanelBlur）：面板打开前先截一张屏，只
 *     模糊面板那一小块当底，图一里绿/蓝光晕透出来的样子就是它。
 *     v12.0 还试过系统级背后模糊 blurBehindRadius 28，结果 ColorOS
 *     认账了、但整屏都糊了（见下），v12.1 已彻底删掉。
 *   Light（光强）45 —— 边缘高光亮度：顶部高光 45% 白、描边 35% 白。
 *   主色（图一登录按钮采样 #00D050）：全悬浮层唯一主色——主按钮
 *     （OCR“复制已选”、编辑器“完成”、裁剪条“复制”）、选中态
 *     （词片、工具按钮、剪贴板 tab）都用它，白字。
 *
 * v12.1 教训（2026-12-03，用户真机）：千万别再给 overlay 窗口加
 * blurBehind（FLAG_BLUR_BEHIND / blurBehindRadius）。ColorOS 认账，
 * 但它不是只模糊窗口后面那一小块——只要有一个带这个 flag 的窗口
 * 挂在屏幕上，整个屏幕（桌面、图标、状态栏）全糊掉。悬浮球是常驻
 * 窗口，球一挂上整屏就糊，什么都没打开也糊。所以真模糊这条路对
 * SnapCopy 的悬浮层彻底走不通，永远别再加回来；磨砂只能走局部快照。
 */
object GlassKit {
    /** 面板底色：60% 不透明深灰（v11：0xD8 = 84%，底下几乎透不过来）。 */
    private val FILL = 0x991F1F22.toInt()
    /** 描边：35% 白（Light 45；v11：25%）。 */
    private val STROKE = 0x59FFFFFF.toInt()
    /** 顶部高光：45% 白渐变到透明（Light 45；v11：18%）。 */
    private val TOP_HIGHLIGHT = 0x73FFFFFF.toInt()
    /** 折射近似：2px 内描边 15% 白（Refraction 31；Dispersion 0，只用白）。 */
    private val RIM = 0x26FFFFFF.toInt()
    /** 拖动中“抬起”态的高光：描边和高光都更亮一档（见 panelBackground lifted）。 */
    private val STROKE_LIFTED = 0x99FFFFFF.toInt()
    private val TOP_HIGHLIGHT_LIFTED = 0x99FFFFFF.toInt()
    /** 主色：图一登录按钮绿 #00D050（采样值），全悬浮层唯一主色。 */
    val PRIMARY_GREEN = 0xFF00D050.toInt()

    /**
     * 玻璃的四层（底 + 描边 + 顶部高光 + 折射亮边），panelBackground 和
     * panelBackgroundWithFrost 共用，免得两处各写一份改漏。
     * lifted = 拖动中的“抬起”态：描边和高光更亮，看着像浮起来了。
     */
    private fun glassLayers(
        context: Context,
        radii: FloatArray,
        lifted: Boolean = false
    ): Array<Drawable> {
        val fill = GradientDrawable().apply {
            setColor(FILL)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
        }
        val stroke = GradientDrawable().apply {
            setColor(0x00000000)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            setStroke(dp(context, 1), if (lifted) STROKE_LIFTED else STROKE)
        }
        val highlight = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(if (lifted) TOP_HIGHLIGHT_LIFTED else TOP_HIGHLIGHT, 0x00FFFFFF)
        }
        val rim = GradientDrawable().apply {
            setColor(0x00000000)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
            setStroke(dp(context, 2), RIM)
        }
        return arrayOf(fill, stroke, highlight, rim)
    }

    /** 液态玻璃面板底：半透明底 + 描边 + 顶部高光 + 折射亮边。 */
    fun panelBackground(
        context: Context,
        radiusDp: Int,
        cornerRadii: FloatArray? = null,
        lifted: Boolean = false
    ): LayerDrawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        return LayerDrawable(glassLayers(context, radii, lifted)).apply {
            // 折射亮边往里收 1px，亮边更贴合面板边缘。
            setLayerInset(3, dp(context, 1), dp(context, 1), dp(context, 1), dp(context, 1))
        }
    }

    /**
     * v12.1：带快照磨砂的玻璃底——最底层是模糊后的背后画面（圆角裁过），
     * 上面还是同一套玻璃层（60% 透底 + 高光 + 描边 + 折射亮边）。
     * frost 是 PanelBlur 算出来的、和面板同尺寸的位图。
     */
    fun panelBackgroundWithFrost(
        context: Context,
        radiusDp: Int,
        frost: Bitmap,
        cornerRadii: FloatArray? = null,
        lifted: Boolean = false
    ): LayerDrawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        val frostDrawable =
            RoundedBitmapDrawableFactory.create(context.resources, frost).apply {
                cornerRadius = r
                setAntiAlias(true)
            }
        val layers = arrayOf<Drawable>(frostDrawable) + glassLayers(context, radii, lifted)
        return LayerDrawable(layers).apply {
            // 折射亮边往里收 1px（现在是第 4 层，下标 4）。
            setLayerInset(4, dp(context, 1), dp(context, 1), dp(context, 1), dp(context, 1))
        }
    }

    /** 玻璃按钮底：选中/主按钮绿底 / 未选 60% 不透明灰（v11：84% 不透明灰）。 */
    fun buttonBackground(
        context: Context,
        radiusDp: Int,
        selected: Boolean = false
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (selected) PRIMARY_GREEN else 0x993A3A3C.toInt())
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), 0x40FFFFFF.toInt())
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
