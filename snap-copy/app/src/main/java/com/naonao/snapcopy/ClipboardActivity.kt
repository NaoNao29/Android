package com.naonao.snapcopy

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity

/**
 * 剪贴板面板的 Activity 宿主（用户在 App 里主动打开时用）。
 * 真正的 UI 在 ClipboardPanel.kt 里（v4.0 纯 View 实现），和无障碍服务里的
 * overlay 共用同一套。触发路径（悬浮球 / 底部）走的是服务里的 overlay，
 * 不经过这里，所以不会切任务。
 */
class ClipboardActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF121212.toInt())
        }
        val panel = ClipboardPanelView(this) { finish() }
        root.addView(
            panel,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                val m = (12 * resources.displayMetrics.density).toInt()
                setMargins(m, m, m, m)
            }
        )
        setContentView(root)
    }
}
