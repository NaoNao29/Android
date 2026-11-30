package com.naonao.snapcopy

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.GlassButton
import com.naonao.snapcopy.ui.GlassCard
import com.naonao.snapcopy.ui.SnapGradientBackground
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 设置页：总开关、区域模式、边缘、手势阈值、平滑光标、剪贴板管理。
 * 所有设置改完立即生效（服务每次触发都现读），不用重启。
 */
class MainActivity : ComponentActivity() {

    private var refreshTick by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GestureStore.ensureSeeded(this)
        setContent { SettingsScreen() }
    }

    override fun onResume() {
        super.onResume()
        refreshTick++
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.contains("$packageName/${SnapAccessibilityService::class.java.name}")
    }

    private fun setMaster(enabled: Boolean) {
        SnapPrefs.setMasterEnabled(this, enabled)
        if (enabled) {
            if (!isAccessibilityEnabled()) {
                Toast.makeText(this, "先在无障碍设置里开启 SnapCopy", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            try {
                startForegroundService(Intent(this, SnapKeepAliveService::class.java))
            } catch (e: Exception) {
                Toast.makeText(this, "启动服务失败：${e.message}", Toast.LENGTH_SHORT).show()
            }
            SnapAccessibilityService.setOverlayEnabled(this, true)
        } else {
            try {
                stopService(Intent(this, SnapKeepAliveService::class.java))
            } catch (_: Exception) {
            }
            SnapAccessibilityService.setOverlayEnabled(this, false)
        }
        refreshTick++
    }

    @Composable
    private fun SettingsScreen() {
        // refreshTick 被 onResume 改动时会重组，刷新三项检查的状态
        @Suppress("UNUSED_VARIABLE")
        val tick = refreshTick
        val hazeState: HazeState = rememberHazeState(true)
        var master by remember { mutableStateOf(SnapPrefs.isMasterEnabled(this)) }
        var regionMode by remember { mutableStateOf(SnapPrefs.regionMode(this)) }
        var edgeSide by remember { mutableStateOf(SnapPrefs.edgeSide(this)) }
        var edgeWidth by remember { mutableStateOf(SnapPrefs.edgeWidthDp(this).toFloat()) }
        var threshold by remember { mutableStateOf(SnapPrefs.gestureThreshold(this)) }
        var longPress by remember { mutableStateOf(SnapPrefs.longPressMs(this).toFloat()) }
        var cursorEnabled by remember { mutableStateOf(SnapPrefs.isCursorEnabled(this)) }
        var cursorDuration by remember { mutableStateOf(SnapPrefs.cursorDurationMs(this).toFloat()) }
        var rootOk by remember { mutableStateOf<Boolean?>(null) }

        LaunchedEffect(Unit) {
            rootOk = withContext(Dispatchers.IO) { ScreenshotHelper.hasRoot() }
        }

        SnapGradientBackground(hazeState = hazeState) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    "SnapCopy",
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1B3A2E)
                )
                Text(
                    "截屏直接复制，不存相册 · 手势触发 · 液态玻璃",
                    fontSize = 14.sp,
                    color = Color(0xFF4A5A52)
                )

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("总开关", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Switch(
                                checked = master,
                                onCheckedChange = {
                                    master = it
                                    setMaster(it)
                                }
                            )
                        }
                        Text(
                            "打开就立即生效，不用重启。关掉边缘手势马上停。",
                            fontSize = 13.sp,
                            color = Color(0xFF4A5A52)
                        )
                        if (rootOk == null) {
                            Text("正在检查 root…", fontSize = 13.sp)
                        } else {
                            CheckRow("root 权限", rootOk == true)
                        }
                        CheckRow("无障碍服务已开启", isAccessibilityEnabled())
                        CheckRow("悬浮窗权限", Settings.canDrawOverlays(this@MainActivity))
                    }
                }

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("截屏", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text("默认区域模式", fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ModeChip("每次都问", regionMode == "ask") {
                                regionMode = "ask"; SnapPrefs.setRegionMode(this@MainActivity, "ask")
                            }
                            ModeChip("全屏后裁剪", regionMode == "full_crop") {
                                regionMode = "full_crop"; SnapPrefs.setRegionMode(this@MainActivity, "full_crop")
                            }
                            ModeChip("直接画框", regionMode == "draw_rect") {
                                regionMode = "draw_rect"; SnapPrefs.setRegionMode(this@MainActivity, "draw_rect")
                            }
                        }
                        Text("边缘位置", fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ModeChip("左", edgeSide == "left") {
                                edgeSide = "left"; SnapPrefs.setEdgeSide(this@MainActivity, "left")
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, false)
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, true)
                            }
                            ModeChip("右", edgeSide == "right") {
                                edgeSide = "right"; SnapPrefs.setEdgeSide(this@MainActivity, "right")
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, false)
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, true)
                            }
                            ModeChip("左右都有", edgeSide == "both") {
                                edgeSide = "both"; SnapPrefs.setEdgeSide(this@MainActivity, "both")
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, false)
                                SnapAccessibilityService.setOverlayEnabled(this@MainActivity, true)
                            }
                        }
                        Text("边缘宽度：${edgeWidth.toInt()}dp（12–48）", fontSize = 14.sp)
                        Slider(
                            value = edgeWidth,
                            onValueChange = {
                                edgeWidth = it
                                SnapPrefs.setEdgeWidthDp(this@MainActivity, it.toInt())
                            },
                            valueRange = 12f..48f
                        )
                        Text("手势识别阈值：${String.format("%.1f", threshold)}（默认 2.0）", fontSize = 14.sp)
                        Slider(
                            value = threshold,
                            onValueChange = {
                                threshold = it
                                SnapPrefs.setGestureThreshold(this@MainActivity, it)
                            },
                            valueRange = 1f..5f
                        )
                        Text("长按进画手势：${longPress.toInt()}ms（200–800）", fontSize = 14.sp)
                        Slider(
                            value = longPress,
                            onValueChange = {
                                longPress = it
                                SnapPrefs.setLongPressMs(this@MainActivity, it.toInt())
                            },
                            valueRange = 200f..800f
                        )
                    }
                }

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("平滑光标", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Switch(
                                checked = cursorEnabled,
                                onCheckedChange = {
                                    cursorEnabled = it
                                    SnapPrefs.setCursorEnabled(this@MainActivity, it)
                                    Toast.makeText(
                                        this@MainActivity,
                                        if (it) "已开启：首次需在 LSPosed 启用并重启一次" else "已关闭",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                        }
                        Text(
                            "在任何 App 打字，系统光标都会平滑滑动。不画自己的光标，不改输入框，颜色粗细闪烁都还是系统自己的。",
                            fontSize = 13.sp,
                            color = Color(0xFF4A5A52)
                        )
                        Text(
                            "用法：先在 LSPosed 里启用 SnapCopy，勾选要生效的 App（或全选），重启一次。之后这里的开关和速度滑杆改完就生效，不用再重启。",
                            fontSize = 13.sp,
                            color = Color(0xFF4A5A52)
                        )
                        Text("滑动速度：${cursorDuration.toInt()}ms（60–250）", fontSize = 14.sp)
                        Slider(
                            value = cursorDuration,
                            onValueChange = {
                                cursorDuration = it
                                SnapPrefs.setCursorDurationMs(this@MainActivity, it.toInt())
                            },
                            valueRange = 60f..250f
                        )
                        GlassButton(
                            text = "修复光标配置权限",
                            onClick = {
                                SnapPrefs.makeCursorPrefsWorldReadable(this@MainActivity)
                                Toast.makeText(this@MainActivity, "已重新设置权限", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }

                GlassCard(hazeState = hazeState) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("剪贴板与手势", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "剪贴板里的图：点一下重新复制；按住拖出来、松手就粘贴到当前输入框。微信聊天输入框不支持拖放，所以用粘贴的方式，能手动粘图片的输入框就能用。",
                            fontSize = 13.sp,
                            color = Color(0xFF4A5A52)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassButton(
                                text = "打开剪贴板",
                                onClick = {
                                    startActivity(
                                        Intent(this@MainActivity, ClipboardActivity::class.java)
                                    )
                                }
                            )
                            GlassButton(
                                text = "手势编辑器",
                                onClick = {
                                    startActivity(
                                        Intent(this@MainActivity, GestureEditorActivity::class.java)
                                    )
                                }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassButton(
                                text = "立即截屏（测试）",
                                onClick = {
                                    Thread {
                                        val file = ScreenshotHelper.takeScreenshot(this@MainActivity)
                                        runOnUiThread {
                                            if (file == null) {
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "截屏失败，请检查 root",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else {
                                                ScreenshotHelper.copyImageToClipboard(
                                                    this@MainActivity, file
                                                )
                                            }
                                        }
                                    }.start()
                                }
                            )
                            GlassButton(
                                text = "清空剪贴板历史",
                                onClick = {
                                    ClipboardHistory.clear(this@MainActivity)
                                    Toast.makeText(this@MainActivity, "已清空", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "v1.0 · 截屏只存私有缓存，不进相册",
                            fontSize = 12.sp,
                            color = Color(0xFF6A7A72)
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun CheckRow(label: String, ok: Boolean) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, fontSize = 14.sp)
            Text(
                if (ok) "✓ 已就绪" else "✗ 未就绪",
                fontSize = 14.sp,
                color = if (ok) Color(0xFF2E7D32) else Color(0xFFC62828)
            )
        }
    }

    @Composable
    private fun ModeChip(label: String, selected: Boolean, onClick: () -> Unit) {
        GlassButton(
            text = if (selected) "● $label" else label,
            onClick = onClick
        )
    }
}
