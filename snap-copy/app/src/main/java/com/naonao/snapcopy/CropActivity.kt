package com.naonao.snapcopy

import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.GlassButton
import com.naonao.snapcopy.ui.GlassCard
import com.naonao.snapcopy.ui.SnapGradientBackground
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 模式 A：全屏截完再裁。
 * 在截图上拖出一个框：框里拖动 = 移动，拖边/角 = 改大小，框外拖 = 重新画框。
 * 确认只复制框里的图，全图随即删掉，不进相册。
 */
class CropActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SHOT_PATH = "shot_path"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra(EXTRA_SHOT_PATH)
        setContent { CropScreen(path) }
    }

    private enum class DragMode { CREATE, MOVE, RESIZE }

    @Composable
    private fun CropScreen(path: String?) {
        val hazeState: HazeState = rememberHazeState(true)
        var bitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        var layoutSize by remember { mutableStateOf(IntSize.Zero) }
        var rect by remember { mutableStateOf<Rect?>(null) }

        LaunchedEffect(path) {
            bitmap = withContext(Dispatchers.IO) {
                path?.let { BitmapFactory.decodeFile(it) }
            }
        }

        // 图片在容器里的实际显示区域（ContentScale.Fit）
        fun imageRect(): Rect? {
            val bmp = bitmap ?: return null
            if (layoutSize == IntSize.Zero) return null
            val scale = min(
                layoutSize.width.toFloat() / bmp.width,
                layoutSize.height.toFloat() / bmp.height
            )
            val w = bmp.width * scale
            val h = bmp.height * scale
            val left = (layoutSize.width - w) / 2f
            val top = (layoutSize.height - h) / 2f
            return Rect(Offset(left, top), Size(w, h))
        }

        fun imageScale(): Float {
            val bmp = bitmap ?: return 1f
            if (layoutSize == IntSize.Zero) return 1f
            return min(
                layoutSize.width.toFloat() / bmp.width,
                layoutSize.height.toFloat() / bmp.height
            )
        }

        SnapGradientBackground(hazeState = hazeState) {
            Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                GlassCard(hazeState = hazeState) {
                    Text(
                        "拖出要复制的区域",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .onGloballyPositioned { layoutSize = it.size }
                        .pointerInput(bitmap, layoutSize) {
                            var mode = DragMode.CREATE
                            var start = Offset.Zero
                            var startRect = Rect.Zero
                            var resizeEdge = 0 // 位：1 左 2 右 4 上 8 下
                            detectDragGestures(
                                onDragStart = { offset ->
                                    start = offset
                                    val current = rect
                                    val img = imageRect()
                                    if (current == null || img == null) {
                                        mode = DragMode.CREATE
                                        rect = Rect(offset, offset)
                                        return@detectDragGestures
                                    }
                                    val tol = 28.dp.toPx()
                                    var edge = 0
                                    if (abs(offset.x - current.left) < tol) edge = edge or 1
                                    if (abs(offset.x - current.right) < tol) edge = edge or 2
                                    if (abs(offset.y - current.top) < tol) edge = edge or 4
                                    if (abs(offset.y - current.bottom) < tol) edge = edge or 8
                                    resizeEdge = edge
                                    startRect = current
                                    mode = if (edge != 0) DragMode.RESIZE
                                    else if (current.contains(offset)) DragMode.MOVE
                                    else DragMode.CREATE
                                    if (mode == DragMode.CREATE) rect = Rect(offset, offset)
                                },
                                onDragEnd = { },
                                onDragCancel = { },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    val current = rect ?: return@detectDragGestures
                                    when (mode) {
                                        DragMode.CREATE -> {
                                            rect = Rect(
                                                min(start.x, start.x + (change.position.x - start.x)),
                                                min(start.y, start.y + (change.position.y - start.y)),
                                                max(start.x, start.x + (change.position.x - start.x)),
                                                max(start.y, start.y + (change.position.y - start.y))
                                            )
                                        }
                                        DragMode.MOVE -> {
                                            rect = current.translate(dragAmount)
                                        }
                                        DragMode.RESIZE -> {
                                            var l = startRect.left
                                            var t = startRect.top
                                            var r = startRect.right
                                            var b = startRect.bottom
                                            val dx = change.position.x - start.x
                                            val dy = change.position.y - start.y
                                            if (resizeEdge and 1 != 0) l = startRect.left + dx
                                            if (resizeEdge and 2 != 0) r = startRect.right + dx
                                            if (resizeEdge and 4 != 0) t = startRect.top + dy
                                            if (resizeEdge and 8 != 0) b = startRect.bottom + dy
                                            if (r - l > 20 && b - t > 20) {
                                                rect = Rect(l, t, r, b)
                                            }
                                        }
                                    }
                                }
                            )
                        }
                ) {
                    val bmp = bitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "刚截的全屏图",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    val current = rect
                    val img = imageRect()
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        if (current != null && img != null) {
                            // 框外遮暗
                            drawRect(Color.Black.copy(alpha = 0.45f), size = Size(size.width, current.top))
                            drawRect(
                                Color.Black.copy(alpha = 0.45f),
                                topLeft = Offset(0f, current.bottom),
                                size = Size(size.width, size.height - current.bottom)
                            )
                            drawRect(
                                Color.Black.copy(alpha = 0.45f),
                                topLeft = Offset(0f, current.top),
                                size = Size(current.left, current.height)
                            )
                            drawRect(
                                Color.Black.copy(alpha = 0.45f),
                                topLeft = Offset(current.right, current.top),
                                size = Size(size.width - current.right, current.height)
                            )
                            // 白框 + 四角
                            drawRect(
                                Color.White, topLeft = current.topLeft,
                                size = current.size, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3.dp.toPx())
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassButton(
                        text = "取消",
                        onClick = {
                            path?.let { File(it).delete() }
                            finish()
                        },
                        modifier = Modifier.weight(1f)
                    )
                    GlassButton(
                        text = "确认复制",
                        onClick = {
                            val current = rect
                            val img = imageRect()
                            val bmp = bitmap
                            if (current == null || img == null || bmp == null || path == null) {
                                Toast.makeText(this@CropActivity, "先拖出一个框", Toast.LENGTH_SHORT).show()
                                return@GlassButton
                            }
                            val scale = imageScale()
                            val left = ((current.left - img.left) / scale).toInt()
                            val top = ((current.top - img.top) / scale).toInt()
                            val w = (current.width / scale).toInt()
                            val h = (current.height / scale).toInt()
                            Thread {
                                val cropped = ScreenshotHelper.cropBitmap(File(path), left, top, w, h)
                                runOnUiThread {
                                    if (cropped == null) {
                                        Toast.makeText(this@CropActivity, "裁剪失败", Toast.LENGTH_SHORT).show()
                                    } else {
                                        ScreenshotHelper.copyBitmapToClipboard(this@CropActivity, cropped)
                                        cropped.recycle()
                                    }
                                    File(path).delete()
                                    finish()
                                }
                            }.start()
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}
