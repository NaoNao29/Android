package com.naonao.snapcopy

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.GlassButton
import com.naonao.snapcopy.ui.GlassCard
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 剪贴板面板：半透明悬浮在当前 App 上面（Translucent 主题）。
 * 点缩略图 = 重新复制；按住拖出来松手 = 先放进剪贴板，再让无障碍服务往
 * 当前输入框粘贴（拖拽当粘贴）；右上角 × = 删除。
 * 注意：面板底下是别的 App 的画面，Haze 模糊不到它，所以这里只用半透明底，
 * 玻璃模糊只用在 App 自己的设置页里。
 */
class ClipboardActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { PanelScreen() }
    }

    @Composable
    private fun PanelScreen() {
        val hazeState: HazeState = rememberHazeState(true)
        var items by remember { mutableStateOf<List<File>>(emptyList()) }
        var dragging by remember { mutableStateOf(false) }

        LaunchedEffect(Unit) {
            items = withContext(Dispatchers.IO) { ClipboardHistory.list(this@ClipboardActivity) }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.35f))
                .padding(16.dp)
        ) {
            GlassCard(hazeState = hazeState) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("剪贴板", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        GlassButton(text = "关闭", onClick = { finish() })
                    }
                    Text(
                        if (dragging) "松手就粘贴到当前输入框" else "点一下重新复制 · 按住拖出来松手粘贴",
                        fontSize = 13.sp,
                        color = Color(0xFF4A5A52),
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }

            if (items.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(top = 24.dp),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Text("还没有复制过的图片", color = Color.White, fontSize = 15.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(top = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(items, key = { it.absolutePath }) { file ->
                        ThumbnailItem(
                            file = file,
                            onTap = {
                                ScreenshotHelper.copyImageToClipboard(
                                    this@ClipboardActivity, file, saveHistory = false
                                )
                            },
                            onDragStart = { dragging = true },
                            onDragEnd = {
                                dragging = false
                                // 拖拽当粘贴：先放进剪贴板，再请无障碍服务粘贴
                                ScreenshotHelper.copyImageToClipboard(
                                    this@ClipboardActivity, file, saveHistory = false
                                )
                                SnapAccessibilityService.requestPaste(this@ClipboardActivity)
                            },
                            onDelete = {
                                ClipboardHistory.delete(this@ClipboardActivity, file)
                                items = items - file
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                horizontalArrangement = Arrangement.End
            ) {
                GlassButton(
                    text = "清空全部",
                    onClick = {
                        ClipboardHistory.clear(this@ClipboardActivity)
                        items = emptyList()
                        Toast.makeText(this@ClipboardActivity, "已清空", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    @Composable
    private fun ThumbnailItem(
        file: File,
        onTap: () -> Unit,
        onDragStart: () -> Unit,
        onDragEnd: () -> Unit,
        onDelete: () -> Unit
    ) {
        var bitmap by remember(file) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(file) {
            bitmap = withContext(Dispatchers.IO) {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                } catch (_: Exception) {
                    null
                }
            }
        }
        Box(
            modifier = Modifier
                .aspectRatio(0.6f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White.copy(alpha = 0.25f))
                .pointerInput(file) {
                    detectTapGestures(onTap = { onTap() })
                }
                .pointerInput(file) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { onDragStart() },
                        onDragEnd = { onDragEnd() },
                        onDragCancel = { onDragEnd() },
                        onDrag = { _, _ -> }
                    )
                }
        ) {
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "已复制的图片",
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { onDelete() },
                contentAlignment = Alignment.Center
            ) {
                Text("×", color = Color.White, fontSize = 14.sp)
            }
        }
    }
}
