package com.naonao.snapcopy

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.naonao.snapcopy.ui.GlassButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 模式 B：先在真屏上画框，再截框里。
 * 关键点：松手后先把本页的遮罩藏起来，等 250ms 再截屏，
 * 否则截到的图里会有我们自己的遮罩和框。
 * 本页全屏铺满（不留系统栏），手指坐标就是屏幕坐标，直接拿来裁。
 */
class DrawRectActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent { DrawScreen() }
    }

    @Composable
    private fun DrawScreen() {
        var rect by remember { mutableStateOf<Rect?>(null) }
        var capturing by remember { mutableStateOf(false) }
        var showUi by remember { mutableStateOf(true) }

        // 松手后：藏遮罩 → 等一等 → 截屏 → 按框裁 → 复制 → 关掉
        LaunchedEffect(capturing) {
            if (!capturing) return@LaunchedEffect
            showUi = false
            delay(250)
            val target = rect
            if (target == null || target.width < 10 || target.height < 10) {
                Toast.makeText(this@DrawRectActivity, "框太小了", Toast.LENGTH_SHORT).show()
                finish()
                return@LaunchedEffect
            }
            val file = withContext(Dispatchers.IO) {
                ScreenshotHelper.takeScreenshot(this@DrawRectActivity)
            }
            if (file == null) {
                Toast.makeText(this@DrawRectActivity, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                finish()
                return@LaunchedEffect
            }
            val cropped = withContext(Dispatchers.IO) {
                ScreenshotHelper.cropBitmap(
                    file,
                    target.left.toInt(), target.top.toInt(),
                    target.width.toInt(), target.height.toInt()
                )
            }
            if (cropped == null) {
                Toast.makeText(this@DrawRectActivity, "裁剪失败", Toast.LENGTH_SHORT).show()
            } else {
                ScreenshotHelper.copyBitmapToClipboard(this@DrawRectActivity, cropped)
                cropped.recycle()
            }
            file.delete()
            finish()
        }

        if (!showUi) {
            // 截屏前这 250ms 屏幕上什么都不留
            Box(modifier = Modifier.fillMaxSize().background(Color.Transparent))
            return
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    var start = Offset.Zero
                    detectDragGestures(
                        onDragStart = { offset ->
                            start = offset
                            rect = Rect(offset, offset)
                        },
                        onDragEnd = {
                            if (rect != null) capturing = true
                        },
                        onDragCancel = { },
                        onDrag = { change, _ ->
                            change.consume()
                            rect = Rect(
                                min(start.x, change.position.x),
                                min(start.y, change.position.y),
                                max(start.x, change.position.x),
                                max(start.y, change.position.y)
                            )
                        }
                    )
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val current = rect
                val dim = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(Offset.Zero, size))
                    if (current != null) addRect(current)
                }
                drawPath(dim, Color.Black.copy(alpha = 0.55f))
                if (current != null) {
                    drawRect(
                        Color.White, topLeft = current.topLeft,
                        size = current.size, style = Stroke(width = 3.dp.toPx())
                    )
                }
            }
            Text(
                "拖出要截的框，松手就复制",
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 64.dp)
            )
            GlassButton(
                text = "取消",
                onClick = { finish() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 48.dp)
            )
        }
    }
}
