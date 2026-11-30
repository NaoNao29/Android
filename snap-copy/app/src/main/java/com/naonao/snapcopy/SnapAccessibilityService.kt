package com.naonao.snapcopy

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.gesture.Gesture
import android.gesture.GestureLibrary
import android.gesture.GestureOverlayView
import android.gesture.Prediction
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * 触发层：无障碍服务，不是 LSPosed 模块，所以开关立即生效，不用重启。
 * 边缘薄区（左右 24dp）+ 底部薄区（24dp 高）都是 TYPE_ACCESSIBILITY_OVERLAY，
 * 只占边缘一小条，不会吃掉中间 App 的点击和滑动。
 *
 * 触发约定：
 * - 边缘向内滑（>60dp）= 截屏（按设置的区域模式走）
 * - 边缘长按（默认 400ms）后松手 = 进入画手势模式，全屏画，松手识别
 * - 底部向上滑 = 打开剪贴板
 * - 画出的手势：Z = 截屏，C = 剪贴板，其他自定义手势在编辑器里管
 */
class SnapAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_OVERLAY_ON = "com.naonao.snapcopy.OVERLAY_ON"
        const val ACTION_OVERLAY_OFF = "com.naonao.snapcopy.OVERLAY_OFF"
        const val ACTION_PASTE_REQUEST = "com.naonao.snapcopy.PASTE_REQUEST"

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
    private val edgeViews = mutableListOf<View>()
    private var bottomView: View? = null
    private var gestureOverlay: View? = null
    private var modeSheet: View? = null
    private var gestureLibrary: GestureLibrary? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_OVERLAY_ON -> addOverlays()
                ACTION_OVERLAY_OFF -> removeOverlays()
                ACTION_PASTE_REQUEST -> performPaste()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val filter = IntentFilter().apply {
            addAction(ACTION_OVERLAY_ON)
            addAction(ACTION_OVERLAY_OFF)
            addAction(ACTION_PASTE_REQUEST)
        }
        registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        gestureLibrary = GestureStore.loadLibrary(this)
        GestureStore.ensureSeeded(this)
        if (SnapPrefs.isMasterEnabled(this)) addOverlays()
    }

    override fun onDestroy() {
        removeOverlays()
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

    // ---------- 悬浮层 ----------

    private fun addOverlays() {
        if (edgeViews.isNotEmpty() || bottomView != null) return
        if (!SnapPrefs.isMasterEnabled(this)) return
        val width = dp(SnapPrefs.edgeWidthDp(this))
        when (SnapPrefs.edgeSide(this)) {
            "left" -> addEdgeView(Gravity.START, width)
            "right" -> addEdgeView(Gravity.END, width)
            else -> {
                addEdgeView(Gravity.START, width)
                addEdgeView(Gravity.END, width)
            }
        }
        addBottomView()
    }

    private fun removeOverlays() {
        edgeViews.forEach { safeRemoveView(it) }
        edgeViews.clear()
        bottomView?.let { safeRemoveView(it) }
        bottomView = null
        closeGestureDrawMode()
        closeModeSheet()
    }

    private fun safeRemoveView(view: View) {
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
            PixelFormat.TRANSLUCENT
        ).apply { this.gravity = gravity }
    }

    private fun addEdgeView(gravity: Int, width: Int) {
        val view = View(this)
        view.setBackgroundColor(0x00000000)
        var downX = 0f
        var downY = 0f
        var longPressFired = false
        val longPressRunnable = Runnable {
            longPressFired = true
            enterGestureDrawMode()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    longPressFired = false
                    mainHandler.postDelayed(
                        longPressRunnable,
                        SnapPrefs.longPressMs(this).toLong()
                    )
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val inward = if (gravity == Gravity.START) dx else -dx
                    if (inward > dp(60) && !longPressFired) {
                        mainHandler.removeCallbacks(longPressRunnable)
                        handleScreenshotTrigger()
                        return@setOnTouchListener true
                    }
                    if (abs(event.rawX - downX) > dp(12) || abs(event.rawY - downY) > dp(12)) {
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> true
            }
        }
        val params = overlayParams(
            width,
            ViewGroup.LayoutParams.MATCH_PARENT,
            gravity or Gravity.CENTER_VERTICAL
        )
        windowManager.addView(view, params)
        edgeViews.add(view)
    }

    private fun addBottomView() {
        val view = View(this)
        view.setBackgroundColor(0x00000000)
        var downX = 0f
        var downY = 0f
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (downY - event.rawY > dp(60) && abs(event.rawX - downX) < dp(80)) {
                        openClipboard()
                        return@setOnTouchListener true
                    }
                    true
                }
                else -> true
            }
        }
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(24),
            Gravity.BOTTOM
        )
        windowManager.addView(view, params)
        bottomView = view
    }

    // ---------- 截屏触发 ----------

    private fun handleScreenshotTrigger() {
        when (SnapPrefs.regionMode(this)) {
            "full_crop" -> doFullCrop()
            "draw_rect" -> openDrawRect()
            else -> showModeSheet()
        }
    }

    /** 模式 A：先截全屏，再进裁剪页。 */
    private fun doFullCrop() {
        Thread {
            val file = ScreenshotHelper.takeScreenshot(this)
            mainHandler.post {
                if (file == null) {
                    Toast.makeText(this, "截屏失败，请检查 root 权限", Toast.LENGTH_SHORT).show()
                } else {
                    startActivity(
                        Intent(this, CropActivity::class.java)
                            .putExtra(CropActivity.EXTRA_SHOT_PATH, file.absolutePath)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }.start()
    }

    /** 模式 B：先在真屏上画框，再截那一块。 */
    private fun openDrawRect() {
        startActivity(
            Intent(this, DrawRectActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun openClipboard() {
        startActivity(
            Intent(this, ClipboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** 每次都问：底部弹出三个玻璃按钮，选完就走。 */
    private fun showModeSheet() {
        if (modeSheet != null) return
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable().apply {
                setColor(0xF2FFFFFF.toInt())
                cornerRadius = dp(28).toFloat()
            }
            background = bg
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val title = TextView(this).apply {
            text = "截屏方式"
            textSize = 17f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(title)
        fun addButton(label: String, action: () -> Unit) {
            val button = Button(this).apply {
                text = label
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
        addButton("全屏后裁剪") { doFullCrop() }
        addButton("直接画框只截框里") { openDrawRect() }
        addButton("取消") { }
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        )
        windowManager.addView(root, params)
        modeSheet = root
    }

    private fun closeModeSheet() {
        modeSheet?.let { safeRemoveView(it) }
        modeSheet = null
    }

    // ---------- 画手势模式 ----------

    private fun enterGestureDrawMode() {
        if (gestureOverlay != null) return
        val root = FrameLayout(this)
        val hint = TextView(this).apply {
            text = "在屏幕上画手势，松手识别（Z=截屏，C=剪贴板）"
            textSize = 15f
            setTextColor(0xFF1B3A2E.toInt())
            setBackgroundColor(0xCCFFFFFF.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val overlay = GestureOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setGestureStrokeWidth(8f)
            setGestureColor(0xFF2E7D32.toInt())
            setUncertainGestureColor(0xFF9E9E9E.toInt())
            setGestureVisible(true)
            addOnGesturePerformedListener { _, gesture ->
                val prediction = recognizeGesture(gesture)
                closeGestureDrawMode()
                if (prediction != null) handleRecognizedGesture(prediction.name)
            }
        }
        val close = Button(this).apply {
            text = "取消"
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
        root.addView(overlay)
        root.addView(hint, hintLp)
        root.addView(close, closeLp)
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        windowManager.addView(root, params)
        gestureOverlay = root
    }

    private fun closeGestureDrawMode() {
        gestureOverlay?.let { safeRemoveView(it) }
        gestureOverlay = null
    }

    /** 识别结果按分数从高到低排；低于阈值不触发，只记调试日志。 */
    private fun recognizeGesture(gesture: Gesture): Prediction? {
        val lib = gestureLibrary ?: GestureStore.loadLibrary(this).also { gestureLibrary = it }
        val predictions = try {
            lib.recognize(gesture)
        } catch (_: Exception) {
            emptyList()
        }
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
            "C" -> openClipboard()
            else -> Toast.makeText(this, "已识别手势：$name", Toast.LENGTH_SHORT).show()
        }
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
