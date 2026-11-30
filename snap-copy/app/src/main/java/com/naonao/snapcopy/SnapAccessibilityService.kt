package com.naonao.snapcopy

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * v2.0 触发层：无障碍服务，不是 LSPosed 模块，所以开关立即生效，不用重启。
 *
 * 最重要的改动（用户反馈：触发截图时会跳 App）：
 * 截图、裁剪、画框、剪贴板这四条触发路径一律不 startActivity，
 * 只用 WindowManager 的 TYPE_ACCESSIBILITY_OVERLAY 窗口在当前屏幕上原地操作，
 * 当前 App 一直在下面、不被打断。
 * - 边缘向内滑 = root 截屏 → 左下角悬浮小图（5 秒后自己消失），不点它什么都不发生
 * - 悬浮小图点“裁剪” = 全屏 overlay 上直接在截图上拖框，确认后复制、关掉
 * - 直接画框 = 全屏透明 overlay 在真屏上画框，松手藏 overlay、250ms 后截、裁、复制
 * - 底部上滑 = 剪贴板 overlay（Compose 面板，和 ClipboardActivity 同一套 UI）
 * 只有用户主动点开 App 图标进的 MainActivity / 手势编辑器才是 Activity。
 *
 * 第二个改动（用户反馈：边缘条把别的 App 盖住了，点不了）：
 * v1 左右各一条 24dp 宽、整屏高的透明条 + 底部整宽 24dp 条，
 * 而且 OnTouchListener 对所有事件都 return true，边缘开始的任何触摸都被吃掉，
 * 底下 App 的按钮、侧边栏、系统返回手势全收不到。
 * v2 改成小的悬浮触发手柄：一边一个，宽 8dp、高 120dp、半透明小圆片，
 * 贴在屏幕边缘中间偏上（默认高度 35% 处），可上下拖动换位置（位置存 prefs）。
 * 只有从手柄上开始的滑动才归我们，边缘其余地方全部让给系统和 App。
 * 手柄触摸：DOWN 只记录起点；向内滑过 20dp 才确认触发；上下拖是换位置；
 * 长按 400ms 出菜单（画手势 / 打开剪贴板 / 立即截屏）；底部整宽条直接删掉。
 * 一个实在话：单窗口的 OnTouchListener 在 DOWN 返回 false 就收不到后面的
 * MOVE/UP，所以 DOWN 必须先接住才能判断是滑动还是点按；点按手柄本身不会
 * 触发任何事，但那 8×120dp 的一块确实会被我们接住——比起原来 24dp×整屏，
 * 挡住的面积已经小了两个数量级，而且手柄可以拖走、可以关掉。
 *
 * 防残留：手势绘制、全屏裁剪、画框、模式 sheet、OCR 结果这些 overlay，
 * 退出/取消时立刻移除，另外各加一个 30 秒超时自动移除的保护；
 * 钉住的图是用户有意留下的，不设超时，点 ✕ 立刻移除。
 * 边缘薄区（左右 24dp）+ 底部薄区（24dp 高）都是 TYPE_ACCESSIBILITY_OVERLAY，
 * 只占边缘一小条，不会吃掉中间 App 的点击和滑动。
 */
class SnapAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_OVERLAY_ON = "com.naonao.snapcopy.OVERLAY_ON"
        const val ACTION_OVERLAY_OFF = "com.naonao.snapcopy.OVERLAY_OFF"
        const val ACTION_PASTE_REQUEST = "com.naonao.snapcopy.PASTE_REQUEST"
        const val ACTION_SHOW_THUMBNAIL = "com.naonao.snapcopy.SHOW_THUMBNAIL"
        const val ACTION_PIN_IMAGE = "com.naonao.snapcopy.PIN_IMAGE"
        const val ACTION_UNPIN_IMAGE = "com.naonao.snapcopy.UNPIN_IMAGE"
        const val ACTION_SHOW_CLIPBOARD = "com.naonao.snapcopy.SHOW_CLIPBOARD"
        const val ACTION_OCR = "com.naonao.snapcopy.OCR"
        const val ACTION_SCREENSHOT_NOW = "com.naonao.snapcopy.SCREENSHOT_NOW"
        const val EXTRA_PATH = "path"

        fun setOverlayEnabled(context: Context, enabled: Boolean) {
            context.sendBroadcast(
                Intent(if (enabled) ACTION_OVERLAY_ON else ACTION_OVERLAY_OFF)
                    .setPackage(context.packageName)
            )
        }

        /** 剪贴板面板拖完松手时调：先由调用方把图放进剪贴板，再发这个广播来粘贴。 */
        fun requestPaste(context: Context) {
            context.sendBroadcast(
                Intent(ACTION_PASTE_REQUEST).setPackage(context.packageName)
            )
        }
    }

    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handleViews = mutableListOf<View>()
    private var gestureOverlay: View? = null
    private var modeSheet: View? = null
    private var handleMenu: View? = null
    // 30 秒超时自动移除的保护（手势/模式 sheet/裁剪/画框/OCR 结果）
    private val autoRemoveRunnables = mutableMapOf<View, Runnable>()

    // Snapper 3 式悬浮层（和边缘层无关，关总开关也不影响已钉住的图）
    private var thumbnailView: View? = null
    private var thumbnailDismissRunnable: Runnable? = null
    private var pinView: View? = null
    private var pinImageView: ImageView? = null
    private var cropOverlay: View? = null
    private var drawRectOverlay: View? = null
    private var clipboardComposeView: ComposeView? = null
    private var clipboardLifecycleOwner: OverlayLifecycleOwner? = null
    private var ocrResultView: View? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_OVERLAY_ON -> addOverlays()
                ACTION_OVERLAY_OFF -> removeOverlays()
                ACTION_PASTE_REQUEST -> performPaste()
                ACTION_SHOW_THUMBNAIL -> intent.getStringExtra(EXTRA_PATH)?.let {
                    showFloatingThumbnail(File(it))
                }
                ACTION_PIN_IMAGE -> intent.getStringExtra(EXTRA_PATH)?.let {
                    pinImage(File(it))
                }
                ACTION_UNPIN_IMAGE -> closePin()
                ACTION_SHOW_CLIPBOARD -> showClipboardOverlay()
                ACTION_OCR -> intent.getStringExtra(EXTRA_PATH)?.let {
                    showOcrResult(File(it))
                }
                ACTION_SCREENSHOT_NOW -> handleScreenshotTrigger()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_OVERLAY_ON)
            addAction(ACTION_OVERLAY_OFF)
            addAction(ACTION_PASTE_REQUEST)
            addAction(ACTION_SHOW_THUMBNAIL)
            addAction(ACTION_PIN_IMAGE)
            addAction(ACTION_UNPIN_IMAGE)
            addAction(ACTION_SHOW_CLIPBOARD)
            addAction(ACTION_OCR)
            addAction(ACTION_SCREENSHOT_NOW)
        }
        registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        GestureStore.ensureSeeded(this)
        if (SnapPrefs.isMasterEnabled(this)) addOverlays()
    }

    override fun onDestroy() {
        removeOverlays()
        closeThumbnail()
        closePin()
        closeCropOverlay()
        closeDrawRectOverlay()
        closeClipboardOverlay()
        closeOcrResult()
        closeHandleMenu()
        serviceScope.cancel()
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // ---------- 悬浮层基础 ----------

    // ---------- 30 秒超时自动移除保护 ----------

    /** 给一个 overlay 上 30 秒保险：到时间还没手动关就自动移除，绝不残留挡屏。 */
    private fun scheduleAutoRemove(view: View, delayMs: Long = 30_000L) {
        cancelAutoRemove(view)
        val r = Runnable {
            autoRemoveRunnables.remove(view)
            when (view) {
                gestureOverlay -> closeGestureDrawMode()
                modeSheet -> closeModeSheet()
                handleMenu -> closeHandleMenu()
                cropOverlay -> closeCropOverlay()
                drawRectOverlay -> closeDrawRectOverlay()
                ocrResultView -> closeOcrResult()
                else -> safeRemoveView(view)
            }
        }
        autoRemoveRunnables[view] = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelAutoRemove(view: View) {
        autoRemoveRunnables.remove(view)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun addOverlays() {
        if (handleViews.isNotEmpty()) return
        if (!SnapPrefs.isMasterEnabled(this)) return
        when (SnapPrefs.edgeSide(this)) {
            "left" -> addHandleView(Gravity.START)
            "right" -> addHandleView(Gravity.END)
            "both" -> {
                addHandleView(Gravity.START)
                addHandleView(Gravity.END)
            }
            else -> { /* off：边缘触发关闭，截屏走通知栏 / 悬浮小图 / App 内按钮 */ }
        }
    }

    private fun removeOverlays() {
        handleViews.forEach { safeRemoveView(it) }
        handleViews.clear()
        closeGestureDrawMode()
        closeModeSheet()
        closeHandleMenu()
    }

    private fun safeRemoveView(view: View) {
        cancelAutoRemove(view)
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    private fun overlayParams(width: Int, height: Int, gravity: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }
    }

    /**
     * 悬浮触发手柄：宽 8dp、高 120dp 的半透明小圆片，贴在屏幕边缘中间偏上。
     * 默认位置：屏幕高度 35% 处（可上下拖动换位置，位置存 prefs）。
     * 只有从手柄上开始的滑动才归我们；边缘其余地方全部让给系统和 App，
     * 底部整宽条已经删掉，底部手势/导航区不再被挡。
     *
     * 触摸逻辑：
     * - DOWN：只记录起点（但必须返回 true 才能继续收到 MOVE/UP，
     *   单窗口监听器在 DOWN 返回 false 就会丢掉整条手势，这是 Android 的规矩）。
     * - 向内滑过 20dp：确认是截屏触发，消费事件，截屏。
     * - 上下拖过 24dp：拖动换位置，松手保存高度比例。
     * - 长按 400ms：出菜单（画手势 / 打开剪贴板 / 立即截屏）。
     * - 只是点一下：什么都不做、不触发。
     */
    private fun addHandleView(gravity: Int) {
        val width = dp(SnapPrefs.handleWidthDp(this))
        val height = dp(120)
        val view = View(this).apply {
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x88FFFFFF.toInt())
                cornerRadius = dp(4).toFloat()
            }
            background = bg
        }
        val screenHeight = resources.displayMetrics.heightPixels
        val params = overlayParams(width, height, gravity or Gravity.TOP).apply {
            y = (SnapPrefs.handleYFrac(this@SnapAccessibilityService) *
                (screenHeight - height)).toInt().coerceIn(0, screenHeight - height)
        }
        var downRawX = 0f
        var downRawY = 0f
        var downY = 0
        var triggered = false
        var dragging = false
        var longPressFired = false
        val longPressRunnable = Runnable {
            longPressFired = true
            showHandleMenu()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downY = params.y
                    triggered = false
                    dragging = false
                    longPressFired = false
                    mainHandler.postDelayed(
                        longPressRunnable,
                        SnapPrefs.longPressMs(this).toLong()
                    )
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val inward = if (gravity == Gravity.START) dx else -dx
                    if (!triggered && !longPressFired && inward > dp(20)) {
                        triggered = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        handleScreenshotTrigger()
                        return@setOnTouchListener true
                    }
                    if (!triggered && !longPressFired && abs(dy) > dp(24) &&
                        abs(dy) > abs(dx)
                    ) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        params.y = (downY + dy).toInt()
                            .coerceIn(0, screenHeight - height)
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        SnapPrefs.setHandleYFrac(
                            this,
                            params.y.toFloat() / (screenHeight - height)
                        )
                    }
                    // 只是点一下：什么都不做
                    true
                }
                else -> true
            }
        }
        try {
            windowManager.addView(view, params)
            handleViews.add(view)
        } catch (_: Exception) {
        }
    }

    /** 手柄长按菜单：画手势 / 打开剪贴板 / 立即截屏 / 取消（底部上滑入口改到这里）。 */
    private fun showHandleMenu() {
        if (handleMenu != null) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF21E1E1E.toInt())
                cornerRadius = dp(28).toFloat()
            }
            background = bg
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val title = TextView(this).apply {
            text = "SnapCopy"
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(title)
        fun addButton(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF2C2C2E.toInt())
                setOnClickListener {
                    closeHandleMenu()
                    action()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            root.addView(button, lp)
        }
        addButton("画手势") { enterGestureDrawMode() }
        addButton("打开剪贴板") { showClipboardOverlay() }
        addButton("立即截屏") { doScreenshotToThumbnail() }
        addButton("取消") { }
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        )
        try {
            windowManager.addView(root, params)
            handleMenu = root
            scheduleAutoRemove(root)
        } catch (_: Exception) {
        }
    }

    private fun closeHandleMenu() {
        handleMenu?.let { safeRemoveView(it) }
        handleMenu = null
    }

    // ---------- 截屏触发（全程不启动 Activity） ----------

    private fun handleScreenshotTrigger() {
        when (SnapPrefs.regionMode(this)) {
            "full_crop" -> doScreenshotToThumbnail()
            "draw_rect" -> showDrawRectOverlay()
            else -> showModeSheet()
        }
    }

    /** 默认路径：root 截完直接出悬浮小图，当前 App 不被打断；想裁就点小图上的“裁剪”。 */
    private fun doScreenshotToThumbnail() {
        Thread {
            val file = ScreenshotHelper.takeScreenshot(this)
            mainHandler.post {
                if (file == null) {
                    Toast.makeText(this, "截屏失败，请检查 root 权限", Toast.LENGTH_SHORT).show()
                } else {
                    showFloatingThumbnail(file)
                }
            }
        }.start()
    }

    /** 每次都问：底部弹出三个深色玻璃按钮，选完就走（已经是 overlay，不切任务）。 */
    private fun showModeSheet() {
        if (modeSheet != null) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xF21E1E1E.toInt())
                cornerRadius = dp(28).toFloat()
            }
            background = bg
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val title = TextView(this).apply {
            text = "截屏方式"
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(title)
        fun addButton(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF2C2C2E.toInt())
                setOnClickListener {
                    closeModeSheet()
                    action()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            root.addView(button, lp)
        }
        addButton("全屏截屏（出悬浮小图）") { doScreenshotToThumbnail() }
        addButton("直接画框只截框里") { showDrawRectOverlay() }
        addButton("取消") { }
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        )
        windowManager.addView(root, params)
        modeSheet = root
        scheduleAutoRemove(root)
    }

    private fun closeModeSheet() {
        modeSheet?.let { safeRemoveView(it) }
        modeSheet = null
    }

    // ---------- 画手势模式（自定义 View，不用 android.gesture） ----------

    /** 全屏画手势的 View：自己记点、自己画轨迹，不依赖任何系统手势库。 */
    private inner class GestureDrawView(
        context: Context,
        private val onFinished: (List<RecogPoint>) -> Unit
    ) : View(context) {
        private val points = mutableListOf<PointF>()
        private val path = Path()
        private val paint = Paint().apply {
            color = 0xFF4ADE80.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 12f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(path, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    points.clear()
                    path.reset()
                    path.moveTo(event.x, event.y)
                    points.add(PointF(event.x, event.y))
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until event.historySize) {
                        val hx = event.getHistoricalX(i)
                        val hy = event.getHistoricalY(i)
                        points.add(PointF(hx, hy))
                        path.lineTo(hx, hy)
                    }
                    points.add(PointF(event.x, event.y))
                    path.lineTo(event.x, event.y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    onFinished(points.map { RecogPoint(it.x, it.y) })
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    points.clear()
                    path.reset()
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    private fun enterGestureDrawMode() {
        if (gestureOverlay != null) return
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x88000000.toInt())
        }
        val hint = TextView(this).apply {
            text = "在屏幕上画手势，松手识别（Z=截屏，C=剪贴板）"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC1E1E1E.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val drawView = GestureDrawView(this) { points ->
            val prediction = recognizePoints(points)
            closeGestureDrawMode()
            if (prediction != null) handleRecognizedGesture(prediction.name)
        }
        val close = Button(this).apply {
            text = "取消"
            setTextColor(Color.WHITE)
            setBackgroundColor(0xFF2C2C2E.toInt())
            setOnClickListener { closeGestureDrawMode() }
        }
        val hintLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; topMargin = dp(48) }
        val closeLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(48) }
        root.addView(drawView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(hint, hintLp)
        root.addView(close, closeLp)
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        windowManager.addView(root, params)
        gestureOverlay = root
        scheduleAutoRemove(root)
    }

    private fun closeGestureDrawMode() {
        gestureOverlay?.let { safeRemoveView(it) }
        gestureOverlay = null
    }

    /** 和手势编辑器同一套识别器、同一份 gestures.json、同一个阈值。 */
    private fun recognizePoints(points: List<RecogPoint>): RecogPrediction? {
        if (points.size < 3) {
            Toast.makeText(this, "手势太短了", Toast.LENGTH_SHORT).show()
            return null
        }
        val predictions = GestureStore.recognize(this, points)
        val threshold = SnapPrefs.gestureThreshold(this)
        if (predictions.isEmpty()) {
            GestureStore.logAttempt(this, "未识别")
            Toast.makeText(this, "未识别出这个手势", Toast.LENGTH_SHORT).show()
            return null
        }
        val top = predictions[0]
        val triggered = top.score >= threshold
        GestureStore.logAttempt(
            this,
            "${top.name} score=${String.format("%.2f", top.score)} " +
                if (triggered) "已触发" else "分数不足（阈值 $threshold）"
        )
        Toast.makeText(
            this,
            "识别：${top.name}（${String.format("%.2f", top.score)}）" +
                if (triggered) "，已触发" else "，分数不足未触发",
            Toast.LENGTH_SHORT
        ).show()
        return if (triggered) top else null
    }

    private fun handleRecognizedGesture(name: String) {
        when (name) {
            "Z" -> handleScreenshotTrigger()
            "C" -> showClipboardOverlay()
            else -> Toast.makeText(this, "已识别手势：$name", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Snapper 3 式悬浮小图 ----------

    private fun decodeScaled(file: File, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxDim) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        } catch (_: Exception) {
            null
        }
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xFF3A3A3C.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { onClick() }
        }
    }

    /**
     * 悬浮小图：左下角，可拖动，带操作栏（裁剪 / 复制 / 钉住 / 分享 / 保存 / 识别 / 关闭）。
     * 不点它 5 秒后自己消失；点一下图片（不拖动）= 打开裁剪 overlay。
     * 全程不启动 Activity，当前 App 一直在下面。
     */
    fun showFloatingThumbnail(file: File) {
        closeThumbnail()
        Thread {
            val bitmap = decodeScaled(file, 480)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val bg = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xE61E1E1E.toInt())
                        cornerRadius = dp(20).toFloat()
                    }
                    background = bg
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    maxWidth = dp(220)
                    maxHeight = dp(320)
                }
                val barScroll = HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                }
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, dp(6), 0, 0)
                }
                fun barButton(label: String, action: () -> Unit) {
                    val b = smallButton(label, action)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(6) }
                    bar.addView(b, lp)
                }
                barButton("裁剪") { showCropOverlay(file) }
                barButton("截屏") {
                    closeThumbnail()
                    doScreenshotToThumbnail()
                }
                barButton("复制") {
                    ScreenshotHelper.copyImageToClipboard(this, file)
                    closeThumbnail()
                }
                barButton("钉住") { pinImage(file) }
                barButton("分享") { ScreenshotHelper.shareImage(this, file) }
                barButton("保存") { ScreenshotHelper.saveToGallery(this, file) }
                barButton("识别") { showOcrResult(file) }
                barButton("关闭") { closeThumbnail() }
                barScroll.addView(bar)
                container.addView(image)
                container.addView(barScroll)

                // 拖动小图移动位置；轻点（几乎没动）= 打开裁剪
                var downRawX = 0f
                var downRawY = 0f
                var downTime = 0L
                var moved = false
                val params = overlayParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply {
                    x = dp(16)
                    y = dp(120)
                }
                image.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = event.rawX
                            downRawY = event.rawY
                            downTime = System.currentTimeMillis()
                            moved = false
                            resetThumbnailTimer()
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - downRawX
                            val dy = event.rawY - downRawY
                            if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                            if (moved) {
                                params.x = (params.x + dx).toInt()
                                params.y = (params.y - dy).toInt()
                                try {
                                    windowManager.updateViewLayout(container, params)
                                } catch (_: Exception) {
                                }
                                downRawX = event.rawX
                                downRawY = event.rawY
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            if (!moved && System.currentTimeMillis() - downTime < 300) {
                                showCropOverlay(file)
                            }
                            true
                        }
                        else -> true
                    }
                }
                try {
                    windowManager.addView(container, params)
                    thumbnailView = container
                    resetThumbnailTimer()
                } catch (_: Exception) {
                    bitmap.recycle()
                }
            }
        }.start()
    }

    private fun resetThumbnailTimer() {
        thumbnailDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { closeThumbnail() }
        thumbnailDismissRunnable = r
        mainHandler.postDelayed(r, 5000)
    }

    private fun closeThumbnail() {
        thumbnailDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        thumbnailDismissRunnable = null
        thumbnailView?.let { safeRemoveView(it) }
        thumbnailView = null
    }

    // ---------- 钉住：跨 App 一直悬在屏幕上的图 ----------

    fun pinImage(file: File) {
        closePin()
        Thread {
            val bitmap = decodeScaled(file, 720)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "钉住失败", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    val bg = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xE61E1E1E.toInt())
                        cornerRadius = dp(20).toFloat()
                    }
                    background = bg
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                }
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val label = TextView(this).apply {
                    text = "已钉住"
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setPadding(dp(4), 0, dp(8), 0)
                }
                val opacityBar = SeekBar(this).apply {
                    max = 100
                    progress = (SnapPrefs.pinOpacity(this@SnapAccessibilityService) * 100).toInt()
                    layoutParams = LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                val closeBtn = smallButton("✕") { closePin() }
                header.addView(label)
                header.addView(opacityBar)
                header.addView(closeBtn)
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    adjustViewBounds = true
                    maxWidth = dp(320)
                    maxHeight = dp(480)
                    alpha = SnapPrefs.pinOpacity(this@SnapAccessibilityService)
                }
                pinImageView = image
                opacityBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seekBar: SeekBar?, progress: Int, fromUser: Boolean
                    ) {
                        val alpha = (progress / 100f).coerceIn(0.3f, 1.0f)
                        image.alpha = alpha
                        if (fromUser) SnapPrefs.setPinOpacity(this@SnapAccessibilityService, alpha)
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
                container.addView(header)
                container.addView(image)
                val params = overlayParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    x = dp(32)
                    y = dp(200)
                }
                // 拖 header 移动整张钉住的图
                var downRawX = 0f
                var downRawY = 0f
                header.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downRawX = event.rawX
                            downRawY = event.rawY
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            params.x = (params.x + (event.rawX - downRawX)).toInt()
                            params.y = (params.y + (event.rawY - downRawY)).toInt()
                            try {
                                windowManager.updateViewLayout(container, params)
                            } catch (_: Exception) {
                            }
                            downRawX = event.rawX
                            downRawY = event.rawY
                            true
                        }
                        else -> true
                    }
                }
                try {
                    windowManager.addView(container, params)
                    pinView = container
                    Toast.makeText(this, "已钉住，点 ✕ 取消", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    bitmap.recycle()
                }
            }
        }.start()
    }

    private fun closePin() {
        pinView?.let { safeRemoveView(it) }
        pinView = null
        pinImageView = null
    }

    // ---------- 裁剪 overlay：在当前屏幕上直接拖框 ----------

    /**
     * 在 overlay 里画截图 + 拖框的 View：
     * 框里拖 = 移动，拖边/角 = 改大小，框外拖 = 重新画框。
     * 坐标直接换算回原图像素，确认后复制、关掉，全程不切任务。
     */
    private inner class CropDrawView(context: Context, private val bitmap: Bitmap) : View(context) {
        private var imgRect = RectF()
        private var rect: RectF? = null
        private var dragMode = 0 // 0 新建 1 移动 2 改大小
        private var startX = 0f
        private var startY = 0f
        private var startRect = RectF()
        private var resizeEdge = 0
        private val dimPaint = Paint().apply { color = 0x73000000.toInt() }
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
            isAntiAlias = true
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val scale = min(
                w.toFloat() / bitmap.width,
                h.toFloat() / bitmap.height
            )
            val dw = bitmap.width * scale
            val dh = bitmap.height * scale
            imgRect = RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawBitmap(bitmap, null, imgRect, null)
            val r = rect
            if (r == null) return
            canvas.drawRect(0f, 0f, width.toFloat(), r.top, dimPaint)
            canvas.drawRect(0f, r.bottom, width.toFloat(), height.toFloat(), dimPaint)
            canvas.drawRect(0f, r.top, r.left, r.bottom, dimPaint)
            canvas.drawRect(r.right, r.top, width.toFloat(), r.bottom, dimPaint)
            canvas.drawRect(r, borderPaint)
        }

        /** 框在原图里的像素区域，没有框就返回 null。 */
        fun bitmapRect(): android.graphics.Rect? {
            val r = rect ?: return null
            if (imgRect.width() <= 0f) return null
            val scale = bitmap.width / imgRect.width()
            val left = ((r.left - imgRect.left) * scale).toInt()
            val top = ((r.top - imgRect.top) * scale).toInt()
            val w = (r.width() * scale).toInt()
            val h = (r.height() * scale).toInt()
            return android.graphics.Rect(left, top, left + w, top + h)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val tol = 28f * resources.displayMetrics.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    val current = rect
                    if (current == null) {
                        dragMode = 0
                        rect = RectF(event.x, event.y, event.x, event.y)
                    } else {
                        var edge = 0
                        if (abs(event.x - current.left) < tol) edge = edge or 1
                        if (abs(event.x - current.right) < tol) edge = edge or 2
                        if (abs(event.y - current.top) < tol) edge = edge or 4
                        if (abs(event.y - current.bottom) < tol) edge = edge or 8
                        resizeEdge = edge
                        startRect = RectF(current)
                        dragMode = when {
                            edge != 0 -> 2
                            current.contains(event.x, event.y) -> 1
                            else -> 0
                        }
                        if (dragMode == 0) rect = RectF(event.x, event.y, event.x, event.y)
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val current = rect ?: return true
                    when (dragMode) {
                        0 -> {
                            rect = RectF(
                                min(startX, event.x), min(startY, event.y),
                                max(startX, event.x), max(startY, event.y)
                            )
                        }
                        1 -> {
                            val dx = event.x - startX
                            val dy = event.y - startY
                            rect = RectF(
                                startRect.left + dx, startRect.top + dy,
                                startRect.right + dx, startRect.bottom + dy
                            )
                            startX = event.x
                            startY = event.y
                            startRect = RectF(rect!!)
                        }
                        2 -> {
                            var l = startRect.left
                            var t = startRect.top
                            var r = startRect.right
                            var b = startRect.bottom
                            val dx = event.x - startX
                            val dy = event.y - startY
                            if (resizeEdge and 1 != 0) l = startRect.left + dx
                            if (resizeEdge and 2 != 0) r = startRect.right + dx
                            if (resizeEdge and 4 != 0) t = startRect.top + dy
                            if (resizeEdge and 8 != 0) b = startRect.bottom + dy
                            if (r - l > 20 && b - t > 20) rect = RectF(l, t, r, b)
                        }
                    }
                    // 框不能拖出图片范围
                    rect?.let {
                        it.left = it.left.coerceIn(imgRect.left, imgRect.right)
                        it.top = it.top.coerceIn(imgRect.top, imgRect.bottom)
                        it.right = it.right.coerceIn(imgRect.left, imgRect.right)
                        it.bottom = it.bottom.coerceIn(imgRect.top, imgRect.bottom)
                    }
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    fun showCropOverlay(file: File) {
        closeCropOverlay()
        Thread {
            val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "打不开这张图", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val root = FrameLayout(this).apply {
                    setBackgroundColor(0xFF000000.toInt())
                }
                val cropView = CropDrawView(this, bitmap)
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setBackgroundColor(0xCC1E1E1E.toInt())
                }
                fun barButton(label: String, action: () -> Unit) {
                    val b = smallButton(label, action)
                    val lp = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                    ).apply {
                        marginStart = dp(4)
                        marginEnd = dp(4)
                    }
                    bar.addView(b, lp)
                }
                barButton("取消") { closeCropOverlay() }
                barButton("识别文字") {
                    val r = cropView.bitmapRect()
                    val target = if (r != null) {
                        ScreenshotHelper.cropBitmap(file, r.left, r.top, r.width(), r.height())
                    } else {
                        BitmapFactory.decodeFile(file.absolutePath)
                    }
                    if (target != null) {
                        showOcrResultBitmap(target)
                    } else {
                        Toast.makeText(this, "识别失败", Toast.LENGTH_SHORT).show()
                    }
                }
                barButton("确认复制") {
                    val r = cropView.bitmapRect()
                    if (r == null) {
                        Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                        return@barButton
                    }
                    Thread {
                        val cropped = ScreenshotHelper.cropBitmap(
                            file, r.left, r.top, r.width(), r.height()
                        )
                        mainHandler.post {
                            if (cropped == null) {
                                Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                            } else {
                                val out = ScreenshotHelper.saveBitmapFile(this, cropped)
                                cropped.recycle()
                                if (out != null) {
                                    ScreenshotHelper.copyImageToClipboard(this, out)
                                    showFloatingThumbnail(out)
                                }
                            }
                            closeCropOverlay()
                        }
                    }.start()
                }
                root.addView(cropView, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val barLp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.BOTTOM }
                root.addView(bar, barLp)
                val params = overlayParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
                try {
                    windowManager.addView(root, params)
                    cropOverlay = root
                    scheduleAutoRemove(root)
                } catch (_: Exception) {
                    bitmap.recycle()
                }
            }
        }.start()
    }

    private fun closeCropOverlay() {
        cropOverlay?.let { safeRemoveView(it) }
        cropOverlay = null
    }

    // ---------- 直接画框 overlay：在真屏上画框 ----------

    /** 全屏透明 overlay：手指坐标就是屏幕坐标，松手后回调框。 */
    private inner class DrawRectOverlayView(
        context: Context,
        private val onFinished: (RectF) -> Unit
    ) : View(context) {
        private var rect: RectF? = null
        private var startX = 0f
        private var startY = 0f
        private val dimPaint = Paint().apply { color = 0x8C000000.toInt() }
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
            isAntiAlias = true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = rect
            if (r == null) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
                return
            }
            val path = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), Path.Direction.CW)
                addRect(r, Path.Direction.CW)
            }
            canvas.drawPath(path, dimPaint)
            canvas.drawRect(r, borderPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x
                    startY = event.y
                    rect = RectF(event.x, event.y, event.x, event.y)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    rect = RectF(
                        min(startX, event.x), min(startY, event.y),
                        max(startX, event.x), max(startY, event.y)
                    )
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    rect?.let { onFinished(RectF(it)) }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    rect = null
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    fun showDrawRectOverlay() {
        closeDrawRectOverlay()
        val root = FrameLayout(this)
        val hint = TextView(this).apply {
            text = "拖出要截的框，松手就复制"
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC1E1E1E.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val drawView = DrawRectOverlayView(this) { rect ->
            if (rect.width() < 10 || rect.height() < 10) {
                Toast.makeText(this, "框太小了", Toast.LENGTH_SHORT).show()
                closeDrawRectOverlay()
                return@DrawRectOverlayView
            }
            // 藏 overlay，等 250ms 再截，否则截到的图里会有遮罩和框
            root.visibility = View.INVISIBLE
            mainHandler.postDelayed({
                Thread {
                    val file = ScreenshotHelper.takeScreenshot(this)
                    mainHandler.post {
                        if (file == null) {
                            Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                        } else {
                            val cropped = ScreenshotHelper.cropBitmap(
                                file,
                                rect.left.toInt(), rect.top.toInt(),
                                rect.width().toInt(), rect.height().toInt()
                            )
                            if (cropped == null) {
                                Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                            } else {
                                val out = ScreenshotHelper.saveBitmapFile(this, cropped)
                                cropped.recycle()
                                if (out != null) {
                                    ScreenshotHelper.copyImageToClipboard(this, out)
                                    showFloatingThumbnail(out)
                                }
                            }
                            file.delete()
                        }
                        closeDrawRectOverlay()
                    }
                }.start()
            }, 250)
        }
        val cancel = Button(this).apply {
            text = "取消"
            setTextColor(Color.WHITE)
            setBackgroundColor(0xFF2C2C2E.toInt())
            setOnClickListener { closeDrawRectOverlay() }
        }
        root.addView(drawView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val hintLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; topMargin = dp(64) }
        val cancelLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(48) }
        root.addView(hint, hintLp)
        root.addView(cancel, cancelLp)
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        try {
            windowManager.addView(root, params)
            drawRectOverlay = root
            scheduleAutoRemove(root)
        } catch (_: Exception) {
        }
    }

    private fun closeDrawRectOverlay() {
        drawRectOverlay?.let { safeRemoveView(it) }
        drawRectOverlay = null
    }

    // ---------- 剪贴板 overlay（Compose 面板，和 ClipboardActivity 同一套 UI） ----------

    /**
     * 在无障碍服务里挂 ComposeView 需要自己给它一个 LifecycleOwner，
     * 服务没有 Activity 的那些现成的；Recomposer 不用自己挂，
     * ComposeView 挂到窗口上时会自动建。
     */
    private class OverlayLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)
        // 关键：LifecycleOwner 在 lifecycle 2.8.x 里是 Kotlin 接口（LifecycleOwner.kt），
        // 抽象成员是 property `lifecycle`，不是 Java 方法 getLifecycle()。
        // 之前写的 override fun getLifecycle() 在真编译器（Gradle 解析 2.8.5）上报
        // "does not implement abstract member 'lifecycle'" + "'getLifecycle' overrides
        // nothing"，构建 #23 就是这么失败的。本地旧 jar（lifecycle-common 2.3.1，
        // Java 接口）上反过来是对的，所以本地检查会误判——以 Gradle 为准。
        // （javap 验证：2.8.5 的 LifecycleOwner.class 来自 LifecycleOwner.kt，
        //  含 Kotlin 元数据，成员是 val lifecycle。）
        override val lifecycle: Lifecycle
            get() = registry
        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        fun onCreate() {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        }

        fun onResume() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        fun onDestroy() {
            registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }

    fun showClipboardOverlay() {
        if (clipboardComposeView != null) return
        try {
            val composeView = ComposeView(this)
            val owner = OverlayLifecycleOwner()
            owner.onCreate()
            // Kotlin 里的正确写法是扩展函数（ViewTreeLifecycleOwner 在 Kotlin 侧
            // 不是类，是 @file:JvmName 的 facade，Java 式类名引用编不过）。
            composeView.setViewTreeLifecycleOwner(owner)
            composeView.setViewTreeSavedStateRegistryOwner(owner)
            // 不自己挂 Recomposer：ComposeView 挂到窗口上时，AbstractComposeView
            // 会走 WindowRecomposerPolicy，按上面挂的 LifecycleOwner 自动建一个
            // lifecycle-aware 的 recomposer；detach / ON_DESTROY 时它自己 cancel。
            composeView.setContent {
                ClipboardPanelContent(onClose = { closeClipboardOverlay() })
            }
            val params = overlayParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            windowManager.addView(composeView, params)
            clipboardComposeView = composeView
            clipboardLifecycleOwner = owner
            owner.onResume()
        } catch (e: Exception) {
            Toast.makeText(this, "打开剪贴板失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun closeClipboardOverlay() {
        clipboardComposeView?.let { safeRemoveView(it) }
        clipboardComposeView = null
        // 移除 view 会触发 detach，WindowRecomposerPolicy 建的 recomposer
        // 自己 cancel；onDestroy 再把 lifecycle 走到 DESTROYED，双保险。
        clipboardLifecycleOwner?.onDestroy()
        clipboardLifecycleOwner = null
    }

    // ---------- OCR / 扫码结果 overlay ----------

    private fun showOcrResult(file: File) {
        Thread {
            val bitmap = decodeScaled(file, 1600)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "打不开这张图", Toast.LENGTH_SHORT).show()
                    return@post
                }
                showOcrResultBitmap(bitmap)
            }
        }.start()
    }

    private fun showOcrResultBitmap(bitmap: Bitmap) {
        OcrHelper.recognizeAll(this, bitmap) { result ->
            closeOcrResult()
            val root = FrameLayout(this).apply {
                setBackgroundColor(0xB3000000.toInt())
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xFF1E1E1E.toInt())
                    cornerRadius = dp(24).toFloat()
                }
                background = bg
                setPadding(dp(16), dp(16), dp(16), dp(16))
            }
            val title = TextView(this).apply {
                text = "识别结果"
                textSize = 18f
                setTextColor(Color.WHITE)
                setPadding(0, 0, 0, dp(8))
            }
            card.addView(title)
            if (result.qrText != null) {
                val qrLabel = TextView(this).apply {
                    text = "二维码："
                    textSize = 14f
                    setTextColor(0xFF8E8E93.toInt())
                }
                val qrText = TextView(this).apply {
                    text = result.qrText
                    textSize = 16f
                    setTextColor(0xFF0A84FF.toInt())
                    setPadding(0, dp(2), 0, dp(8))
                }
                card.addView(qrLabel)
                card.addView(qrText)
                if (result.qrText.startsWith("http://") || result.qrText.startsWith("https://")) {
                    val openBtn = smallButton("打开链接") {
                        try {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(result.qrText))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) {
                        }
                    }
                    card.addView(openBtn)
                }
            }
            if (result.text != null) {
                val scroll = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                    )
                }
                val textView = TextView(this).apply {
                    text = result.text
                    textSize = 16f
                    setTextColor(Color.WHITE)
                }
                scroll.addView(textView)
                card.addView(scroll)
            }
            if (result.text == null && result.qrText == null) {
                val empty = TextView(this).apply {
                    text = "没认出文字，也没扫到二维码"
                    textSize = 15f
                    setTextColor(0xFF8E8E93.toInt())
                    setPadding(0, dp(8), 0, dp(8))
                }
                card.addView(empty)
            }
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            if (result.text != null) {
                val copyBtn = smallButton("复制文字") {
                    ScreenshotHelper.copyTextToClipboard(this, result.text)
                }
                buttons.addView(copyBtn)
            }
            val closeBtn = smallButton("关闭") { closeOcrResult() }
            val closeLp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            buttons.addView(closeBtn, closeLp)
            card.addView(buttons)
            val cardLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
                marginStart = dp(24)
                marginEnd = dp(24)
            }
            root.addView(card, cardLp)
            root.setOnClickListener { closeOcrResult() }
            card.setOnClickListener { /* 点卡片本身不关 */ }
            val params = overlayParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            try {
                windowManager.addView(root, params)
                ocrResultView = root
                scheduleAutoRemove(root)
            } catch (_: Exception) {
            }
        }
    }

    private fun closeOcrResult() {
        ocrResultView?.let { safeRemoveView(it) }
        ocrResultView = null
    }

    // ---------- 拖拽当粘贴 ----------

    /**
     * 拖拽当粘贴：调用方先把图放进剪贴板，这里只找当前获得焦点的可编辑输入框，
     * 找到就 ACTION_PASTE。微信全屏聊天输入框没实现拖放接收，所以不走拖放，
     * 走粘贴——能手动粘贴图片的输入框就能用，不支持图片粘贴的输入框也粘不了。
     */
    private fun performPaste() {
        val root = rootInActiveWindow
        val target = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableFocused(root)
        if (target == null) {
            Toast.makeText(this, "已复制，到输入框粘贴", Toast.LENGTH_SHORT).show()
            return
        }
        val ok = try {
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Exception) {
            false
        }
        Toast.makeText(
            this,
            if (ok) "已粘贴" else "已复制，到输入框粘贴",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun findEditableFocused(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val found = findEditableFocused(node.getChild(i))
            if (found != null) return found
        }
        return null
    }
}
