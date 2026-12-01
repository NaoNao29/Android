package com.naonao.snapcopy

import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import androidx.compose.ui.viewinterop.AndroidView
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
 * v4.0 主界面：底部液态玻璃 TabBar，3 个分区——截屏 / 剪贴板 / 光标。
 * v2 的“手势”tab 随画手势触发一起删了（GestureStore / GestureRecognizer /
 * GestureEditorActivity 三个文件已删），边缘手柄换成了悬浮球，
 * 截屏 tab 里改配悬浮球：位置重置 + 每个手势绑什么动作 + 移动方式
 * （直接拖动 / 长按后拖动）。
 *
 * - 截屏：总开关、悬浮球（位置重置）、悬浮球手势（单击/双击/长按/上滑/
 *   下滑/左滑/右滑各绑一个动作）、立即截屏、权限直达行。
 * - 剪贴板：打开面板（走无障碍服务的 overlay，不 startActivity）、
 *   条数、保存文字、识别文字（最新一张图）、清空。
 * - 光标：开关、速度、LSPosed 直达、分步诊断（LSPosed / 模块启用 /
 *   配置文件 / 已加载 App）、光标测试输入框、导出诊断。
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

    /** v4.0 光标诊断快照（IO 线程读完再交给 UI）。 */
    private data class CursorDiag(
        val lsposedInstalled: Boolean,
        val configJson: String?,
        val configTime: String?,
        val testMode: Boolean
    )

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
     * v4.0：读 CursorHook 留下的 marker 文件（/data/local/tmp 里，
     * 经 su 列出），知道 hook 到底加载进哪些 App 了。只认 24 小时内的；
     * 文件名里的包名是 hook 写时处理过的（非字母数字变 _），
     * 但文件内容第一行就是原包名，以内容为准。
     */
    private fun loadHookApps(): List<HookApp> {
        val now = System.currentTimeMillis()
        return SnapPrefs.listTmpHookMarkers()
            .filter { now - it.second <= 24 * 60 * 60_000L }
            .distinctBy { it.first }
            .sortedByDescending { it.second }
            .map { (pkg, time) ->
                val label = try {
                    val info = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(info).toString()
                } catch (_: PackageManager.NameNotFoundException) {
                    pkg
                } catch (_: Exception) {
                    pkg
                }
                HookApp(pkg, label, time)
            }
    }

    /** v4.0：光标诊断快照（IO 线程上调：读 /data/local/tmp 要走 su）。 */
    private fun loadCursorDiag(): CursorDiag {
        return CursorDiag(
            lsposedInstalled = Permissions.isLsposedInstalled(this),
            configJson = SnapPrefs.readTmpCursorJson(),
            configTime = SnapPrefs.tmpCursorJsonTime(),
            testMode = SnapPrefs.isCursorTestMode()
        )
    }

    /** v4.0：把光标诊断写到 下载/snapcopy_cursor_diag.txt，发给开发者看。 */
    private fun exportCursorDiag(diag: CursorDiag?, hookApps: List<HookApp>) {
        Thread {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            val sb = StringBuilder()
            sb.append("SnapCopy 光标诊断\n")
            sb.append("时间：").append(fmt.format(java.util.Date())).append("\n")
            sb.append("Android：").append(Build.VERSION.RELEASE)
                .append("（API ").append(Build.VERSION.SDK_INT).append("）\n")
            sb.append("设备：").append(Build.MANUFACTURER).append(" ")
                .append(Build.MODEL).append("\n")
            sb.append("LSPosed 已安装：")
                .append(if (Permissions.isLsposedInstalled(this)) "是" else "否").append("\n")
            sb.append("光标开关：")
                .append(if (SnapPrefs.isCursorEnabled(this)) "开" else "关")
                .append("，速度：").append(SnapPrefs.cursorSpeedMsPer100px(this))
                .append("ms/100px，最短：").append(SnapPrefs.cursorMinMs(this))
                .append("ms，最长：").append(SnapPrefs.cursorMaxMs(this))
                .append("ms，插值：").append(SnapPrefs.cursorInterpolator(this).label).append("\n")
            sb.append("测试模式：").append(if (SnapPrefs.isCursorTestMode()) "开" else "关").append("\n")
            sb.append("配置文件 /data/local/tmp/snapcopy_cursor.json：\n")
            sb.append(diag?.configJson ?: "读不到（hook 将用默认：开启，120ms）").append("\n")
            sb.append("配置文件时间：").append(diag?.configTime ?: "读不到").append("\n")
            sb.append("Hook 加载（24h 内）：\n")
            if (hookApps.isEmpty()) {
                sb.append("无\n")
            } else {
                hookApps.forEach {
                    sb.append("• ").append(it.label).append("（").append(it.packageName)
                        .append("）").append(fmt.format(java.util.Date(it.timeMs))).append("\n")
                }
            }
            val text = sb.toString()
            var savedPath: String? = null
            // Android 10+ 用 MediaStore 写下载目录，不用存取权限
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, "snapcopy_cursor_diag.txt")
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    )
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use {
                            it.write(text.toByteArray())
                        }
                        savedPath = "下载/snapcopy_cursor_diag.txt"
                    }
                } catch (_: Exception) {
                }
            }
            if (savedPath == null) {
                try {
                    val dir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS
                    )
                    val f = File(dir, "snapcopy_cursor_diag.txt")
                    f.writeText(text)
                    savedPath = f.absolutePath
                } catch (_: Exception) {
                }
            }
            val path = savedPath
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (path != null) "诊断已导出到 $path" else "导出失败",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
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
                            // v4.0：不直接截，走服务广播——服务截之前会先藏起
                            // 悬浮球 / 悬浮小图 / 钉住图，截出来的图里不会有
                            // 自己的悬浮窗。
                            ScreenshotHelper.requestScreenshotNow(this@MainActivity)
                        }
                    )
                }
            }

            // v6.0：截全屏后自动复制。开着 = 老行为（截完直接复制 + 出小图）；
            // 关掉 = 只截屏出小图、不复制，复制由小图上的“复制”按钮决定。
            // 也可以给悬浮球手势绑“截全屏（不复制）”，效果一样。
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var autoCopy by remember { mutableStateOf(SnapPrefs.autoCopyAfterShot(this@MainActivity)) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("截全屏后自动复制", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        Switch(
                            checked = autoCopy,
                            onCheckedChange = {
                                autoCopy = it
                                SnapPrefs.setAutoCopyAfterShot(this@MainActivity, it)
                            }
                        )
                    }
                    Text(
                        "关掉时，截全屏只出悬浮小图、不复制，点小图上的“复制”才拷走；打开时截完直接复制（以前的样子）。改完立即生效。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("悬浮球", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "屏幕上的 48dp 玻璃圆球：3 秒不动会贴到最近的边缘、缩到 70%、变淡，点一下弹回；" +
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

            // v4.0：悬浮球怎么移动。直接拖动靠时长+速度仲裁（快甩是滑动、
            // 慢拖是移动）；长按后拖动要按住 400ms 抓住再拖，快甩永远不移球。
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("移动悬浮球方式", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "直接拖动：快甩是滑动、慢拖是移动；长按后拖动：按住 400ms 抓住后再拖，快甩永远不移球。改完立即生效。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    var moveMode by remember { mutableStateOf(SnapPrefs.ballMoveMode(this@MainActivity)) }
                    SnapPrefs.BallMoveMode.values().forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    moveMode = mode
                                    SnapPrefs.setBallMoveMode(this@MainActivity, mode)
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(mode.label, fontSize = 15.sp, color = Color.White)
                            if (mode == moveMode) {
                                Text("✓", fontSize = 15.sp, color = Color(0xFF0A84FF))
                            }
                        }
                    }
                }
            }

            // v5.0：悬浮球闲置时怎么办。贴边缩小是新方案（替代 v4 藏一半：
            // 藏一半要把窗口移出屏外，系统会把位置夹回屏内所以一直没生效）。
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("悬浮球闲置时", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "贴边缩小：3 秒不动滑到最近的边缘贴边、缩到 70%、淡到 35%，点一下弹回（位置留在边缘）；只变淡：只降透明度；不处理：一直原样。改完立即生效。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    var idleMode by remember { mutableStateOf(SnapPrefs.ballIdleMode(this@MainActivity)) }
                    SnapPrefs.BallIdleMode.values().forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    idleMode = mode
                                    SnapPrefs.setBallIdleMode(this@MainActivity, mode)
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(mode.label, fontSize = 15.sp, color = Color.White)
                            if (mode == idleMode) {
                                Text("✓", fontSize = 15.sp, color = Color(0xFF0A84FF))
                            }
                        }
                    }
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
                "v6.0 · 截屏只存私有缓存，不进相册",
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
        // v5.0 诊断行：历史里到底写进去没有，一眼就能看出来。
        var diagLine by remember { mutableStateOf("正在读取…") }
        @Suppress("UNUSED_VARIABLE")
        val tick = refreshTick

        LaunchedEffect(tick) {
            count = withContext(Dispatchers.IO) { ClipboardHistory.count(this@MainActivity) }
            favCount = withContext(Dispatchers.IO) { ClipboardHistory.favoriteCount(this@MainActivity) }
            diagLine = withContext(Dispatchers.IO) {
                val items = ClipboardHistory.listItems(this@MainActivity)
                val images = items.count { it.type == ClipType.IMAGE }
                val texts = items.count { it.type == ClipType.TEXT }
                val latest = items.maxOfOrNull { it.timeMs }
                if (items.isEmpty()) {
                    "剪贴板历史：还没有内容——截一张图再看这里有没有变"
                } else {
                    val time = SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(latest ?: 0L))
                    "剪贴板历史：$images 张图片 / $texts 条文字（最新：$time）"
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("剪贴板", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        diagLine,
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Text(
                        "共 $count 条，其中收藏 $favCount 条。点一下重新复制；长按直接粘贴到当前输入框。图片卡片右上角 … 菜单里还有识别文字 / 钉住；面板可以拖动、四个角拖着改大小。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    // v5.0：全选 / 复制 / 粘贴测试行——不用先给悬浮球配手势，
                    // 在这里点一下就能试（先点一下别的 App 的输入框再回来点）。
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DarkGlassButton(
                            text = "全选",
                            onClick = { SnapAccessibilityService.requestSelectAll(this@MainActivity) }
                        )
                        DarkGlassButton(
                            text = "复制",
                            onClick = { SnapAccessibilityService.requestCopy(this@MainActivity) }
                        )
                        DarkGlassButton(
                            text = "粘贴",
                            onClick = { SnapAccessibilityService.requestPaste(this@MainActivity) }
                        )
                    }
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
                        text = "识别文字（最新一张图）",
                        onClick = {
                            // v4.0：OCR 入口之一。先找剪贴板里最新的一张图，
                            // 没有就退回上次截的图；都没有就提示。
                            Thread {
                                val latest = ClipboardHistory.listItems(this@MainActivity)
                                    .firstOrNull { it.type == ClipType.IMAGE }
                                    ?.filePath?.let { File(it) }?.takeIf { it.exists() }
                                    ?: SnapPrefs.lastShotPath(this@MainActivity)
                                        ?.let { File(it) }?.takeIf { it.exists() }
                                runOnUiThread {
                                    if (latest == null) {
                                        Toast.makeText(
                                            this@MainActivity,
                                            "还没有截过图",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        ScreenshotHelper.requestOcr(this@MainActivity, latest)
                                    }
                                }
                            }.start()
                        }
                    )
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
        var cursorSpeed by remember { mutableStateOf(SnapPrefs.cursorSpeedMsPer100px(this).toFloat()) }
        var cursorMin by remember { mutableStateOf(SnapPrefs.cursorMinMs(this).toFloat()) }
        var cursorMax by remember { mutableStateOf(SnapPrefs.cursorMaxMs(this).toFloat()) }
        var cursorInterp by remember { mutableStateOf(SnapPrefs.cursorInterpolator(this)) }
        var diag by remember { mutableStateOf<CursorDiag?>(null) }
        var testMode by remember { mutableStateOf(SnapPrefs.isCursorTestMode()) }
        @Suppress("UNUSED_VARIABLE")
        val tick = refreshTick

        // 诊断要走 su 读 /data/local/tmp，放 IO 线程；每次回这个 tab 都刷新一次
        LaunchedEffect(tick) {
            diag = withContext(Dispatchers.IO) { loadCursorDiag() }
            testMode = withContext(Dispatchers.IO) { SnapPrefs.isCursorTestMode() }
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
                        "用法：先在 LSPosed 里启用 SnapCopy，勾选要生效的 App（或全选），重启一次。之后这里的开关和参数改完就生效，不用再重启。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    // v6.0：固定时长滑杆改成按速度算——以前是固定 120ms，
                    // 光标挪得近也要滑满 120ms（显得拖沓），挪得远 120ms 就滑完
                    // （显得一跳），所以一下快一下慢。现在时长 = 距离÷100×速度，
                    // 再夹在最短/最长之间，不管挪多远，滑的速度都是一样的。
                    Text(
                        "为什么之前一下快一下慢：以前是固定时长。短距离也得滑满 120ms（慢吞吞），长距离 120ms 就滑完（一跳一跳）。现在按速度算，不管多远滑的速度都一样。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    Text("速度：${cursorSpeed.toInt()}ms / 100px（20–200，越小越快）", fontSize = 14.sp, color = Color.White)
                    Slider(
                        value = cursorSpeed,
                        onValueChange = {
                            cursorSpeed = it
                            SnapPrefs.setCursorSpeedMsPer100px(this@MainActivity, it.toInt())
                        },
                        valueRange = 20f..200f
                    )
                    Text("最短时长：${cursorMin.toInt()}ms（40–200）", fontSize = 14.sp, color = Color.White)
                    Slider(
                        value = cursorMin,
                        onValueChange = {
                            cursorMin = it
                            SnapPrefs.setCursorMinMs(this@MainActivity, it.toInt())
                        },
                        valueRange = 40f..200f
                    )
                    Text("最长时长：${cursorMax.toInt()}ms（100–500）", fontSize = 14.sp, color = Color.White)
                    Slider(
                        value = cursorMax,
                        onValueChange = {
                            cursorMax = it
                            SnapPrefs.setCursorMaxMs(this@MainActivity, it.toInt())
                        },
                        valueRange = 100f..500f
                    )
                    Text("插值方式", fontSize = 14.sp, color = Color.White)
                    SnapPrefs.CursorInterpolator.values().forEach { interp ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    cursorInterp = interp
                                    SnapPrefs.setCursorInterpolator(this@MainActivity, interp)
                                }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(interp.label, fontSize = 15.sp, color = Color.White)
                            if (interp == cursorInterp) {
                                Text("✓", fontSize = 15.sp, color = Color(0xFF0A84FF))
                            }
                        }
                    }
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

            // v4.0 诊断：一步一步对上号，每一步都能看到是真是假
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("诊断：一步一步对上号", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    DiagRow(
                        title = "① LSPosed 已安装",
                        ok = diag?.lsposedInstalled,
                        detail = when {
                            diag == null -> "正在检查…"
                            diag!!.lsposedInstalled -> "已安装"
                            else -> "没装 LSPosed 管理器"
                        }
                    )
                    // ② 模块启用：App 检测不到，只能手动确认，给直达入口
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "② 模块已启用",
                                fontSize = 14.sp,
                                color = Color.White,
                                modifier = Modifier.weight(1f)
                            )
                            Text("需手动确认", fontSize = 14.sp, color = Color(0xFFFFC107))
                        }
                        Text(
                            "App 检测不到这一步：去 LSPosed → 模块，确认 SnapCopy 的开关是开的，作用域里勾了要打字的 App。",
                            fontSize = 13.sp,
                            color = Color.White.copy(alpha = 0.6f)
                        )
                        DarkGlassButton(
                            text = "去 LSPosed 查看",
                            onClick = {
                                if (!Permissions.openLsposed(this@MainActivity)) {
                                    Toast.makeText(this@MainActivity, "没装 LSPosed 管理器", Toast.LENGTH_SHORT).show()
                                }
                            }
                        )
                    }
                    DiagRow(
                        title = "③ 配置文件已写入 /data/local/tmp",
                        ok = if (diag == null) null else diag!!.configJson != null,
                        detail = when {
                            diag == null -> "正在检查…"
                            diag!!.configJson != null -> diag!!.configJson!!
                            else -> "读不到（hook 将用默认：开启，120ms）"
                        }
                    )
                    diag?.configTime?.let {
                        Text(
                            "写入时间：$it",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.5f)
                        )
                    }
                    Text(
                        "④ Hook 已加载到 App（24 小时内）",
                        fontSize = 14.sp,
                        color = Color.White
                    )
                    if (hookApps.isEmpty()) {
                        Text(
                            "还没有 App 加载过 hook。上面 ①–③ 都对了、重启过一次手机，还是没有，就看下面的光标测试。",
                            fontSize = 13.sp,
                            color = Color.White.copy(alpha = 0.6f)
                        )
                    } else {
                        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                        hookApps.forEach { app ->
                            Text(
                                "• ${app.label}（${fmt.format(java.util.Date(app.timeMs))}）",
                                fontSize = 13.sp,
                                color = Color.White.copy(alpha = 0.8f)
                            )
                        }
                    }
                    DarkGlassButton(
                        text = "刷新诊断",
                        onClick = { refreshTick++ },
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }

            // v4.0 光标测试：hook 默认跳过 SnapCopy 自己，测试模式关掉这个跳过，
            // 在这里打字就能立刻看到 hook 到底动不动
            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("光标测试", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "hook 默认跳过 SnapCopy 自己，所以平时在这里打字看不到效果。" +
                            "开测试模式后，hook 不再跳过本 App：退出重进，在下面打字，" +
                            "光标滑就是 hook 已加载；不滑就是 LSPosed 根本没把 hook 加载进来。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    AndroidView(
                        factory = { ctx ->
                            android.widget.EditText(ctx).apply {
                                hint = "在这里打字，看看光标滑不滑"
                                textSize = 16f
                                setTextColor(android.graphics.Color.WHITE)
                                setHintTextColor(0x80FFFFFF.toInt())
                                val d = ctx.resources.displayMetrics.density
                                setPadding(
                                    (16 * d).toInt(), (14 * d).toInt(),
                                    (16 * d).toInt(), (14 * d).toInt()
                                )
                                background = android.graphics.drawable.GradientDrawable().apply {
                                    setColor(0xFF2C2C2E.toInt())
                                    cornerRadius = 16 * d
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                    )
                    DarkGlassButton(
                        text = if (testMode) "关闭测试模式" else "开启测试模式",
                        onClick = {
                            val next = !testMode
                            SnapPrefs.setCursorTestMode(next)
                            testMode = next
                            Toast.makeText(
                                this@MainActivity,
                                if (next) "测试模式已开：退出 App 重进，回来在这里打字"
                                else "测试模式已关",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    )
                    Text(
                        "测试模式只用来定位问题，平时不用开着；测完关掉更干净。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                }
            }

            DarkGlassCard(hazeState = hazeState) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("如果还是没效果", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(
                        "1. LSPosed → 模块 → SnapCopy 开关开了？\n" +
                            "2. 作用域里勾了要打字的 App（想哪都有效就全选）？\n" +
                            "3. 勾完重启过一次手机？\n" +
                            "4. 上面诊断 ③ 配置文件读到了？\n" +
                            "5. 诊断 ④ 里有那个 App？\n" +
                            "6. 光标测试：开了测试模式、重进后打字，光标滑吗？\n" +
                            "滑 = LSPosed 已加载、hook 能动，问题出在别的 App（比如微信的输入框走的不是同一条路）；" +
                            "不滑 = LSPosed 根本没把 hook 加载进来，重点查 1–3。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                    DarkGlassButton(
                        text = "导出诊断",
                        onClick = { exportCursorDiag(diag, hookApps) },
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    Text(
                        "导出到 下载/snapcopy_cursor_diag.txt，里面有配置内容、hook 加载记录、系统版本，发给开发者看。",
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.6f)
                    )
                }
            }
        }
    }

    @Composable
    private fun DiagRow(title: String, ok: Boolean?, detail: String) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(title, fontSize = 14.sp, color = Color.White)
                Text(detail, fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f))
            }
            Text(
                when (ok) {
                    true -> "✓"
                    false -> "✗"
                    null -> "…"
                },
                fontSize = 16.sp,
                color = when (ok) {
                    true -> Color(0xFF4ADE80)
                    false -> Color(0xFFFF6B6B)
                    null -> Color.White.copy(alpha = 0.6f)
                },
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}
