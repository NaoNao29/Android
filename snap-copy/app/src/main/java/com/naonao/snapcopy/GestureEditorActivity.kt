package com.naonao.snapcopy

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.DarkChip
import com.naonao.snapcopy.ui.DarkGlassButton
import com.naonao.snapcopy.ui.SnapDarkBackground
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState

/**
 * v2.0 手势编辑器，彻底重写。
 *
 * v1 画不灵的原因：GestureOverlayView 被包在 verticalScroll 的 Column 里，
 * 父级滚动把触摸抢走了，画出来一抖一抖的；而且 android.gesture 已废弃，
 * 只存最后一笔画，识别率差；预置的 Z/C 是代码合成的 4 个点，和真笔画对不上。
 *
 * v2：
 * - 画布是全屏独立的 Compose Canvas，上面没有任何可滚动的父容器
 *   （下面的列表和日志在另一个 LazyColumn 里，画布不在它里面），
 *   手指轨迹自己记点、自己画，松手才识别。
 * - 识别器换成自己写的 GestureRecognizer（$1 风格），分数 0~1。
 * - 训练：同一个形状画 3 遍，3 个样本都存进 gestures.json，识别时取最高分。
 * - 预置 Z/C 的种子也是手绘风格的多点笔画。
 * - 测试模式：松手显示前 3 名预测 + 分数 + 触发与否，还有“执行这个动作”按钮，
 *   真的会跑 Z=截屏 / C=剪贴板。
 * - 点已保存的手势可以改名、重录（画 3 遍新样本替换）、删除。
 */
class GestureEditorActivity : ComponentActivity() {

    private enum class Mode { TRAIN, TEST }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GestureStore.ensureSeeded(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { EditorScreen() }
        }
    }

    private fun runAction(name: String) {
        when (name) {
            "Z" -> {
                Thread {
                    val file = ScreenshotHelper.takeScreenshot(this)
                    runOnUiThread {
                        if (file == null) {
                            Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                        } else {
                            ScreenshotHelper.copyImageToClipboard(this, file)
                        }
                    }
                }.start()
            }
            "C" -> startActivity(Intent(this, ClipboardActivity::class.java))
            else -> Toast.makeText(this, "手势 $name 没有绑定动作（Z=截屏，C=剪贴板）", Toast.LENGTH_SHORT).show()
        }
    }

    @Composable
    private fun EditorScreen() {
        val hazeState: HazeState = rememberHazeState(true)
        var templates by remember { mutableStateOf(GestureStore.loadTemplates(this)) }
        var mode by remember { mutableStateOf(Mode.TRAIN) }
        var trainName by remember { mutableStateOf("") }
        var trainSamples by remember { mutableStateOf<List<List<RecogPoint>>>(emptyList()) }
        val trace = remember { mutableStateListOf<Offset>() }
        var resultText by remember { mutableStateOf("在下面画一个手势，松手识别") }
        var predictions by remember { mutableStateOf<List<RecogPrediction>>(emptyList()) }
        var threshold by remember { mutableStateOf(SnapPrefs.gestureThreshold(this)) }
        var longPress by remember { mutableStateOf(SnapPrefs.longPressMs(this).toFloat()) }
        var selectedName by remember { mutableStateOf<String?>(null) }
        var renameText by remember { mutableStateOf("") }
        var debugLog by remember { mutableStateOf(GestureStore.readLog(this)) }

        fun refreshLog() {
            debugLog = GestureStore.readLog(this)
        }

        fun onStrokeFinished(points: List<Offset>) {
            if (points.size < 5) {
                resultText = "太短了，再画长一点"
                predictions = emptyList()
                return
            }
            val recog = points.map { RecogPoint(it.x, it.y) }
            if (mode == Mode.TRAIN) {
                if (trainSamples.size >= 3) {
                    resultText = "已经录了 3 遍，点“保存手势”"
                    return
                }
                trainSamples = trainSamples + listOf(recog)
                predictions = emptyList()
                resultText = if (trainSamples.size >= 3) {
                    "已录入 3/3 遍，起个名字点“保存手势”"
                } else {
                    "已录入第 ${trainSamples.size}/3 遍，再画一遍同样的形状"
                }
            } else {
                val found = GestureStore.recognize(this, recog)
                predictions = found
                if (found.isEmpty()) {
                    resultText = "未识别出这个手势"
                    GestureStore.logAttempt(this, "未识别")
                } else {
                    val top = found[0]
                    val triggered = top.score >= threshold
                    resultText = "识别：${top.name}（${String.format("%.2f", top.score)}）" +
                        if (triggered) " → 已触发" else " → 分数不足（阈值 $threshold），未触发"
                    GestureStore.logAttempt(
                        this,
                        "${top.name} score=${String.format("%.2f", top.score)} " +
                            if (triggered) "已触发" else "分数不足"
                    )
                }
                refreshLog()
            }
        }

        SnapDarkBackground(hazeState = hazeState) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("手势编辑器", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    "训练：同个形状画 3 遍，起名保存。测试：画一下看识别结果。预置：Z=截屏，C=剪贴板。",
                    fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DarkChip("训练", mode == Mode.TRAIN, onClick = { mode = Mode.TRAIN })
                    DarkChip("测试", mode == Mode.TEST, onClick = { mode = Mode.TEST })
                    if (mode == Mode.TRAIN) {
                        Text(
                            "已录 ${trainSamples.size}/3 遍",
                            fontSize = 14.sp,
                            color = Color.White,
                            modifier = Modifier.align(Alignment.CenterVertically)
                        )
                    }
                }

                // 画布：独立全屏区域，上面没有任何可滚动父容器
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xFF1E1E1E).copy(alpha = 0.85f))
                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(24.dp))
                        .pointerInput(mode) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    trace.clear()
                                    trace.add(offset)
                                },
                                onDragEnd = {
                                    onStrokeFinished(trace.toList())
                                },
                                onDragCancel = { trace.clear() },
                                onDrag = { change, _ ->
                                    // 注意：这里不调 change.consume()——Compose 1.7.2 的
                                    // PointerInputChange.consume() 在 Kotlin 侧不可见，
                                    // 而且这块画布独占手势、没有别的检测器抢事件，不消费也没影响。
                                    trace.add(change.position)
                                }
                            )
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        if (trace.size > 1) {
                            val path = Path().apply {
                                moveTo(trace[0].x, trace[0].y)
                                for (i in 1 until trace.size) lineTo(trace[i].x, trace[i].y)
                            }
                            drawPath(
                                path,
                                Color(0xFF4ADE80),
                                style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                            )
                        }
                    }
                    if (trace.isEmpty()) {
                        Text(
                            "在这里画手势",
                            color = Color.White.copy(alpha = 0.4f),
                            fontSize = 15.sp,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                }

                Text(resultText, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                if (predictions.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        predictions.take(3).forEachIndexed { index, p ->
                            Text(
                                "${index + 1}. ${p.name}：${String.format("%.2f", p.score)}" +
                                    if (p.score >= threshold) " ✓" else "",
                                fontSize = 13.sp,
                                color = Color.White.copy(alpha = 0.75f)
                            )
                        }
                    }
                }

                if (mode == Mode.TRAIN) {
                    OutlinedTextField(
                        value = trainName,
                        onValueChange = { trainName = it },
                        label = { Text("手势名字（比如 Z、C、S）") },
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF0A84FF),
                            unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
                            cursorColor = Color(0xFF0A84FF),
                            focusedLabelColor = Color.White.copy(alpha = 0.7f),
                            unfocusedLabelColor = Color.White.copy(alpha = 0.5f)
                        )
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (mode == Mode.TRAIN) {
                        DarkGlassButton(
                            text = "保存手势",
                            enabled = trainSamples.size >= 3 && trainName.isNotBlank(),
                            onClick = {
                                GestureStore.putTemplate(
                                    this@GestureEditorActivity,
                                    trainName.trim(),
                                    trainSamples
                                )
                                templates = GestureStore.loadTemplates(this@GestureEditorActivity)
                                trainSamples = emptyList()
                                trainName = ""
                                trace.clear()
                                resultText = "已保存"
                                Toast.makeText(this@GestureEditorActivity, "已保存", Toast.LENGTH_SHORT).show()
                            }
                        )
                        DarkGlassButton(
                            text = "重新录",
                            onClick = {
                                trainSamples = emptyList()
                                trace.clear()
                                resultText = "重新画 3 遍"
                            }
                        )
                    } else {
                        DarkGlassButton(
                            text = "执行这个动作",
                            enabled = predictions.isNotEmpty() && predictions[0].score >= threshold,
                            onClick = {
                                val top = predictions.firstOrNull() ?: return@DarkGlassButton
                                runAction(top.name)
                            }
                        )
                        DarkGlassButton(
                            text = "重新画",
                            onClick = {
                                trace.clear()
                                predictions = emptyList()
                                resultText = "在上面重新画一个手势"
                            }
                        )
                    }
                }

                // 下半部分：阈值 / 已保存 / 调试日志（可滚动，但画布不在里面）
                LazyColumn(
                    modifier = Modifier.height(240.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "识别阈值：${String.format("%.2f", threshold)}（0.50–0.95，默认 0.75）",
                                fontSize = 13.sp, color = Color.White
                            )
                            Slider(
                                value = threshold,
                                onValueChange = {
                                    threshold = it
                                    SnapPrefs.setGestureThreshold(this@GestureEditorActivity, it)
                                },
                                valueRange = 0.50f..0.95f
                            )
                            Text(
                                "长按手柄进菜单：${longPress.toInt()}ms（200–800）",
                                fontSize = 13.sp, color = Color.White
                            )
                            Slider(
                                value = longPress,
                                onValueChange = {
                                    longPress = it
                                    SnapPrefs.setLongPressMs(this@GestureEditorActivity, it.toInt())
                                },
                                valueRange = 200f..800f
                            )
                        }
                    }
                    item {
                        Text("已保存的手势", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                    items(templates, key = { it.name }) { template ->
                        Column {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "${template.name}（${template.samples.size} 个样本）" +
                                        when (template.name) {
                                            "Z" -> " = 截屏"
                                            "C" -> " = 剪贴板"
                                            else -> ""
                                        },
                                    fontSize = 14.sp, color = Color.White
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DarkGlassButton(
                                        text = "重录",
                                        onClick = {
                                            trainName = template.name
                                            trainSamples = emptyList()
                                            mode = Mode.TRAIN
                                            trace.clear()
                                            resultText = "给 ${template.name} 重新画 3 遍"
                                        }
                                    )
                                    DarkGlassButton(
                                        text = "管理",
                                        onClick = {
                                            selectedName = if (selectedName == template.name) null else template.name
                                            renameText = template.name
                                        }
                                    )
                                }
                            }
                            if (selectedName == template.name) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = renameText,
                                        onValueChange = { renameText = it },
                                        label = { Text("新名字") },
                                        modifier = Modifier.weight(1f),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedTextColor = Color.White,
                                            unfocusedTextColor = Color.White,
                                            focusedBorderColor = Color(0xFF0A84FF),
                                            unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
                                            cursorColor = Color(0xFF0A84FF),
                                            focusedLabelColor = Color.White.copy(alpha = 0.7f),
                                            unfocusedLabelColor = Color.White.copy(alpha = 0.5f)
                                        )
                                    )
                                    DarkGlassButton(
                                        text = "改名",
                                        onClick = {
                                            GestureStore.renameGesture(
                                                this@GestureEditorActivity,
                                                template.name,
                                                renameText.trim()
                                            )
                                            templates = GestureStore.loadTemplates(this@GestureEditorActivity)
                                            selectedName = null
                                        }
                                    )
                                    DarkGlassButton(
                                        text = "删除",
                                        onClick = {
                                            GestureStore.removeGesture(
                                                this@GestureEditorActivity,
                                                template.name
                                            )
                                            templates = GestureStore.loadTemplates(this@GestureEditorActivity)
                                            selectedName = null
                                        }
                                    )
                                }
                            }
                        }
                    }
                    item {
                        Text("调试日志（最近 20 次）", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                    items(debugLog) { line ->
                        Text(line, fontSize = 12.sp, color = Color.White.copy(alpha = 0.7f))
                    }
                    item { Spacer(modifier = Modifier.height(8.dp)) }
                }
            }
        }
    }
}
