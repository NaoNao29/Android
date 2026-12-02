package com.naonao.snapcopy

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import kotlin.math.roundToInt

/**
 * v11.0：液态玻璃（iOS 27 风格，Android overlay 能做到的近似版），
 * 只用在 App 外的悬浮层（悬浮球除外，它是手绘的；App 内设置页不用）。
 *
 * 先说清楚上限：真正的 iOS 27 液态玻璃是实时折射底下画面的——
 * Android overlay 窗口拿不到底下画面的实时像素（除非不停截屏，
 * 又卡又耗电），所以这里做的是同一套玻璃语言的近似：磨砂半透明
 * + 顶部柔和高光 + 1px 淡描边 + 大圆角 + 弹簧动画。视觉上是液态
 * 玻璃，但不是真折射，不要对外声称是。
 */
object GlassKit {

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    /**
     * 玻璃面板底：半透明深色填充 + 1px 淡描边 + 顶部柔和高光渐变
     * （上亮下暗，像光从上面照下来）。cornerRadii 为 null 时用统一圆角
     * radiusDp；传了就按数组来（比如编辑器工具栏只要上面两个角圆）。
     */
    fun panelBackground(
        context: Context,
        radiusDp: Int,
        cornerRadii: FloatArray? = null,
        fillColor: Int = 0xD81F1F22.toInt()
    ): Drawable {
        val r = dp(context, radiusDp).toFloat()
        val radii = cornerRadii ?: floatArrayOf(r, r, r, r, r, r, r, r)
        val fill = GradientDrawable().apply {
            setColor(fillColor.toInt())
            // 注意：这里不能写 cornerRadii = radii——参数就叫 cornerRadii，
            // Kotlin 会先解析成参数（val），报“val 不能重赋值”；用显式 setter。
            setCornerRadii(radii)
            setStroke(dp(context, 1), 0x40FFFFFF.toInt())
        }
        // 顶部高光：白 18% → 透明，整块渐变铺满（圆角和填充同一套，
        // 角上不会露白边），视觉上就是顶边亮、越往下越暗。
        val highlight = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x2EFFFFFF.toInt(), 0x00FFFFFF)
        ).apply {
            setCornerRadii(radii)
        }
        return LayerDrawable(arrayOf(fill, highlight))
    }

    /** 玻璃按钮底：半透明填充 + 淡描边；selected 时变蓝色（选中态）。 */
    fun buttonBackground(
        context: Context,
        radiusDp: Int,
        selected: Boolean = false,
        fillColor: Int = 0xFF3A3A3C.toInt()
    ): Drawable {
        return GradientDrawable().apply {
            setColor(if (selected) 0xFF0A84FF.toInt() else fillColor.toInt())
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), 0x33FFFFFF.toInt())
        }
    }
}
