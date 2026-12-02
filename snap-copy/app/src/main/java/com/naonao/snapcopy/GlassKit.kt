package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory

/**
 * v12.2：液态玻璃已删——用户点名：高光渐变、描边、阴影、绿色全不要，
 * 只留快照磨砂。面板底现在只有两样东西：
 *   1. 快照磨砂（PanelBlur，有就用，没有就回退纯底）；
 *   2. 一层纯色半透明深灰底（60% 不透明，无渐变），只保证白字可读。
 * 主色统一回 v11 的蓝 0xFF0A84FF（v12.1 的绿 #00D050 已删）。
 * 球的 SweepGradient 光晕圆环不动——那是小爱灵感球自己的样子，不是玻璃。
 *
 * v12.1 教训（2026-12-03，用户真机）：千万别再给 overlay 窗口加
 * blurBehind（FLAG_BLUR_BEHIND / blurBehindRadius）。ColorOS 认账，
 * 但它不是只模糊窗口后面那一小块——只要有一个带这个 flag 的窗口
 * 挂在屏幕上，整个屏幕（桌面、图标、状态栏）全糊掉。悬浮球是常驻
 * 窗口，球一挂上整屏就糊，什么都没打开也糊。所以真模糊这条路对
 * SnapCopy 的悬浮层彻底走不通，永远别再加回来；磨砂只能走局部快照。
 */
object GlassKit {
    /** 统一主色：v11 的蓝（v12.1 的绿 #00D050 已删，用户要颜色统一）。 */
    val PRIMARY = 0xFF0A84FF.toInt()

    /** 面板底：纯色半透明深灰（60% 不透明），无渐变、无高光、无描边、无阴影。 */
    private val FILL = 0x991F1F22.toInt()

    /** 按钮底：选中/主按钮蓝底 / 未选 60% 不透明灰（纯色，无描边）。 */
    fun buttonBackground(
        context: Context,
        radiusDp: Int,
        selected: Boolean = false
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(if (selected) PRIMARY else 0x993A3A3C.toInt())
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    /** 面板底：只有一层纯色半透明底（圆角），无渐变、无高光、无描边、无阴影。 */
    fun panelBackground(
        context: Context,
        radiusDp: Int,
        cornerRadii: FloatArray? = null
    ): Drawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        return GradientDrawable().apply {
            setColor(FILL)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
        }
    }

    /**
     * v12.1：带快照磨砂的面板底——最底层是模糊后的背后画面（圆角裁过），
     * 上面只盖一层纯色半透明底。frost 是 PanelBlur 算出来的、和面板同尺寸的位图。
     * v12.2：玻璃层（高光渐变 + 描边 + 折射亮边 + 投影）全删，只剩磨砂 + 纯色底。
     */
    fun panelBackgroundWithFrost(
        context: Context,
        radiusDp: Int,
        frost: Bitmap,
        cornerRadii: FloatArray? = null
    ): Drawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        val frostDrawable =
            RoundedBitmapDrawableFactory.create(context.resources, frost).apply {
                cornerRadius = r
                setAntiAlias(true)
            }
        val fill = GradientDrawable().apply {
            setColor(FILL)
            shape = GradientDrawable.RECTANGLE
            setCornerRadii(radii)
        }
        return LayerDrawable(arrayOf<Drawable>(frostDrawable, fill))
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
