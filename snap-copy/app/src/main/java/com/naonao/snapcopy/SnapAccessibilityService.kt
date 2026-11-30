package com.naonao.snapcopy

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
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
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.FrameLayout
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
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * v3.0 触发层：无障碍服务，不是 LSPosed 模块，所以开关立即生效，不用重启。
 *
 * v2 → v3 用户实测反馈后的改动（按优先级）：
 * 1. 画手势触发彻底删除：GestureDrawView / 手柄长按菜单 / 手势编辑器入口全删，
 *    GestureRecognizer.kt / GestureStore.kt / GestureEditorActivity.kt 三个文件已删。
 *    TabBar 从 4 个减到 3 个：截屏 / 剪贴板 / 光标。
 * 2. 边缘手柄换成悬浮球：56dp 液态玻璃圆球，TYPE_ACCESSIBILITY_OVERLAY，
 *    窗口就 56dp 大，球外面的触摸全部透传给底下 App。3 秒不动半藏到最近边缘、
 *    点一下弹回 100%；可自由拖动，松手停哪是哪，位置存 prefs。
 *    球上手势（单击/双击/长按/上滑/下滑/左滑/右滑）各绑一个动作，
 *    在 MainActivity 截屏 tab 的“悬浮球手势”里配，默认：单击=截全屏并复制、
 *    双击=直接画框截图、长按=打开剪贴板、上滑=打开 SnapCopy 设置、其余=无操作。
 * 3. 悬浮小图改紧凑：120x180dp + 下面一排 7 个 40dp 小格（复制/裁剪/钉住/
 *    分享/保存/识别/关闭），不横滑；点外面（ACTION_OUTSIDE）或 5 秒不动就消失。
 * 4. 剪贴板面板可拖可改大小：顶部 24dp 拖动条移动、4 个角 20dp 触点改大小，
 *    尺寸位置存 prefs，下次打开恢复；tab 改成 11sp / 24dp 高小药丸。
 * 5. OCR 分词：OcrHelper.segmentWords（简单规则切分，不是 NLP）把结果切成词片，
 *    点一个词就复制它（toast“已复制：xxx”），多选变蓝，底栏“复制已选 (n)”/
 *    “复制全部”。缩略图 OCR 和剪贴板卡片 OCR 都走同一个 showOcrResultBitmap。
 * 6. 区域截图统一成一个 overlay：画完框不立刻截，框可框内拖动移位、拖边改大小、
 *    框外重画，点“复制”才截+裁+复制；“重选”清框、“取消”退出。
 *    “直接画框”（真屏上画）和“全屏后裁剪”（截图上画）是同一个实现，
 *    区别只是有没有底图，DrawRectOverlayView 已删，不再有两套裁剪代码。
 * 7. 操作层动画（只改悬浮球/小图/面板/裁剪/OCR/钉住这 6 个 overlay，
 *    MainActivity 里面的设置页不动）：出现淡入+从 0.85 缩放到 1（180ms，
 *    OvershootInterpolator 弹簧感），消失反向；球闲置淡出 400ms；
 *    小图从底部弹簧滑入；面板改大小直接改 LayoutParams、不重建 view；
 *    球长按和确认复制给一下触觉反馈。
 *
 * 防残留：裁剪 / OCR overlay 退出/取消时立刻移除，另外各加一个 30 秒超时
 * 自动移除的保护；钉住的图是用户有意留下的，不设超时，点 ✕ 立刻移除。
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

    // v3.0：悬浮球（替代 v2 的边缘手柄）。窗口就 56dp 大，球外不挡触摸。
    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var ballHalfHidden = false
    private var ballIdleRunnable: Runnable? = null

    // Snapper 3 式悬浮层（关总开关也不影响已钉住的图）
    private var thumbnailView: View? = null
    private var thumbnailDismissRunnable: Runnable? = null
    private var thumbnailClosing = false
    private var pinView: View? = null
    private var pinImageView: ImageView? = null
    private var cropOverlay: View? = null
    private var clipboardWrapper: View? = null
    private var clipboardComposeView: ComposeView? = null
    private var clipboardLifecycleOwner: OverlayLifecycleOwner? = null
    private var clipboardClosing = false
    private var ocrResultView: View? = null
    // 30 秒超时自动移除的保护（裁剪 / OCR）
    private val autoRemoveRunnables = mutableMapOf<View, Runnable>()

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
                ACTION_SCREENSHOT_NOW -> doScreenshotAndCopy()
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
        if (SnapPrefs.isMasterEnabled(this)) addOverlays()
    }

    override fun onDestroy() {
        removeOverlays()
        closeThumbnail()
        closePin()
        closeCropOverlay()
        closeClipboardOverlay(animated = false)
        closeOcrResult()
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

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    // ---------- 30 秒超时自动移除保护 ----------

    /** 给一个 overlay 上 30 秒保险：到时间还没手动关就自动移除，绝不残留挡屏。 */
    private fun scheduleAutoRemove(view: View, delayMs: Long = 30_000L) {
        cancelAutoRemove(view)
        val r = Runnable {
            autoRemoveRunnables.remove(view)
            when (view) {
                cropOverlay -> closeCropOverlay()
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
        if (ballView != null) return
        if (!SnapPrefs.isMasterEnabled(this)) return
        addBall()
    }

    private fun removeOverlays() {
        removeBall()
        closeCropOverlay()
        closeClipboardOverlay(animated = false)
        closeOcrResult()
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

    // ---------- 操作层动画（v3.0 item 7：只动这 6 个 overlay） ----------

    /** 出现：淡入 + 0.85→1 缩放，180ms，Overshoot 弹簧感。 */
    private fun animateAppear(view: View, slideUpFromDp: Int = 0) {
        view.alpha = 0f
        view.scaleX = 0.85f
        view.scaleY = 0.85f
        if (slideUpFromDp != 0) view.translationY = dpF(slideUpFromDp.toFloat())
        view.animate()
            .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setDuration(180)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()
    }

    /** 消失：淡出 + 缩到 0.85，150ms，播完调 onEnd（一般是真正移除 view）。 */
    private fun animateDismiss(view: View, onEnd: () -> Unit) {
        view.animate()
            .alpha(0f).scaleX(0.85f).scaleY(0.85f)
            .setDuration(150)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction { onEnd() }
            .start()
    }

    // ---------- 悬浮球（v3.0 item 2，替代 v2 边缘手柄） ----------

    /** 液态玻璃圆球：深色半透明底 + 白色描边 + 顶部高光 + 相机图形。 */
    private inner class BallView(context: Context) : View(context) {
        private val fillPaint = Paint().apply {
            color = 0xCC1E1E1E.toInt()
            isAntiAlias = true
        }
        private val glossPaint = Paint().apply {
            color = 0x2EFFFFFF.toInt()
            isAntiAlias = true
        }
        private val strokePaint = Paint().apply {
            color = 0x80FFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
            isAntiAlias = true
        }
        private val glyphPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }
        private val lensPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
            isAntiAlias = true
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = min(width, height) / 2f - 2f
            canvas.drawCircle(cx, cy, r, fillPaint)
            // 顶部高光：一道淡淡的弧光，液态玻璃的感觉就靠它
            canvas.drawArc(
                RectF(cx - r * 0.7f, cy - r * 0.95f, cx + r * 0.7f, cy + r * 0.1f),
                200f, 140f, false, glossPaint
            )
            canvas.drawCircle(cx, cy, r, strokePaint)
            // 相机图形：机身圆角矩形 + 镜头圆圈 + 取景器小凸起
            val d = resources.displayMetrics.density
            val bw = 26f * d
            val bh = 18f * d
            val left = cx - bw / 2
            val top = cy - bh / 2 + 1f * d
            canvas.drawRoundRect(RectF(left, top, left + bw, top + bh), 4f * d, 4f * d, glyphPaint)
            canvas.drawCircle(cx, cy + 1f * d, 5.5f * d, lensPaint)
            canvas.drawLine(cx - 5f * d, top, cx - 3f * d, top - 3f * d, glyphPaint)
            canvas.drawLine(cx - 3f * d, top - 3f * d, cx + 3f * d, top - 3f * d, glyphPaint)
            canvas.drawLine(cx + 3f * d, top - 3f * d, cx + 5f * d, top, glyphPaint)
        }
    }

    private fun ballSizePx(): Int = dp(56)

    private fun screenWidthPx(): Int = resources.displayMetrics.widthPixels
    private fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

    /** 按 prefs 里的中心比例算出球左上角坐标（保证整颗球在屏内）。 */
    private fun ballHomeXY(): Pair<Int, Int> {
        val size = ballSizePx()
        val cx = SnapPrefs.ballXFrac(this) * screenWidthPx()
        val cy = SnapPrefs.ballYFrac(this) * screenHeightPx()
        val x = (cx - size / 2f).toInt().coerceIn(0, max(0, screenWidthPx() - size))
        val y = (cy - size / 2f).toInt().coerceIn(0, max(0, screenHeightPx() - size))
        return x to y
    }

    private fun addBall() {
        if (ballView != null) return
        val size = ballSizePx()
        val view = BallView(this)
        val (homeX, homeY) = ballHomeXY()
        val params = overlayParams(size, size, Gravity.TOP or Gravity.START).apply {
            x = homeX
            y = homeY
        }
        view.setOnTouchListener(BallTouchListener(view, params))
        try {
            windowManager.addView(view, params)
            ballView = view
            ballParams = params
            ballHalfHidden = false
            animateAppear(view)
            scheduleBallIdle()
        } catch (_: Exception) {
        }
    }

    private fun removeBall() {
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        ballIdleRunnable = null
        ballView?.let { safeRemoveView(it) }
        ballView = null
        ballParams = null
        ballHalfHidden = false
    }


    /** 3 秒无交互就闲置：400ms 淡到 40% + 滑到最近边缘藏一半（留一半可点）。 */
    private fun scheduleBallIdle() {
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { hideBallHalf() }
        ballIdleRunnable = r
        mainHandler.postDelayed(r, 3000)
    }

    private fun hideBallHalf() {
        val view = ballView ?: return
        val params = ballParams ?: return
        if (ballHalfHidden) return
        val size = ballSizePx()
        val centerX = params.x + size / 2f
        val targetX = if (centerX < screenWidthPx() / 2f) -size / 2 else screenWidthPx() - size / 2
        val startX = params.x
        val startAlpha = view.alpha
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            addUpdateListener {
                val t = it.animatedValue as Float
                params.x = (startX + (targetX - startX) * t).toInt()
                view.alpha = startAlpha + (0.4f - startAlpha) * t
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (_: Exception) {
                }
            }
        }
        anim.start()
        ballHalfHidden = true
    }

    /**
     * 球被手指碰到时立刻唤醒：半藏时直接回到屏内整颗 + 透明度回 100%，
     * 不播动画——因为拖动要从手指按下的位置开始跟手，动画会和拖动抢位置。
     */
    private fun wakeBallInstant() {
        val view = ballView ?: return
        val params = ballParams ?: return
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        ballIdleRunnable = null
        if (ballHalfHidden) {
            val (homeX, _) = ballHomeXY()
            params.x = homeX
            view.alpha = 1f
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
            }
            ballHalfHidden = false
        }
        scheduleBallIdle()
    }

    /**
     * 球上手势识别（v3.0 item 2，全部在球自己身上判，不靠系统手势库）：
     * - 点按：UP 在 200ms 内、移动 <10dp。单击要等 300ms 看有没有第二下，
     *   有就是双击（取消单击），没有才发单击——所以单击动作会晚 300ms 触发。
     * - 长按：400ms 不动就触发（震一下），松手不再发点按/滑动。
     * - 滑动：松手时位移 >60dp、总时长 <500ms、平均速度 >0.8dp/ms，
     *   按主导方向发上/下/左/右滑；滑动不发点按。
     * - 拖动：慢慢移（>10dp）就是拖球，手指走到哪球跟到哪，松手停哪是哪；
     *   慢拖后松手（时长 >500ms 或速度不够）不发滑动，只保存位置。
     *   拖和滑就靠“时长 + 平均速度”这一条线分开，不是凭感觉。
     */
    private inner class BallTouchListener(
        private val view: View,
        private val params: WindowManager.LayoutParams
    ) : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var downParamsX = 0
        private var downParamsY = 0
        private var downTime = 0L
        private var moved = false
        private var longPressFired = false
        private var lastTapUpTime = 0L
        private var pendingSingleTap: Runnable? = null
        private val density = resources.displayMetrics.density

        private val longPressRunnable = Runnable {
            if (moved || longPressFired) return@Runnable
            longPressFired = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            runBallAction(
                SnapPrefs.ballAction(
                    this@SnapAccessibilityService, SnapPrefs.BallGesture.LONG_PRESS
                )
            )
            scheduleBallIdle()
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    wakeBallInstant()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downParamsX = params.x
                    downParamsY = params.y
                    downTime = SystemClock.uptimeMillis()
                    moved = false
                    longPressFired = false
                    mainHandler.postDelayed(longPressRunnable, 400)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > 10f * density || abs(dy) > 10f * density)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                        pendingSingleTap = null
                    }
                    if (moved) {
                        params.x = (downParamsX + dx).toInt()
                            .coerceIn(-ballSizePx() / 2, screenWidthPx() - ballSizePx() / 2)
                        params.y = (downParamsY + dy).toInt()
                            .coerceIn(0, screenHeightPx() - ballSizePx())
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    val upTime = SystemClock.uptimeMillis()
                    val duration = upTime - downTime
                    val dxDp = (event.rawX - downRawX) / density
                    val dyDp = (event.rawY - downRawY) / density
                    val distDp = kotlin.math.hypot(dxDp, dyDp)
                    if (event.actionMasked == MotionEvent.ACTION_UP && !longPressFired) {
                        if (!moved && duration < 200) {
                            // 点按：看 300ms 内有没有第二下
                            if (upTime - lastTapUpTime < 300) {
                                pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                                pendingSingleTap = null
                                lastTapUpTime = 0L
                                runBallAction(
                                    SnapPrefs.ballAction(
                                        this@SnapAccessibilityService,
                                        SnapPrefs.BallGesture.DOUBLE_TAP
                                    )
                                )
                            } else {
                                lastTapUpTime = upTime
                                val r = Runnable {
                                    pendingSingleTap = null
                                    runBallAction(
                                        SnapPrefs.ballAction(
                                            this@SnapAccessibilityService,
                                            SnapPrefs.BallGesture.TAP
                                        )
                                    )
                                }
                                pendingSingleTap = r
                                mainHandler.postDelayed(r, 300)
                            }
                        } else if (moved && distDp > 60f && duration < 500 &&
                            duration > 0 && distDp / duration > 0.8f
                        ) {
                            // 快甩才是滑动：按主导方向发一个
                            val gesture = if (abs(dxDp) > abs(dyDp)) {
                                if (dxDp > 0) SnapPrefs.BallGesture.SWIPE_RIGHT
                                else SnapPrefs.BallGesture.SWIPE_LEFT
                            } else {
                                if (dyDp > 0) SnapPrefs.BallGesture.SWIPE_DOWN
                                else SnapPrefs.BallGesture.SWIPE_UP
                            }
                            runBallAction(
                                SnapPrefs.ballAction(this@SnapAccessibilityService, gesture)
                            )
                        }
                    }
                    // 松手停哪是哪：位置存 prefs（按球中心比例存，换横竖屏也不跑偏）
                    if (moved) {
                        val centerX = (params.x + ballSizePx() / 2f).coerceIn(0f, screenWidthPx().toFloat())
                        val centerY = (params.y + ballSizePx() / 2f).coerceIn(0f, screenHeightPx().toFloat())
                        SnapPrefs.setBallFrac(
                            this@SnapAccessibilityService,
                            centerX / screenWidthPx(),
                            centerY / screenHeightPx()
                        )
                    }
                    scheduleBallIdle()
                    return true
                }
                else -> return true
            }
        }
    }

    /** 执行球上手势绑定的动作。 */
    private fun runBallAction(action: SnapPrefs.BallAction) {
        when (action) {
            SnapPrefs.BallAction.FULL_COPY -> doScreenshotAndCopy()
            SnapPrefs.BallAction.DRAW_RECT -> showCropOverlay(null)
            SnapPrefs.BallAction.OPEN_CLIPBOARD -> showClipboardOverlay()
            SnapPrefs.BallAction.PIN_LAST -> {
                val path = SnapPrefs.lastShotPath(this)
                val file = if (path != null) File(path) else null
                if (file != null && file.exists()) {
                    pinImage(file)
                } else {
                    Toast.makeText(this, "还没有截图可钉住", Toast.LENGTH_SHORT).show()
                }
            }
            SnapPrefs.BallAction.OPEN_SETTINGS -> {
                try {
                    startActivity(
                        Intent(this, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Exception) {
                }
            }
            SnapPrefs.BallAction.NONE -> { /* 无操作 */ }
        }
    }

    // ---------- 截屏（全程不启动 Activity） ----------

    /** 默认路径：root 截完直接复制 + 出悬浮小图，当前 App 不被打断。 */
    private fun doScreenshotAndCopy() {
        Thread {
            val file = ScreenshotHelper.takeScreenshot(this)
            mainHandler.post {
                if (file == null) {
                    Toast.makeText(this, "截屏失败，请检查 root 权限", Toast.LENGTH_SHORT).show()
                } else {
                    ScreenshotHelper.copyImageToClipboard(this, file)
                    showFloatingThumbnail(file)
                }
            }
        }.start()
    }

    // ---------- Snapper 3 式悬浮小图（v3.0 item 3：紧凑重做） ----------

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
     * 悬浮小图：120x180dp 左下角，可拖动；下面一排 7 个 40dp 小格，
     * 每个是 28dp 线条图标 + 下面 10sp 文字（复制 / 裁剪 / 钉住 / 分享 /
     * 保存 / 识别 / 关闭），一排全摆下，不用横滑。
     * 点外面（ACTION_OUTSIDE）就关，5 秒不动也关，碰它一下就重新计时。
     * 点一下图片（不拖动）= 打开裁剪 overlay。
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
                thumbnailClosing = false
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
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(dp(120), dp(180))
                }
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, dp(2))
                }
                fun barCell(kind: String, label: String, action: () -> Unit) {
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        setPadding(dp(2), dp(2), dp(2), dp(2))
                        layoutParams = LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT)
                        isClickable = true
                        setOnClickListener {
                            resetThumbnailTimer()
                            action()
                        }
                    }
                    val icon = ActionGlyphView(this, kind).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                    }
                    val text = TextView(this).apply {
                        text = label
                        textSize = 10f
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                    }
                    cell.addView(icon)
                    cell.addView(text)
                    bar.addView(cell)
                }
                barCell("copy", "复制") {
                    ScreenshotHelper.copyImageToClipboard(this, file)
                    closeThumbnailAnimated()
                }
                barCell("crop", "裁剪") { showCropOverlay(file) }
                barCell("pin", "钉住") { pinImage(file) }
                barCell("share", "分享") { ScreenshotHelper.shareImage(this, file) }
                barCell("save", "保存") { ScreenshotHelper.saveToGallery(this, file) }
                barCell("ocr", "识别") { showOcrResult(file) }
                barCell("close", "关闭") { closeThumbnailAnimated() }
                container.addView(image)
                container.addView(bar)

                // 点外面就关：窗口本身只有小图大，FLAG_WATCH_OUTSIDE_TOUCH
                // 会把窗口外的点按以 ACTION_OUTSIDE 送进来。
                container.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        closeThumbnailAnimated()
                        true
                    } else {
                        false
                    }
                }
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
                    flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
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
                    // 从底部弹簧滑入
                    animateAppear(container, slideUpFromDp = 80)
                    resetThumbnailTimer()
                } catch (_: Exception) {
                    bitmap.recycle()
                }
            }
        }.start()
    }

    private fun resetThumbnailTimer() {
        thumbnailDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { closeThumbnailAnimated() }
        thumbnailDismissRunnable = r
        mainHandler.postDelayed(r, 5000)
    }

    /** 带淡出+缩小动画的关闭（播完才真正移除）。 */
    private fun closeThumbnailAnimated() {
        val view = thumbnailView ?: return
        if (thumbnailClosing) return
        thumbnailClosing = true
        thumbnailDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        thumbnailDismissRunnable = null
        animateDismiss(view) {
            thumbnailClosing = false
            if (thumbnailView == view) {
                safeRemoveView(view)
                thumbnailView = null
            }
        }
    }

    private fun closeThumbnail() {
        thumbnailDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        thumbnailDismissRunnable = null
        thumbnailClosing = false
        thumbnailView?.let { safeRemoveView(it) }
        thumbnailView = null
    }

    /** 7 个小格的线条图标：全部 Canvas 手绘，不依赖系统图标有没有。 */
    private class ActionGlyphView(context: Context, private val kind: String) : View(context) {
        private val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val cx = width / 2f
            val cy = height / 2f
            val u = 3.2f * d // 单位长度
            when (kind) {
                "copy" -> {
                    // 两张叠着的纸：后面一张偏右上，前面一张偏左下
                    canvas.drawRoundRect(
                        RectF(cx - u * 0.6f, cy - u * 1.6f, cx + u * 1.6f, cy + u * 0.6f),
                        2f * d, 2f * d, paint
                    )
                    canvas.drawRoundRect(
                        RectF(cx - u * 1.6f, cy - u * 0.6f, cx + u * 0.6f, cy + u * 1.6f),
                        2f * d, 2f * d, paint
                    )
                }
                "crop" -> {
                    // 四个角的裁剪框
                    val l = cx - u * 1.5f
                    val r = cx + u * 1.5f
                    val t = cy - u * 1.5f
                    val b = cy + u * 1.5f
                    val a = u
                    canvas.drawLines(
                        floatArrayOf(
                            l, t + a, l, t, l, t, l + a, t,
                            r - a, t, r, t, r, t, r, t + a,
                            l, b - a, l, b, l, b, l + a, b,
                            r - a, b, r, b, r, b, r, b - a
                        ), paint
                    )
                }
                "pin" -> {
                    // 五角星 = 钉住/收藏
                    val path = Path()
                    val outer = u * 1.7f
                    val inner = u * 0.75f
                    for (i in 0 until 10) {
                        val rad = if (i % 2 == 0) outer else inner
                        val ang = -Math.PI / 2 + i * Math.PI / 5
                        val px = cx + rad * cos(ang).toFloat()
                        val py = cy + rad * sin(ang).toFloat()
                        if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    canvas.drawPath(path, paint)
                }
                "share" -> {
                    // 三个点 + 连线
                    val r = u * 0.55f
                    val p1 = PointF(cx + u * 1.2f, cy - u * 1.1f)
                    val p2 = PointF(cx - u * 1.2f, cy)
                    val p3 = PointF(cx + u * 1.2f, cy + u * 1.1f)
                    canvas.drawLine(p1.x, p1.y, p2.x, p2.y, paint)
                    canvas.drawLine(p2.x, p2.y, p3.x, p3.y, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(p1.x, p1.y, r, paint)
                    canvas.drawCircle(p2.x, p2.y, r, paint)
                    canvas.drawCircle(p3.x, p3.y, r, paint)
                }
                "save" -> {
                    // 软盘：方块 + 顶部缺口 + 底部小窗
                    canvas.drawRoundRect(
                        RectF(cx - u * 1.4f, cy - u * 1.5f, cx + u * 1.4f, cy + u * 1.5f),
                        2f * d, 2f * d, paint
                    )
                    canvas.drawRect(
                        RectF(cx - u * 0.7f, cy - u * 1.5f, cx + u * 0.7f, cy - u * 0.4f), paint
                    )
                    canvas.drawRect(
                        RectF(cx - u * 0.8f, cy + u * 0.4f, cx + u * 0.8f, cy + u * 1.5f), paint
                    )
                }
                "ocr" -> {
                    // 放大镜
                    canvas.drawCircle(cx - u * 0.3f, cy - u * 0.3f, u * 1.1f, paint)
                    canvas.drawLine(
                        cx + u * 0.5f, cy + u * 0.5f, cx + u * 1.5f, cy + u * 1.5f, paint
                    )
                }
                "close" -> {
                    canvas.drawLine(cx - u, cy - u, cx + u, cy + u, paint)
                    canvas.drawLine(cx - u, cy + u, cx + u, cy - u, paint)
                }
            }
        }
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
                    animateAppear(container)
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

    // ---------- 统一裁剪 overlay（v3.0 item 6：一套代码，两种底图） ----------

    /**
     * 画框的 View：bitmap == null 就是“直接画框”（真屏上画，底下是活的屏幕，
     * 只画一层带洞的遮罩）；bitmap != null 就是“全屏后裁剪”（截图铺底，
     * 框外变暗）。两种模式框的操作一模一样：
     * 框里拖 = 移动，拖边/角 = 改大小，框外拖 = 重新画框。
     * 画完框什么都不做，等用户点底栏的“复制”才真正截+裁+复制。
     */
    private inner class UnifiedCropView(
        context: Context,
        private val bitmap: Bitmap?
    ) : View(context) {
        private var imgRect = RectF()
        private var rect: RectF? = null
        private var dragMode = 0 // 0 新建 1 移动 2 改大小
        private var startX = 0f
        private var startY = 0f
        private var startRect = RectF()
        private var resizeEdge = 0
        private val dimPaint = Paint().apply { color = 0x8C000000.toInt() }
        private val borderPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * resources.displayMetrics.density
            isAntiAlias = true
        }
        private val handlePaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val bmp = bitmap
            imgRect = if (bmp == null) {
                // 真屏模式：整屏都是“图”
                RectF(0f, 0f, w.toFloat(), h.toFloat())
            } else {
                val scale = min(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                val dw = bmp.width * scale
                val dh = bmp.height * scale
                RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap
            if (bmp != null) canvas.drawBitmap(bmp, null, imgRect, null)
            val r = rect
            if (r == null) {
                // 还没框：整屏一层薄遮罩，提示这是在选区
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)
                return
            }
            // 框外变暗：EVEN_ODD 的洞，只留框里透亮
            val path = Path().apply {
                fillType = Path.FillType.EVEN_ODD
                addRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), Path.Direction.CW)
                addRect(r, Path.Direction.CW)
            }
            canvas.drawPath(path, dimPaint)
            canvas.drawRect(r, borderPaint)
            // 四个角的小白方块，提示这里能拖着改大小
            val h = 10f * resources.displayMetrics.density
            val corners = arrayOf(
                PointF(r.left, r.top), PointF(r.right, r.top),
                PointF(r.left, r.bottom), PointF(r.right, r.bottom)
            )
            for (c in corners) {
                canvas.drawRect(c.x - h / 2, c.y - h / 2, c.x + h / 2, c.y + h / 2, handlePaint)
            }
        }

        /** 清框（“重选”用）。 */
        fun clearRect() {
            rect = null
            invalidate()
        }

        /** 当前框（view 坐标）。真屏模式下这就是屏幕坐标，截图模式下要再换算。 */
        fun viewRect(): RectF? = rect?.let { RectF(it) }

        /** 框在原图里的像素区域（截图模式）；真屏模式返回 null，调用方直接用屏幕坐标裁。 */
        fun bitmapRect(): Rect? {
            val bmp = bitmap ?: return null
            val r = rect ?: return null
            if (imgRect.width() <= 0f) return null
            val scale = bmp.width / imgRect.width()
            val left = ((r.left - imgRect.left) * scale).toInt()
            val top = ((r.top - imgRect.top) * scale).toInt()
            val w = (r.width() * scale).toInt()
            val h = (r.height() * scale).toInt()
            return Rect(left, top, left + w, top + h)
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

    /**
     * 统一裁剪入口。file == null：直接在真屏上画框（确认时再截屏）；
     * file != null：截图铺底裁剪。点“复制”才截+裁+复制，之前只改框。
     */
    fun showCropOverlay(file: File?) {
        closeCropOverlay()
        val liveMode = file == null
        Thread {
            val bitmap = if (liveMode) null else BitmapFactory.decodeFile(file!!.absolutePath)
            mainHandler.post {
                if (!liveMode && bitmap == null) {
                    Toast.makeText(this, "打不开这张图", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val root = FrameLayout(this).apply {
                    // 真屏模式要透出活的屏幕：根布局透明，只靠 CropView 的薄遮罩；
                    // 截图模式底下是图，根布局黑底无所谓。
                    setBackgroundColor(if (liveMode) Color.TRANSPARENT else 0xFF000000.toInt())
                }
                val cropView = UnifiedCropView(this, bitmap)
                val hint = TextView(this).apply {
                    text = if (liveMode) "拖出要截的框：框里拖动移位，拖边改大小，框外重画，点“复制”确认"
                    else "拖框裁剪：框里拖动移位，拖边改大小，框外重画，点“复制”确认"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(0xCC1E1E1E.toInt())
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }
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
                barButton("重选") { cropView.clearRect() }
                if (!liveMode) {
                    barButton("识别文字") {
                        val r = cropView.bitmapRect()
                        val target = if (r != null) {
                            ScreenshotHelper.cropBitmap(file!!, r.left, r.top, r.width(), r.height())
                        } else {
                            BitmapFactory.decodeFile(file!!.absolutePath)
                        }
                        if (target != null) {
                            showOcrResultBitmap(target)
                        } else {
                            Toast.makeText(this, "识别失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                barButton("复制") {
                    val r = cropView.viewRect()
                    if (r == null || r.width() < 10 || r.height() < 10) {
                        Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                        return@barButton
                    }
                    // 确认复制给一下触觉反馈
                    bar.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    if (liveMode) {
                        // 藏 overlay，等 250ms 再截，否则截到的图里会有遮罩和框
                        root.visibility = View.INVISIBLE
                        mainHandler.postDelayed({
                            Thread {
                                val shot = ScreenshotHelper.takeScreenshot(this)
                                mainHandler.post {
                                    if (shot == null) {
                                        Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                                    } else {
                                        val cropped = ScreenshotHelper.cropBitmap(
                                            shot,
                                            r.left.toInt(), r.top.toInt(),
                                            r.width().toInt(), r.height().toInt()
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
                                        shot.delete()
                                    }
                                    closeCropOverlay()
                                }
                            }.start()
                        }, 250)
                    } else {
                        val br = cropView.bitmapRect()
                        if (br == null) {
                            Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                            return@barButton
                        }
                        Thread {
                            val cropped = ScreenshotHelper.cropBitmap(
                                file!!, br.left, br.top, br.width(), br.height()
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
                }
                root.addView(cropView, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val hintLp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; topMargin = dp(48) }
                root.addView(hint, hintLp)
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
                    // 全屏 overlay 只淡入，不缩放（整屏缩放会很难看）
                    root.alpha = 0f
                    root.animate().alpha(1f).setDuration(180).start()
                    scheduleAutoRemove(root)
                } catch (_: Exception) {
                    bitmap?.recycle()
                }
            }
        }.start()
    }

    private fun closeCropOverlay() {
        cropOverlay?.let { safeRemoveView(it) }
        cropOverlay = null
    }

    // ---------- 剪贴板 overlay（v3.0 item 4：可拖可改大小，仍是 service overlay） ----------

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

    /**
     * 剪贴板面板：Compose 内容不变（还是 ClipboardPanelContent 那套深色磨砂
     * 双列卡片），外面包一层 FrameLayout 当“窗口框”——
     * 顶部 24dp 拖动条（带一颗小横条手柄）拖着移动整块面板；
     * 4 个角各一个 20dp 触点（中间 8dp 小圆点），拖着改宽高，
     * 左/上两个角还会跟着改 x/y；改大小直接改 LayoutParams，不重建 view，
     * 手指走到哪尺寸跟到哪，不卡。最小 280x360dp，最大 90% 屏幕。
     * 尺寸位置存 prefs，下次打开恢复；默认 85% 宽 x 70% 高、居中。
     * 注意：面板还是 TYPE_ACCESSIBILITY_OVERLAY 的 service overlay，
     * 不是 Activity，不切任务。
     */
    fun showClipboardOverlay() {
        if (clipboardWrapper != null) return
        try {
            val screenW = screenWidthPx()
            val screenH = screenHeightPx()
            val minW = dp(280)
            val minH = dp(360)
            val maxW = (screenW * 0.9f).toInt()
            val maxH = (screenH * 0.9f).toInt()
            val defW = (screenW * 0.85f).toInt()
            val defH = (screenH * 0.7f).toInt()
            var width = SnapPrefs.panelWidth(this).takeIf { it > 0 } ?: defW
            var height = SnapPrefs.panelHeight(this).takeIf { it > 0 } ?: defH
            width = width.coerceIn(minW, maxW)
            height = height.coerceIn(minH, maxH)
            var x = SnapPrefs.panelX(this).takeIf { it >= 0 } ?: (screenW - width) / 2
            var y = SnapPrefs.panelY(this).takeIf { it >= 0 } ?: (screenH - height) / 2
            x = x.coerceIn(0, max(0, screenW - width))
            y = y.coerceIn(0, max(0, screenH - height))

            val wrapper = FrameLayout(this)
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
                ClipboardPanelContent(onClose = { closeClipboardOverlay(animated = true) })
            }
            // Compose 内容从拖动条下面开始，免得拖动条盖住面板自己的标题/搜索/关闭
            val contentLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { topMargin = dp(24) }
            wrapper.addView(composeView, contentLp)

            val params = overlayParams(width, height, Gravity.TOP or Gravity.START).apply {
                this.x = x
                this.y = y
            }
            // 松手时把尺寸位置存 prefs
            fun persistRect() {
                SnapPrefs.setPanelRect(this, params.x, params.y, params.width, params.height)
            }
            // 顶部拖动条：拖着移动整块面板
            val dragBar = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
                ).apply { gravity = Gravity.TOP }
            }
            val grip = View(this).apply {
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0x99FFFFFF.toInt())
                    cornerRadius = dp(2).toFloat()
                }
                background = bg
                layoutParams = FrameLayout.LayoutParams(dp(40), dp(4)).apply {
                    gravity = Gravity.CENTER
                }
            }
            dragBar.addView(grip)
            var barDownX = 0f
            var barDownY = 0f
            var barStartX = 0
            var barStartY = 0
            dragBar.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        barDownX = event.rawX
                        barDownY = event.rawY
                        barStartX = params.x
                        barStartY = params.y
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = (barStartX + (event.rawX - barDownX)).toInt()
                            .coerceIn(0, max(0, screenW - params.width))
                        params.y = (barStartY + (event.rawY - barDownY)).toInt()
                            .coerceIn(0, max(0, screenH - params.height))
                        try {
                            windowManager.updateViewLayout(wrapper, params)
                        } catch (_: Exception) {
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        persistRect()
                        true
                    }
                    else -> true
                }
            }
            wrapper.addView(dragBar)

            // 4 个角的改大小触点：20dp 触摸区，中间 8dp 小圆点
            fun addCornerHandle(gravity: Int, adjustLeft: Boolean, adjustTop: Boolean) {
                val handle = FrameLayout(this).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).apply {
                        this.gravity = gravity
                    }
                }
                val dot = View(this).apply {
                    val bg = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xCCFFFFFF.toInt())
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                    }
                    background = bg
                    layoutParams = FrameLayout.LayoutParams(dp(8), dp(8)).apply {
                        this.gravity = Gravity.CENTER
                    }
                }
                handle.addView(dot)
                var downX = 0f
                var downY = 0f
                var startW = 0
                var startH = 0
                var startX = 0
                var startY = 0
                handle.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            startW = params.width
                            startH = params.height
                            startX = params.x
                            startY = params.y
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            var newW = if (adjustLeft) startW - dx else startW + dx
                            var newH = if (adjustTop) startH - dy else startH + dy
                            newW = newW.coerceIn(minW, maxW)
                            newH = newH.coerceIn(minH, maxH)
                            if (adjustLeft) params.x = (startX + (startW - newW))
                                .coerceIn(0, max(0, screenW - newW))
                            if (adjustTop) params.y = (startY + (startH - newH))
                                .coerceIn(0, max(0, screenH - newH))
                            params.width = newW
                            params.height = newH
                            try {
                                windowManager.updateViewLayout(wrapper, params)
                            } catch (_: Exception) {
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            persistRect()
                            true
                        }
                        else -> true
                    }
                }
                wrapper.addView(handle)
            }
            addCornerHandle(Gravity.TOP or Gravity.START, adjustLeft = true, adjustTop = true)
            addCornerHandle(Gravity.TOP or Gravity.END, adjustLeft = false, adjustTop = true)
            addCornerHandle(Gravity.BOTTOM or Gravity.START, adjustLeft = true, adjustTop = false)
            addCornerHandle(Gravity.BOTTOM or Gravity.END, adjustLeft = false, adjustTop = false)

            windowManager.addView(wrapper, params)
            clipboardWrapper = wrapper
            clipboardComposeView = composeView
            clipboardLifecycleOwner = owner
            owner.onResume()
            animateAppear(wrapper)
        } catch (e: Exception) {
            Toast.makeText(this, "打开剪贴板失败：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun closeClipboardOverlay(animated: Boolean) {
        val wrapper = clipboardWrapper ?: return
        if (clipboardClosing) return
        if (!animated) {
            clipboardClosing = false
            safeRemoveView(wrapper)
            clipboardWrapper = null
            clipboardComposeView = null
            // 移除 view 会触发 detach，WindowRecomposerPolicy 建的 recomposer
            // 自己 cancel；onDestroy 再把 lifecycle 走到 DESTROYED，双保险。
            clipboardLifecycleOwner?.onDestroy()
            clipboardLifecycleOwner = null
            return
        }
        clipboardClosing = true
        animateDismiss(wrapper) {
            clipboardClosing = false
            if (clipboardWrapper == wrapper) {
                safeRemoveView(wrapper)
                clipboardWrapper = null
                clipboardComposeView = null
                clipboardLifecycleOwner?.onDestroy()
                clipboardLifecycleOwner = null
            }
        }
    }

    // ---------- OCR / 扫码结果 overlay（v3.0 item 5：分词 chips） ----------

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

    /** 一行放不下就自动换行的流式布局（词片 chips 用，不引 Flexbox 库）。 */
    private class FlowLayout(context: Context) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxWidth = MeasureSpec.getSize(widthMeasureSpec) -
                paddingLeft - paddingRight
            var lineWidth = 0
            var lineHeight = 0
            var totalHeight = paddingTop + paddingBottom
            var maxLineWidth = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                measureChild(child, widthMeasureSpec, heightMeasureSpec)
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (lineWidth + cw > maxWidth && lineWidth > 0) {
                    totalHeight += lineHeight + dp(8)
                    maxLineWidth = max(maxLineWidth, lineWidth)
                    lineWidth = cw + dp(8)
                    lineHeight = ch
                } else {
                    lineWidth += cw + dp(8)
                    lineHeight = max(lineHeight, ch)
                }
            }
            totalHeight += lineHeight
            maxLineWidth = max(maxLineWidth, lineWidth)
            setMeasuredDimension(
                resolveSize(maxLineWidth + paddingLeft + paddingRight, widthMeasureSpec),
                resolveSize(totalHeight, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxWidth = width - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var lineHeight = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x + cw > paddingLeft + maxWidth && x > paddingLeft) {
                    x = paddingLeft
                    y += lineHeight + dp(8)
                    lineHeight = 0
                }
                child.layout(x, y, x + cw, y + ch)
                x += cw + dp(8)
                lineHeight = max(lineHeight, ch)
            }
        }

        private fun dp(value: Int): Int =
            (value * resources.displayMetrics.density).toInt()
    }

    /** 把文字放进系统剪贴板但不弹“已复制” toast（调用方自己弹“已复制：xxx”）。 */
    private fun copyTextSilent(text: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("SnapCopy", text))
        } catch (_: Exception) {
        }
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
            // v3.0 item 5：词片。点一个词 = 立刻复制它（toast“已复制：xxx”），
            // 同时把它选上（变蓝）；多点几个就多选，底栏“复制已选 (n)”一次全拷。
            val words = result.text?.let { OcrHelper.segmentWords(it) } ?: emptyList()
            val selected = mutableSetOf<Int>()
            var copySelectedBtn: Button? = null
            fun refreshCopySelectedLabel() {
                copySelectedBtn?.text = "复制已选 (${selected.size})"
                copySelectedBtn?.isEnabled = selected.isNotEmpty()
            }
            fun chipBackground(isSelected: Boolean): android.graphics.drawable.GradientDrawable {
                return android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (isSelected) 0xFF0A84FF.toInt() else 0xFF3A3A3C.toInt())
                    cornerRadius = dp(16).toFloat()
                }
            }
            if (words.isNotEmpty()) {
                val scroll = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                    )
                }
                val flow = FlowLayout(this)
                words.forEachIndexed { index, word ->
                    val chip = TextView(this).apply {
                        text = word
                        textSize = 15f
                        setTextColor(Color.WHITE)
                        background = chipBackground(false)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        setOnClickListener {
                            copyTextSilent(word)
                            Toast.makeText(
                                this@SnapAccessibilityService,
                                "已复制：$word",
                                Toast.LENGTH_SHORT
                            ).show()
                            if (selected.contains(index)) selected.remove(index)
                            else selected.add(index)
                            background = chipBackground(selected.contains(index))
                            refreshCopySelectedLabel()
                        }
                    }
                    flow.addView(chip)
                }
                scroll.addView(flow)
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
                val copySelected = smallButton("复制已选 (0)") {
                    val text = selected.sorted().joinToString("") { words[it] }
                    if (text.isNotEmpty()) {
                        ScreenshotHelper.copyTextToClipboard(this, text)
                    }
                }.apply { isEnabled = false }
                copySelectedBtn = copySelected
                buttons.addView(copySelected)
                val copyAllBtn = smallButton("复制全部") {
                    ScreenshotHelper.copyTextToClipboard(this, result.text)
                }
                val allLp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                buttons.addView(copyAllBtn, allLp)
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
                animateAppear(root)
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
