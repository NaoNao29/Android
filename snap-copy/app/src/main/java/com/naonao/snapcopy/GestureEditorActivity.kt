package com.naonao.snapcopy

import android.gesture.Gesture
import android.gesture.GestureLibrary
import android.gesture.GestureOverlayView
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.naonao.snapcopy.ui.GlassButton
import com.naonao.snapcopy.ui.GlassCard
import com.naonao.snapcopy.ui.SnapGradientBackground
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState

/**
 * 手势编辑器（View 系的 GestureOverlayView，画轨迹最稳，不用 Compose 重写）。
 * 画 2–3 遍同个形状、起名、保存；识别时按分数从高到低排，
 * 松手就显示识别名 / 分数 / 触发与否，下面还有最近 20 次尝试的调试日志。
 * 预置：Z = 截屏，C = 剪贴板。
 */
class GestureEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GestureStore.ensureSeeded(this)
        setContent { EditorScreen() }
    }

    @Composable
    private fun EditorScreen() {
        val hazeState: HazeState = rememberHazeState(true)
        val library: GestureLibrary = remember { GestureStore.loadLibrary(this) }
        var lastGesture by remember { mutableStateOf<Gesture?>(null) }
        var gestureName by remember { mutableStateOf("") }
        var resultText by remember { mutableStateOf("在下面画一个手势，松手识别") }
        var threshold by remember { mutableStateOf(SnapPrefs.gestureThreshold(this)) }
        var savedNames by remember { mutableStateOf(library.gestureEntries.toList()) }
        var debugLog by remember { mutableStateOf(GestureStore.readLog(this)) }

        fun refreshLog() {
            debugLog = GestureStore.readLog(this)
        }

        fun onPerformed(gesture: Gesture) {
            lastGesture = gesture
            val predictions = try {
                library.recognize(gesture)
            } catch (_: Exception) {
                emptyList()
            }
            if (predictions.isEmpty()) {
                resultText = "未识别出这个手势"
                GestureStore.logAttempt(this, "未识别")
                refreshLog()
                return
            }
            val top = predictions[0]
            val triggered = top.score >= threshold
            resultText = "识别：${top.name}（${String.format("%.2f", top.score)}）" +
                if (triggered) " → 已触发" else " → 分数不足（阈值 $threshold），未触发"
            GestureStore.logAttempt(
                this,
                "${top.name} score=${String.format("%.2f", top.score)} " +
                    if (triggered) "已触发" else "分数不足"
            )
            refreshLog()
            if (triggered) {
                when (top.name) {
                    "Z" -> Toast.makeText(this, "Z：会触发截屏", Toast.LENGTH_SHORT).show()
                    "C" -> Toast.makeText(this, "C：会打开剪贴板", Toast.LENGTH_SHORT).show()
                }
            }
        }

        SnapGradientBackground(hazeState = hazeState) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text("手势编辑器", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1B3A2E))
                Text(
                    "画 2–3 遍同个形状，起名保存。预置：Z=截屏，C=剪贴板。",
                    fontSize = 14.sp, color = Color(0xFF4A5A52)
                )

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        AndroidView(
                            factory = { ctx ->
                                GestureOverlayView(ctx).apply {
                                    setGestureStrokeWidth(8f)
                                    setGestureColor(0xFF2E7D32.toInt())
                                    setUncertainGestureColor(0xFF9E9E9E.toInt())
                                    setGestureVisible(true)
                                    addOnGesturePerformedListener { _, gesture ->
                                        onPerformed(gesture)
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(300.dp)
                        )
                        Text(resultText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = gestureName,
                            onValueChange = { gestureName = it },
                            label = { Text("手势名字（比如 Z、C、S）") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassButton(
                                text = "保存这个手势",
                                onClick = {
                                    val gesture = lastGesture
                                    if (gesture == null) {
                                        Toast.makeText(this@GestureEditorActivity, "先在上面画一个手势", Toast.LENGTH_SHORT).show()
                                    } else if (gestureName.isBlank()) {
                                        Toast.makeText(this@GestureEditorActivity, "先给手势起个名字", Toast.LENGTH_SHORT).show()
                                    } else {
                                        library.addGesture(gestureName.trim(), gesture)
                                        library.save()
                                        savedNames = library.gestureEntries.toList()
                                        Toast.makeText(this@GestureEditorActivity, "已保存：${gestureName.trim()}", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            )
                            GlassButton(
                                text = "重新画",
                                onClick = {
                                    lastGesture = null
                                    resultText = "在上面重新画一个手势"
                                }
                            )
                        }
                        Text("识别阈值：${String.format("%.1f", threshold)}", fontSize = 14.sp)
                        Slider(
                            value = threshold,
                            onValueChange = {
                                threshold = it
                                SnapPrefs.setGestureThreshold(this@GestureEditorActivity, it)
                            },
                            valueRange = 1f..5f
                        )
                        Text("分数低于阈值不触发。画得不准就调低一点，误触发多就调高一点。", fontSize = 13.sp, color = Color(0xFF4A5A52))
                    }
                }

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("已保存的手势", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        if (savedNames.isEmpty()) {
                            Text("还没有手势", fontSize = 14.sp)
                        } else {
                            savedNames.forEach { name ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(name, fontSize = 15.sp)
                                    GlassButton(
                                        text = "删除",
                                        onClick = {
                                            library.removeEntry(name)
                                            library.save()
                                            savedNames = library.gestureEntries.toList()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("调试日志（最近 20 次）", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        if (debugLog.isEmpty()) {
                            Text("还没有识别记录", fontSize = 14.sp)
                        } else {
                            LazyColumn(modifier = Modifier.height(180.dp)) {
                                items(debugLog) { line ->
                                    Text(line, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
