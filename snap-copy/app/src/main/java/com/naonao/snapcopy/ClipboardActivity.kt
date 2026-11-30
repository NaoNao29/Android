package com.naonao.snapcopy

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme

/**
 * 剪贴板面板的 Activity 宿主（用户在 App 里主动打开时用）。
 * 真正的 UI 在 ClipboardPanel.kt 里，和无障碍服务里的 overlay 共用同一套。
 * 触发路径（手柄 / 底部）走的是服务里的 overlay，不经过这里，所以不会切任务。
 */
class ClipboardActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                ClipboardPanelContent(onClose = { finish() })
            }
        }
    }
}
