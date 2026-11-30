package com.naonao.snapcopy

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.naonao.snapcopy.ui.DarkGlassButton
import com.naonao.snapcopy.ui.DarkGlassCard
import com.naonao.snapcopy.ui.SnapDarkBackground
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * v3.0 主界面：底部液态玻璃 TabBar，3 个分区——截屏 / 剪贴板 / 光标。
 * v2 的“手势”tab 随画手势触发一起删了（GestureStore / GestureRecognizer /
 * GestureEditorActivity 三个文件已删），边缘手柄换成了悬浮球，
 * 截屏 tab 里改配悬浮球：位置重置 + 每个手势绑什么动作。
 *
 * - 截屏：总开关、悬浮球（位置重置）、悬浮球手势（单击/双击/长按/上滑/
 *   下滑/左滑/右滑各绑一个动作）、立即截屏、权限直达行。
 * - 剪贴板：打开面板（走无障碍服务的 overlay，不 startActivity）、
 *   条数、保存文字、清空。
 * - 光标：开关、速度、LSPosed 直达、hook 加载状态、诊断。
 *
 * 权限行全部可点，点一下直接跳到对应的设置页（root 开 KernelSU、
 * 无障碍开系统无障碍页、悬浮窗开本 App 授权页、LSPosed 开管理器、
 * 通知开本 App 通知页），不再只弹 Toast。
 */
class MainActivity : ComponentActivity() {

    // TabBar 只用文字 + 蓝色选中药丸：material-icons-core 里没有 ContentCut /
    // ContentPaste / TextFields（那些在 35MB 的 extended 里），
    // 不为几个图标把包体撑大，文字 Tab 反而和截图里的 全部 药丸一个风格。
    private enum class Tab(val label: String) {
        SCREENSHOT("截屏"),
        CLIPBOARD("剪贴板"),
        CURSOR("光标")
    }

    private data class HookApp(val packageName: String, val label: String, val timeMs: Long)

    private var refreshTick by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SnapPrefs.writeCursorJson(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { MainScreen() }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshTick++
    }

    private fun setMaster(enabled: Boolean) {
        SnapPrefs.setMasterEnabled(this, enabled)
        if (enabled) {
            if (!Permissions.isAccessibilityEnabled(this)) {
                Toast.makeText(this, "先在无障碍设置里开启 SnapCopy", Toast.LENGTH_LONG).show()
                Permissions.openAccessibilitySettings(this)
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

    /** 重建悬浮球（改了位置后调）：先关 overlay 再开，服务会按新位置重建球。 */
    private fun rebuildBall() {
        SnapAccessibilityService.setOverlayEnabled(this, false)
        SnapAccessibilityService.setOverlayEnabled(this, true)
    }

    /**
     * 读 CursorHook 留下的 marker 文件，知道 hook 到底加载进哪些 App 了。
     * 只认 24 小时内的；文件名里的包名是 hook 写时处理过的（非字母数字变 _）。
     */
    private fun loadHookApps(): List<HookApp> {
        val out = mutableListOf<HookApp>()
        val now = System.currentTimeMillis()
        val dirs = listOfNotNull(
            getExternalFilesDir(null),
            File("/data/local/tmp")
        )
        for (dir in dirs) {
            val files = try {
                dir.listFiles()?.filter {
                    it.isFile && (it.name.startsWith("cursor_hook_") ||
                        it.name.startsWith("snapcopy_hook_"))
                } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            for (file in files) {
                try {
                    val lines = file.readLines()
                    if (lines.size < 2) continue
                    val pkg = lines[0].trim()
                    val time = lines[1].trim().toLongOrNull() ?: continue
                    if (now - time > 24 * 60 * 60_000L) continue
                    if (out.any { it.packageName == pkg }) continue
                    val label = try {
                        val info = packageManager.getApplicationInfo(pkg, 0)
                        packageManager.getApplicationLabel(info).toString()
                    } catch (_: PackageManager.NameNotFoundException) {
                        pkg
                    } catch (_: Exception) {
                        pkg
                    }
                    out.add(HookApp(pkg, label, time))
                } catch (_: Exception) {
                }
            }
        }
        return out.sortedByDescending { it.timeMs }
    }

    @Composable
    private fun MainScreen() {
        @Suppress("UNUSED_VARIABLE")
        val tick = refreshTick
        val hazeState: HazeState = rememberHazeState(true)
        var tab by remember { mutableStateOf(Tab.SCREENSHOT) }
        var rootOk by remember { mutableStateOf<Boolean?>(null) }
        var hookApps by remember { mutableStateOf<List<HookApp>>(emptyList()) }

        LaunchedEffect(tick) {
            rootOk = withContext(Dispatchers.IO) { Permissions.isRoot(this@MainActivity) }
            hookApps = withContext(Dispatchers.IO) { loadHookApps() }
        }

        SnapDarkBackground(hazeState = hazeState) {
            Column(modifier = Modifier.fillMaxSize()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text(
                        "SnapCopy",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        "截屏直接复制，不存相册 · 悬浮球触发 · 液态玻璃",
                        fontSize = 14.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    when (tab) {
                        Tab.SCREENSHOT -> ScreenshotTab(
                            hazeState = hazeState,
                            rootOk = rootOk,
                            onCheckAll = { refreshTick++ }
                        )
                        Tab.CLIPBOARD -> ClipboardTab(hazeState = hazeState)
                        Tab.CURSOR -> CursorTab(
                            hazeState = hazeState,
                            hookApps = hookApps
                        )
                    }
                }
                // 底部液态玻璃 TabBar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color(0xFF1E1E1E).copy(alpha = 0.85f))
                        .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(28.dp))
                        .hazeEffect(hazeState)
                        .padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    Tab.values().forEach { item ->
                        val selected = tab == item
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(
                                    if (selected) Color(0xFF0A84FF).copy(alpha = 0.25f)
                                    else Color.Transparent
                                )
                                .clickable { tab = item }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                item.label,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) Color(0xFF0A84FF) else Color.White.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
            }
        }
    }

    // ---------- 截屏 tab ----------

    @Composable
    private fun ScreenshotTab(
        hazeState: HazeState,
        rootOk: Boolean?,
        onCheckAll: () -> Unit
    ) {
        var master by remember { mutableStateOf(SnapPrefs.isMasterEnabled(this)) }
        // 悬浮球手势配置：点哪一行就弹哪一行的动作选择框
        var configFor by remember { mutableStateOf<SnapPrefs.BallGesture?>(null) }
        var configTick by remember { mutableStateOf(0) }

        val gestureToConfig = configFor
        if (gestureToConfig != null) {
            @Suppress("UNUSED_VARIABLE")
            val tick = configTick
            val current = SnapPrefs.ballAction(this, gestureToConfig)
            AlertDialog(
                onDismissRequest = { configFor = null },
                title = { Text("悬浮球${gestureToConfig.label} → 动作", color = Color.White) },
                text = {
                    Column {
                        SnapPrefs.BallAction.values().forEach { action ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        SnapPrefs.setBallAction(this@MainActivity, gestureToConfig, action)
                                        configTick++
                                        configFor = null
                                    }
                                    .padding(vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(action.label, fontSize = 15.sp, color = Color.White)
                                if (action == current) {
                                    Text("✓", fontSize = 15.sp, color = Color(0xFF0A84FF))
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { configFor = null }) { Text("取消") }
                }
            )
        }

        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("总开关", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Switch(
                            checked = master,
                            onCheckedChange = {
                                master = it
                                setMaster(it)
                            }
                        )
                    }
                    Text(
                        "打开就立即生效，不用重启。关掉悬浮球马上停。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    DarkGlassButton(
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
                                        ScreenshotHelper.copyImageToClipboard(this@MainActivity, file)
                                        ScreenshotHelper.notifyThumbnail(this@MainActivity, file)
                                    }
                                }
                            }.start()
                        }
                    )
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("悬浮球", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "屏幕上的 56dp 玻璃圆球：3 秒不动会半藏到最近的边缘，点一下弹回；" +
                            "拖着可以随便放，松手停哪是哪。球外面不挡底下 App 的点按。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    DarkGlassButton(
                        text = "悬浮球位置重置（回到右边缘 35% 高处）",
                        onClick = {
                            SnapPrefs.resetBallPosition(this@MainActivity)
                            rebuildBall()
                            Toast.makeText(this@MainActivity, "已重置", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("悬浮球手势", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "点一行改它绑的动作。慢拖是移动球、快甩才是滑动，两者不会混。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    @Suppress("UNUSED_VARIABLE")
                    val tick = configTick
                    SnapPrefs.BallGesture.values().forEach { gesture ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { configFor = gesture }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(gesture.label, fontSize = 15.sp, color = Color.White)
                            Text(
                                SnapPrefs.ballAction(this@MainActivity, gesture).label + " ›",
                                fontSize = 14.sp,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("权限（点一行直接跳到设置页）", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    if (rootOk == null) {
                        Text("正在检查 root…", fontSize = 13.sp, color = Color.White)
                    } else {
                        PermissionRow(
                            label = "root 权限",
                            ok = rootOk == true,
                            onClick = {
                                if (!Permissions.openKernelSu(this@MainActivity)) {
                                    Toast.makeText(this@MainActivity, "没装 KernelSU App", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                    PermissionRow(
                        label = "无障碍服务",
                        ok = Permissions.isAccessibilityEnabled(this@MainActivity),
                        onClick = { Permissions.openAccessibilitySettings(this@MainActivity) }
                    )
                    PermissionRow(
                        label = "悬浮窗权限",
                        ok = Permissions.canDrawOverlays(this@MainActivity),
                        onClick = { Permissions.openOverlaySettings(this@MainActivity) }
                    )
                    PermissionRow(
                        label = "LSPosed 已安装",
                        ok = Permissions.isLsposedInstalled(this@MainActivity),
                        onClick = {
                            if (!Permissions.openLsposed(this@MainActivity)) {
                                Toast.makeText(this@MainActivity, "没装 LSPosed 管理器", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    PermissionRow(
                        label = "通知权限",
                        ok = Permissions.areNotificationsEnabled(this@MainActivity),
                        onClick = { Permissions.openNotificationSettings(this@MainActivity) }
                    )
                    DarkGlassButton(
                        text = "一键检查",
                        onClick = onCheckAll,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "v3.0 · 截屏只存私有缓存，不进相册",
                fontSize = 12.sp,
                color = Color.White.copy(alpha = 0.45f)
            )
        }
    }

    @Composable
    private fun PermissionRow(label: String, ok: Boolean, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onClick() }
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, fontSize = 14.sp, color = Color.White)
            Text(
                if (ok) "✓ 已就绪" else "✗ 未就绪 ›",
                fontSize = 14.sp,
                color = if (ok) Color(0xFF4ADE80) else Color(0xFFFF6B6B)
            )
        }
    }

    // ---------- 剪贴板 tab ----------

    @Composable
    private fun ClipboardTab(hazeState: HazeState) {
        var count by remember { mutableStateOf(0) }
        var favCount by remember { mutableStateOf(0) }
        @Suppress("UNUSED_VARIABLE")
        val tick = refreshTick

        LaunchedEffect(tick) {
            count = withContext(Dispatchers.IO) { ClipboardHistory.count(this@MainActivity) }
            favCount = withContext(Dispatchers.IO) { ClipboardHistory.favoriteCount(this@MainActivity) }
        }

        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("剪贴板", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "共 $count 条，其中收藏 $favCount 条。点一下重新复制；按住拖出来、松手就粘贴到当前输入框。面板可以拖动、四个角拖着改大小。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DarkGlassButton(
                            text = "打开剪贴板",
                            onClick = {
                                // v3.0：走无障碍服务的 overlay 面板，不 startActivity，
                                // 不切任务，当前 App 一直在下面。
                                if (!Permissions.isAccessibilityEnabled(this@MainActivity)) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "先在无障碍设置里开启 SnapCopy",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    Permissions.openAccessibilitySettings(this@MainActivity)
                                } else {
                                    ScreenshotHelper.requestClipboardOverlay(this@MainActivity)
                                }
                            }
                        )
                        DarkGlassButton(
                            text = "保存文字",
                            onClick = {
                                val text = ScreenshotHelper.readSystemClipboardText(this@MainActivity)
                                if (text == null) {
                                    Toast.makeText(this@MainActivity, "剪贴板里没有文字", Toast.LENGTH_SHORT).show()
                                } else {
                                    ClipboardHistory.addText(this@MainActivity, text)
                                    refreshTick++
                                    Toast.makeText(this@MainActivity, "已保存文字", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                    DarkGlassButton(
                        text = "清空剪贴板历史",
                        onClick = {
                            ClipboardHistory.clear(this@MainActivity)
                            refreshTick++
                            Toast.makeText(this@MainActivity, "已清空", Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
        }
    }

    // ---------- 光标 tab ----------

    @Composable
    private fun CursorTab(hazeState: HazeState, hookApps: List<HookApp>) {
        var cursorEnabled by remember { mutableStateOf(SnapPrefs.isCursorEnabled(this)) }
        var cursorDuration by remember { mutableStateOf(SnapPrefs.cursorDurationMs(this).toFloat()) }
        var showDiag by remember { mutableStateOf(false) }
        var diagText by remember { mutableStateOf("") }

        if (showDiag) {
            AlertDialog(
                onDismissRequest = { showDiag = false },
                title = { Text("光标诊断", color = Color.White) },
                text = {
                    Text(
                        diagText,
                        color = Color.White,
                        fontSize = 13.sp,
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    )
                },
                confirmButton = {
                    TextButton(onClick = { showDiag = false }) { Text("关闭") }
                }
            )
        }

        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("平滑光标", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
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
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Text(
                        "用法：先在 LSPosed 里启用 SnapCopy，勾选要生效的 App（或全选），重启一次。之后这里的开关和速度滑杆改完就生效，不用再重启。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Text("滑动速度：${cursorDuration.toInt()}ms（60–250）", fontSize = 14.sp, color = Color.White)
                    Slider(
                        value = cursorDuration,
                        onValueChange = {
                            cursorDuration = it
                            SnapPrefs.setCursorDurationMs(this@MainActivity, it.toInt())
                        },
                        valueRange = 60f..250f
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DarkGlassButton(
                            text = "打开 LSPosed",
                            onClick = {
                                if (!Permissions.openLsposed(this@MainActivity)) {
                                    Toast.makeText(this@MainActivity, "没装 LSPosed 管理器", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                        DarkGlassButton(
                            text = "修复光标配置",
                            onClick = {
                                SnapPrefs.makeCursorPrefsWorldReadable(this@MainActivity)
                                SnapPrefs.writeCursorJson(this@MainActivity)
                                Toast.makeText(this@MainActivity, "已重写光标配置", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Hook 加载状态", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    if (hookApps.isEmpty()) {
                        Text(
                            "还没检测到 hook 加载进任何 App。\n" +
                                "先确认：LSPosed 里启用了 SnapCopy、勾了 App、重启过手机。",
                            fontSize = 13.sp,
                            color = Color.White.copy(alpha = 0.6f)
                        )
                    } else {
                        Text(
                            "Hook 已加载到：",
                            fontSize = 14.sp,
                            color = Color.White
                        )
                        hookApps.forEach { app ->
                            val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                                .format(java.util.Date(app.timeMs))
                            Text(
                                "• ${app.label}（$time）",
                                fontSize = 13.sp,
                                color = Color.White.copy(alpha = 0.8f)
                            )
                        }
                    }
                    DarkGlassButton(
                        text = "诊断",
                        onClick = {
                            val json = SnapPrefs.readCursorJsonText(this@MainActivity)
                                ?: "读不到（将用默认：开启，120ms）"
                            val sb = StringBuilder()
                            sb.append("\n").append(json).append("\n\n")
                            sb.append("\n")
                                .append(if (Permissions.isLsposedInstalled(this@MainActivity)) "已装" else "没装")
                                .append("\n\n")
                            sb.append("\n")
                            if (hookApps.isEmpty()) {
                                sb.append("无\n")
                            } else {
                                hookApps.forEach {
                                    sb.append("• ${it.label}（${it.packageName}）\n")
                                }
                            }
                            sb.append("\n\n")
                                .append("1. LSPosed 里启用了 SnapCopy 模块？\n")
                                .append("2. 作用域里勾了要打字的 App（或全选）？\n")
                                .append("3. 勾完重启过一次手机？\n")
                                .append("4. 上面“Hook 已加载”里有没有那个 App？\n")
                                .append("5. 光标开关在这里是开着的？\n")
                            diagText = sb.toString()
                            showDiag = true
                        },
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }
    }
}
