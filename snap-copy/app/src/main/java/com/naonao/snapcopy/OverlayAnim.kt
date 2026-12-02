package com.naonao.snapcopy

import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator

/**
 * v12.1：overlay 统一动效（图一/图二的 Figma 玻璃语言，全悬浮层同一套手感）。
 * 全部只动 GPU 变换（scale / alpha / translation），不碰布局、不调窗口，
 * 60fps。打开统一 220ms Overshoot(1.4) 弹簧（animateAppear，本来就有，
 * 这次补齐到每个 overlay）。
 *
 * 关闭一律同步移除、不播淡出——150~160ms 的关闭淡出就是“关时闪一下”
 * 的元凶（剪贴板 v8、小图 v11、OCR v12 三次都是它），动效只做在
 * 打开 / 按压 / 拖动 / 切换上，关闭不碰。
 */
object OverlayAnim {
    private val overshoot = OvershootInterpolator(1.4f)

    /**
     * 按压回缩：按下缩到 scale、松手弹簧弹回 1。返回 false，不吞点击，
     * 已有的 OnClickListener 照样触发。只给没有自己触摸监听的按钮/格子用；
     * 已有触摸监听的（小图图片、拖动条、钉住内容）直接在原监听里做缩放。
     */
    fun pressFeedback(view: View, scale: Float = 0.95f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate().scaleX(scale).scaleY(scale).setDuration(90).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(180)
                        .setInterpolator(overshoot).start()
                }
            }
            false
        }
    }

    /** 小弹一下：从 from 缩放到 1（220ms 弹簧），用于选中切换、编辑器回来时的小图。 */
    fun springPop(view: View, from: Float = 0.94f) {
        view.animate().cancel()
        view.scaleX = from
        view.scaleY = from
        view.animate().scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(overshoot).start()
    }

    /** 工具行切换：显示时淡入 150ms，隐藏直接 GONE（不播淡出，和关闭一个道理）。 */
    fun showRowFade(row: View) {
        if (row.visibility != View.VISIBLE) {
            row.visibility = View.VISIBLE
            row.alpha = 0f
            row.animate().alpha(1f).setDuration(150).start()
        }
    }
}
