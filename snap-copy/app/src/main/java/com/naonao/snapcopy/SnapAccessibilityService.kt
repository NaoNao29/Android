package com.naonao.snapcopy

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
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
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
 * 2. 边缘手柄换成悬浮球：48dp 液态玻璃圆球，TYPE_ACCESSIBILITY_OVERLAY，
 *    窗口就 48dp 大，球外面的触摸全部透传给底下 App。3 秒不动贴边缩小、
 *    点一下弹回（v5.0：v3/v4 的“藏一半”废弃，见 overlayParams 注释）。
 *    点一下弹回 100%；可自由拖动，松手停哪是哪，位置存 prefs。
 *    球上手势（单击/双击/长按/上滑/下滑/左滑/右滑）各绑一个动作，
 *    在 MainActivity 截屏 tab 的“悬浮球手势”里配，默认：单击=截全屏并复制、
 *    双击=直接画框截图、长按=打开剪贴板、上滑=打开 SnapCopy 设置、其余=无操作。
 * 3. 悬浮小图改紧凑：120x180dp + 下面一排 3 个小格（钉住/保存/复制），
 *    不横滑；点外面（ACTION_OUTSIDE）才消失。
 *    v9.0：改回窄版——v8 的 320dp 宽窗 + 7 格已撤掉，分享格换成复制格
 *    再和保存格换位置，最终 3 格：钉住 / 保存 / 复制。
 *    v7.0：5 秒自动消失已移除（用户说容易误杀），小图只在用户主动
 *    操作时关闭。
 * 4. 剪贴板面板可拖可改大小：顶部 24dp 拖动条移动、4 个角 20dp 触点改大小，
 *    尺寸位置存 prefs，下次打开恢复；tab 改成 11sp / 24dp 高小药丸。
 * 5. OCR 分词：OcrHelper.segmentWords（简单规则切分，不是 NLP）把结果切成词片，
 *    点词只切换选中（变蓝），滑动连选，底栏“复制已选 (n)”/
 *    “复制全部”才复制。v4.0 底栏还多了“全选”（全选所有词片）。
 *    v7.0：“粘贴”已删，换成“分享”（选中词或全文发系统分享面板，
 *    不写剪贴板历史）。缩略图 OCR 和剪贴板卡片 OCR 都走同一个
 *    showOcrResultBitmap。
 * 6. 区域截图统一成一个 overlay：画完框不立刻截，框可框内拖动移位、拖边改大小、
 *    框外重画，点“复制”才截+裁+复制；“编辑”在框里的图上加文字/马赛克/
 *    涂鸦/箭头/形状、“取消”退出。底栏跟着框走（框下 12dp，没地方就框上），
 *    可上下拖。框拖到屏边 12dp 内会吸附（松手 24dp 内也吸），吸住时轻震一下。
 *    “直接画框”（真屏上画）和“全屏后裁剪”（截图上画）是同一个实现，
 *    区别只是有没有底图，DrawRectOverlayView 已删，不再有两套裁剪代码。
 * 7. 操作层动画（只改悬浮球/小图/面板/裁剪/OCR/钉住这 6 个 overlay，
 *    MainActivity 里面的设置页不动）：出现淡入+从 0.85 缩放到 1（180ms，
 *    OvershootInterpolator 弹簧感），消失反向；球闲置淡出 400ms；
 *    小图从底部弹簧滑入；面板改大小直接改 LayoutParams、不重建 view；
 *    球长按和确认复制给一下触觉反馈。
 *
 * 防残留：裁剪 / OCR overlay 退出/取消时立刻移除；钉住的图是用户有意
 * 留下的，不设超时，点 ✕ 立刻移除。
 * v7.0：全部定时自动关闭都已移除（用户说容易误杀）——悬浮小图的
 * 5 秒自动消失、裁剪/OCR 的 30 秒超时保护都没了，悬浮层只在用户
 * 主动操作时关闭（✕ / 关闭按钮 / 点外面 / 返回）。悬浮球闲置
 * 贴边缩小不是关闭，不受影响。
 */
class SnapAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_OVERLAY_ON = "com.naonao.snapcopy.OVERLAY_ON"
        const val ACTION_OVERLAY_OFF = "com.naonao.snapcopy.OVERLAY_OFF"
        const val ACTION_PASTE_REQUEST = "com.naonao.snapcopy.PASTE_REQUEST"
        const val ACTION_SHOW_THUMBNAIL = "com.naonao.snapcopy.SHOW_THUMBNAIL"
        const val ACTION_PIN_IMAGE = "com.naonao.snapcopy.PIN_IMAGE"
        const val ACTION_PIN_TEXT = "com.naonao.snapcopy.PIN_TEXT"
        const val ACTION_UNPIN_IMAGE = "com.naonao.snapcopy.UNPIN_IMAGE"
        const val ACTION_SHOW_CLIPBOARD = "com.naonao.snapcopy.SHOW_CLIPBOARD"
        const val ACTION_OCR = "com.naonao.snapcopy.OCR"
        const val ACTION_SCREENSHOT_NOW = "com.naonao.snapcopy.SCREENSHOT_NOW"
        const val ACTION_CLIPBOARD_CHANGED = "com.naonao.snapcopy.CLIPBOARD_CHANGED"
        const val ACTION_SELECT_ALL_REQUEST = "com.naonao.snapcopy.SELECT_ALL_REQUEST"
        const val ACTION_COPY_REQUEST = "com.naonao.snapcopy.COPY_REQUEST"
        const val EXTRA_PATH = "path"
        const val EXTRA_TEXT = "text"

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

        /** v5.0：App 里（剪贴板 tab 的测试按钮）让服务对当前输入框全选。 */
        fun requestSelectAll(context: Context) {
            context.sendBroadcast(
                Intent(ACTION_SELECT_ALL_REQUEST).setPackage(context.packageName)
            )
        }

        /** v5.0：App 里让服务复制当前输入框的选中内容。 */
        fun requestCopy(context: Context) {
            context.sendBroadcast(
                Intent(ACTION_COPY_REQUEST).setPackage(context.packageName)
            )
        }
    }

    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // v3.0：悬浮球（替代 v2 的边缘手柄）。窗口就 48dp 大，球外不挡触摸。
    private var ballView: View? = null
    private var ballParams: WindowManager.LayoutParams? = null
    // v5.0：闲置贴边缩小状态（替代 v4 的半藏）。true = 当前是贴边+缩小+变淡。
    private var ballIdleShrunk = false
    private var ballIdleRunnable: Runnable? = null
    // v4.0：球的半藏/唤醒动画句柄（新动画开始前先取消旧的，免得两个抢位置）。
    // v5.0：半藏已改成贴边缩小，句柄仍复用（闲置动画 / 唤醒动画）。
    private var ballHideAnimator: ValueAnimator? = null
    private var ballWakeAnimator: ValueAnimator? = null

    // Snapper 3 式悬浮层（关总开关也不影响已钉住的图）
    private var thumbnailView: View? = null
    // v4.0 钉住：无框，只有内容本身（图或文字）+ 选中时才出现的角手柄和 ✕。
    private var pinView: View? = null
    private var pinParams: WindowManager.LayoutParams? = null
    private var pinContent: View? = null
    private var pinCloseBtn: View? = null
    private var pinHandles = mutableListOf<View>()
    /** v12.0：角手柄 + ✕ 的那一层（跟着内容走，比内容各边多 16dp）。 */
    private var pinHandleLayer: View? = null
    private var pinSelected = false
    private var pinAspect = 1f
    private var pinIsText = false
    private var pinContentW = 0
    private var pinContentH = 0
    /** v11.0：捏合缩放的当前倍数（1f = 原始大小）——捏合过程中只改
     * content 的 scaleX/scaleY（硬件变换，不重新布局），松手才按
     * 新尺寸真正改窗口（见 showPin 的 ScaleGestureDetector）。 */
    private var pinZoom = 1f
    private var cropOverlay: View? = null
    private var clipboardWrapper: View? = null
    private var clipboardPanelView: ClipboardPanelView? = null
    private var ocrResultView: View? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_OVERLAY_ON -> addOverlays()
                ACTION_OVERLAY_OFF -> removeOverlays()
                ACTION_PASTE_REQUEST -> performPaste()
                ACTION_SELECT_ALL_REQUEST -> performSelectAll()
                ACTION_COPY_REQUEST -> performCopy()
                ACTION_SHOW_THUMBNAIL -> intent.getStringExtra(EXTRA_PATH)?.let {
                    showFloatingThumbnail(File(it))
                }
                ACTION_PIN_IMAGE -> intent.getStringExtra(EXTRA_PATH)?.let {
                    pinImage(File(it))
                }
                ACTION_PIN_TEXT -> intent.getStringExtra(EXTRA_TEXT)?.let {
                    pinText(it)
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
            addAction(ACTION_SELECT_ALL_REQUEST)
            addAction(ACTION_COPY_REQUEST)
            addAction(ACTION_SHOW_THUMBNAIL)
            addAction(ACTION_PIN_IMAGE)
            addAction(ACTION_PIN_TEXT)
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

    // v7.0：30 秒超时自动移除保护已移除（用户说容易误杀）——
    // 悬浮层只在用户主动操作时关闭，不再定时自动移除。
    // scheduleAutoRemove / cancelAutoRemove / autoRemoveRunnables 已删。

    private fun addOverlays() {
        if (ballView != null) return
        if (!SnapPrefs.isMasterEnabled(this)) return
        addBall()
    }

    private fun removeOverlays() {
        removeBall()
        closeThumbnail()
        closeCropOverlay()
        closeImageEditor()
        closeClipboardOverlay(animated = false)
        closeOcrResult()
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
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                // v5.0：必须加 FLAG_LAYOUT_NO_LIMITS——不加它，WindowManager
                // 会把 overlay 窗口的位置夹在屏内，窗口伸不进状态栏、也伸
                // 不出屏幕边缘。v4 的悬浮球“藏一半”就是死在这上面：
                // hideBallHalf 把 x 写成 -size/2，系统当场夹回 0，
                // 用户只看到透明度降了、球根本没往外藏；裁剪窗口的 y=0
                // 也被夹到状态栏下面，框选不到状态栏、底栏还被顶出屏外。
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
        }
    }

    /**
     * v4.0 全屏 overlay 参数：显式整屏宽高、左上角 0,0，
     * 加 FLAG_LAYOUT_INSET_DECOR，盖住状态栏那一块。
     * 裁剪 overlay 用它，框选范围才能到屏幕最顶上（y=0）；
     * 之前 MATCH_PARENT 的窗口会被系统 inset 挡住状态栏区域。
     *
     * v5.0：v4 这样写在真机上还是没盖住状态栏（用户截图：框顶停在
     * 状态栏下面、底栏被顶出屏外一半）。两个原因：
     * ① screenWidthPx()/screenHeightPx() 用的是 resources.displayMetrics，
     *    那是 App 可用区尺寸，不是物理屏尺寸；② 没加
     *    FLAG_LAYOUT_NO_LIMITS，窗口被夹在内容框里，y=0 落在状态栏
     *    下面、整窗往下错一位，底栏就被顶出去了。
     * 本版改用 getRealMetrics 的物理尺寸 + FLAG_LAYOUT_NO_LIMITS，
     * 并且 showCropOverlay 里加完窗口后实测一次 view 在屏上的位置，
     * 偏了就把 params.y 补回来（见 showCropOverlay 末尾的自纠正）。
     */
    private fun fullScreenOverlayParams(): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            realScreenWidthPx(),
            realScreenHeightPx(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                or WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
    }

    /** 导航栏（手势条）高度：底栏要留出它，不然又被挡住一半。 */
    private fun navigationBarHeightPx(): Int {
        return try {
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            if (id > 0) resources.getDimensionPixelSize(id) else 0
        } catch (_: Exception) {
            0
        }
    }

    // ---------- 操作层动画（v3.0 item 7：只动这 6 个 overlay） ----------

    /** 出现：淡入 + 0.9→1 缩放，220ms，Overshoot 弹簧感（v11.0 液态玻璃
     * 统一动效：开 220ms；v12.0 关动画全部删掉，关闭一律同步立即移除，
     * 不播动画——160ms 淡出就是 OCR/编辑器/钉住「关的时候闪一下」的元凶）。 */
    private fun animateAppear(view: View, slideUpFromDp: Int = 0) {
        view.alpha = 0f
        view.scaleX = 0.9f
        view.scaleY = 0.9f
        if (slideUpFromDp != 0) view.translationY = dpF(slideUpFromDp.toFloat())
        view.animate()
            .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setDuration(220)
            .setInterpolator(OvershootInterpolator(1.4f))
            .start()
    }

    // ---------- 悬浮球（v3.0 item 2，替代 v2 边缘手柄） ----------

    /** v7.0 灵感球重画：v6 那颗被用户说丑——问题在四点：
     * ① 4 个高饱和色带（亮蓝→紫罗兰→品红→粉红）过渡生硬，像糖果；
     * ② 高光椭圆太大（0.85r 宽），盖了半个球，像贴了个白斑；
     * ③ 底部那圈 0.28r 粗的 glow 环在球面上勒出一道亮箍；
     * ④ 描边太粗太白。
     * 新画法：低饱和柔和渐变（淡紫罗兰中心 → 靛蓝边缘，粉色只在右下
     * 角淡淡透一点）、高光缩到约 30% 球面且边缘柔和、描边 1dp 40%
     * 透明、一道很淡的白色弧线（Siri 式旋纹，透明度 25%）。
     * 全部手绘，不用任何图片资源。 */
    private inner class BallView(context: Context) : View(context) {
        // v7.0（按用户真机录屏重画）：真正的灵感球不是实心渐变球，
        // 而是空心光晕圆环——中间是暗的（黑心向边缘透明，透出后面），
        // 外面是一圈沿圆周渐变的彩色光环（蓝→紫→粉→橙金）+ 柔和外发光。
        // 抽帧依据（~/workspace/user/media_library/video/1b/…faead.mp4，
        // 第 8 秒那帧最清楚）：内暗盘约占直径 60%，彩色环带约占直径
        // 20%（每侧），顺时针看：右蓝 → 下粉紫 → 左橙金 → 上淡紫蓝，
        // 外缘柔和地晕进黑底。之前 v6 的实心球错在把颜色填满了整个球面，
        // 四条高饱和色带生硬地并排、品红带太艳、大白高光盖住半个球，
        // 看着像糖果不像光晕。BlurMaskFilter 需要软件层。
        // v10.0：窗口 64dp、球按 48dp 居中画——v9 的方形就是外发光
        // 被 48dp 方形 view 边界硬裁出来的：发光描边外缘在 1.06r，
        // 已超出 view 半宽（r + 3px），6dp 的 BlurMaskFilter 模糊
        // 也跟着被裁，四条边各留一段直切口，淡方形就是它。
        // 64dp 窗口里发光外缘 24.4dp + 6dp 模糊 = 30.4dp < 32dp
        // 半宽，模糊在 view 内淡完，没有任何方形切口。
        // 背景显式置空：这个 view 除了圆环和光晕，什么都不许画。
        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
            background = null
        }

        /** v11.0：按压缩放（1f 正常，按下 0.92），只影响绘制——
         * 不动 view 的 scaleX/scaleY（那是闲置缩小动画在用的），两者不打架。 */
        var pressScale = 1f

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            // 球按 48dp 画（窗口 64dp，留 8dp 一圈给发光的模糊淡出）。
            val r = ballSizePx() / 2f - 3f
            // v11.0：按压时整颗球在画布层缩一点（以球心为轴），松手弹回。
            canvas.save()
            canvas.scale(pressScale, pressScale, cx, cy)
            // 环带：圆心在 0.80r、宽 0.40r（= 直径的 20%），内缘 0.60r、
            // 外缘 1.00r。SweepGradient 顺时针从 3 点钟（0°）起算，
            // 颜色按抽帧顺序：右蓝 → 下粉紫 → 左橙金 → 上淡紫蓝 → 回蓝。
            val sweep = SweepGradient(
                cx, cy,
                intArrayOf(
                    0xFF42A5F5.toInt(), // 右：亮蓝
                    0xFF7E57C2.toInt(), // 右下：紫
                    0xFFF06292.toInt(), // 下：柔粉
                    0xFFFF8A65.toInt(), // 左下：橙粉
                    0xFFFFB74D.toInt(), // 左：橙金
                    0xFFB39DDB.toInt(), // 左上：淡紫
                    0xFF90CAF9.toInt(), // 上：浅蓝
                    0xFF42A5F5.toInt()  // 回到右：亮蓝（收口）
                ),
                floatArrayOf(0f, 0.14f, 0.28f, 0.42f, 0.55f, 0.68f, 0.82f, 1f)
            )
            // 像真球一样慢慢转：9 秒一圈，颜色在环上缓缓流动。
            val angle = (android.os.SystemClock.uptimeMillis() % 9000L) / 9000f * 360f
            val matrix = android.graphics.Matrix()
            matrix.setRotate(angle, cx, cy)
            sweep.setLocalMatrix(matrix)
            // 外发光：同一渐变、更宽一圈（0.52r）、低透明度 + 模糊，
            // 先画，晕在环的外面。
            val glowPaint = Paint().apply {
                isAntiAlias = true
                style = Paint.Style.STROKE
                strokeWidth = r * 0.52f
                shader = sweep
                alpha = 110
                maskFilter = android.graphics.BlurMaskFilter(
                    6f * resources.displayMetrics.density,
                    android.graphics.BlurMaskFilter.Blur.NORMAL
                )
            }
            canvas.drawCircle(cx, cy, r * 0.80f, glowPaint)
            // 主环：实色、清晰。
            val ringPaint = Paint().apply {
                isAntiAlias = true
                style = Paint.Style.STROKE
                strokeWidth = r * 0.40f
                shader = sweep
            }
            canvas.drawCircle(cx, cy, r * 0.80f, ringPaint)
            // 中心：暗盘——中心近黑、向内缘渐透明，透出后面的内容，
            // 在深色底上看就是录屏里那个黑心，浅色底上是暗色空心。
            val corePaint = Paint().apply {
                isAntiAlias = true
                shader = RadialGradient(
                    cx, cy, r * 0.62f,
                    intArrayOf(
                        0xE6000000.toInt(),
                        0x99111111.toInt(),
                        0x00000000
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(cx, cy, r * 0.62f, corePaint)
            canvas.restore()
            // 慢慢转：约 20fps 重画一帧，9 秒转一圈。
            postInvalidateDelayed(50)
        }
    }

    /** 球本身的视觉直径 48dp（窗口 64dp，见 ballViewSizePx）。 */
    private fun ballSizePx(): Int = dp(48)

    /** 球窗口的边长 64dp：比球大一圈，留给外发光的模糊淡出，
     * 否则发光被方形窗口边界硬裁，背后露一块淡方形（v10.0 图一）。 */
    private fun ballViewSizePx(): Int = dp(64)

    private fun screenWidthPx(): Int = resources.displayMetrics.widthPixels
    private fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

    /** 物理屏尺寸（含状态栏/导航栏），裁剪窗口用它，不用 displayMetrics。 */
    private fun realScreenWidthPx(): Int {
        return try {
            val m = android.util.DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(m)
            m.widthPixels
        } catch (_: Exception) {
            screenWidthPx()
        }
    }

    private fun realScreenHeightPx(): Int {
        return try {
            val m = android.util.DisplayMetrics()
            windowManager.defaultDisplay.getRealMetrics(m)
            m.heightPixels
        } catch (_: Exception) {
            screenHeightPx()
        }
    }

    /** 按 prefs 里的中心比例算出球左上角坐标（保证整颗球在屏内）。 */
    private fun ballHomeXY(): Pair<Int, Int> {
        val size = ballViewSizePx()
        val cx = SnapPrefs.ballXFrac(this) * screenWidthPx()
        val cy = SnapPrefs.ballYFrac(this) * screenHeightPx()
        val x = (cx - size / 2f).toInt().coerceIn(0, max(0, screenWidthPx() - size))
        val y = (cy - size / 2f).toInt().coerceIn(0, max(0, screenHeightPx() - size))
        return x to y
    }

    private fun addBall() {
        if (ballView != null) return
        val size = ballViewSizePx()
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
            ballIdleShrunk = false
            animateAppear(view)
            scheduleBallIdle()
        } catch (_: Exception) {
        }
    }

    private fun removeBall() {
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        ballIdleRunnable = null
        ballHideAnimator?.cancel()
        ballWakeAnimator?.cancel()
        ballHideAnimator = null
        ballWakeAnimator = null
        ballView?.let { safeRemoveView(it) }
        ballView = null
        ballParams = null
        ballIdleShrunk = false
    }


    /** 3 秒无交互就闲置（按“闲置时”设置走贴边缩小 / 只变淡 / 不处理）。 */
    private fun scheduleBallIdle() {
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { applyBallIdle() }
        ballIdleRunnable = r
        mainHandler.postDelayed(r, 3000)
    }

    /**
     * v5.0 闲置方案（v4 的“藏一半”已废弃，原因见 overlayParams 注释：
     * 没加 FLAG_LAYOUT_NO_LIMITS 时 x=-size/2 会被夹回 0，球根本不动，
     * 只剩透明度在变；而且就算能出屏，半个球露在外面也不好点）。
     * 新方案全程在屏内，不依赖窗口能不能出屏：
     * - 贴边缩小（默认）：400ms 滑到最近的边缘贴边（x=0 或
     *   screenWidth-size，整颗球都在屏内）+ view 缩到 70% + 淡到 35%。
     *   缩小用 view.setScaleX/Y（一定生效），不靠改窗口大小。
     * - 只变淡：只淡到 40%，位置大小不动。
     * - 不处理：什么都不做。
     * 闲置时球的“家”不变：点一下只恢复大小和透明度，位置留在边缘，
     * 下次拖动/松手才会把新位置存 prefs。
     */
    private fun applyBallIdle() {
        val view = ballView ?: return
        val params = ballParams ?: return
        if (ballIdleShrunk) return
        when (SnapPrefs.ballIdleMode(this)) {
            SnapPrefs.BallIdleMode.NONE -> return
            SnapPrefs.BallIdleMode.FADE_ONLY -> {
                ballIdleShrunk = true
                view.animate().alpha(0.4f).setDuration(400).start()
                return
            }
            SnapPrefs.BallIdleMode.EDGE_SHRINK -> { /* 下面走 */ }
        }
        ballHideAnimator?.cancel()
        ballWakeAnimator?.cancel()
        val size = ballViewSizePx()
        val centerX = params.x + size / 2f
        val targetX = if (centerX < screenWidthPx() / 2f) 0 else screenWidthPx() - size
        val startX = params.x
        val startAlpha = view.alpha
        val startScale = view.scaleX
        ballIdleShrunk = true
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 400
            addUpdateListener {
                val t = it.animatedValue as Float
                params.x = (startX + (targetX - startX) * t).toInt()
                view.alpha = startAlpha + (0.35f - startAlpha) * t
                val s = startScale + (0.7f - startScale) * t
                view.scaleX = s
                view.scaleY = s
                try {
                    windowManager.updateViewLayout(view, params)
                } catch (_: Exception) {
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    params.x = targetX
                    view.alpha = 0.35f
                    view.scaleX = 0.7f
                    view.scaleY = 0.7f
                    try {
                        windowManager.updateViewLayout(view, params)
                    } catch (_: Exception) {
                    }
                    ballHideAnimator = null
                }
            })
        }
        ballHideAnimator = anim
        anim.start()
    }

    /**
     * v5.0 唤醒：闲置后点一下，200ms 内大小和透明度弹回 100%，
     * 位置留在贴边的边缘（不跳回原来的“家”）。返回当前 x，
     * 供手指按下的拖动计算用。动画进行中手指一动就取消动画，拖动接管。
     */
    private fun wakeBallAnimated(): Int {
        val view = ballView ?: return 0
        val params = ballParams ?: return 0
        ballIdleRunnable?.let { mainHandler.removeCallbacks(it) }
        ballIdleRunnable = null
        if (!ballIdleShrunk) {
            scheduleBallIdle()
            return params.x
        }
        ballHideAnimator?.cancel()
        ballWakeAnimator?.cancel()
        val startAlpha = view.alpha
        val startScale = view.scaleX
        ballIdleShrunk = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            addUpdateListener {
                val t = it.animatedValue as Float
                view.alpha = startAlpha + (1f - startAlpha) * t
                val s = startScale + (1f - startScale) * t
                view.scaleX = s
                view.scaleY = s
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    view.alpha = 1f
                    view.scaleX = 1f
                    view.scaleY = 1f
                    ballWakeAnimator = null
                }
            })
        }
        ballWakeAnimator = anim
        anim.start()
        scheduleBallIdle()
        return params.x
    }

    /**
     * v4.0 球上手势仲裁重写（v3 的毛病：滑动时球也被拖走了位置）。
     *
     * 核心改动：手指按住期间绝不直接改窗口位置。
     * - MOVE 只记录、不动窗口：球最多跟一个 0.5 倍的橡皮筋 translation
     *   （纯视觉反馈，窗口位置和触摸区都不动）。
     * - UP 时才定性：
     *   · 时长 <500ms 且位移 >60dp 且平均速度 >0.35dp/ms → 快甩 = 滑动：
     *     发滑动动作，translation 用 Overshoot 弹簧弹回 0，窗口位置纹丝不动。
     *   · 慢拖（持续 >250ms 且平均速度 <0.35dp/ms）→ 拖动确认：
     *     MOVE 里一旦确认就改成窗口跟手（translation 清零、窗口位置连续
     *     接到当前视觉位置），松手停哪是哪，位置存 prefs。
     *   · 其余“动过但既不是快甩也不是确认拖动”的 → 按拖动收尾：
     *     松手时把窗口移到手指位置并存 prefs。
     *   · 没动过、<200ms → 点按（等 300ms 看双击）。
     *   · 400ms 不动 → 长按（震一下，发长按动作）。
     * v6.0：补了一个点按死区——之前点按只认“没动过且 <200ms”，
     * 手指稍微抖一下（动了 10–60dp）就既不算点按、也不算滑动、
     * 也不算拖动，松手时什么动作都不发，用户看到的就是“点了没反应”。
     * 现在：没确认拖动、位移 <60dp、<500ms 都算点按（弹回原位再发动作）。
     * - “长按后拖动”模式：球只在长按 400ms 抓住后才跟手；没抓住之前
     *   快甩永远不移球；抓住后松手没动 → 发长按动作，动了 → 只移动不发动作。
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
        private var dragConfirmed = false
        private var lastTapUpTime = 0L
        private var pendingSingleTap: Runnable? = null
        private var springBackAnimator: ValueAnimator? = null
        private val density = resources.displayMetrics.density

        private val longPressRunnable = Runnable {
            if (moved || longPressFired) return@Runnable
            longPressFired = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // 长按后拖动模式：长按只是“抓住球”，不发长按动作；
            // 松手时没动才发动作，动了就只移动。
            if (SnapPrefs.ballMoveMode(this@SnapAccessibilityService) ==
                SnapPrefs.BallMoveMode.DIRECT
            ) {
                runBallAction(
                    SnapPrefs.ballAction(
                        this@SnapAccessibilityService, SnapPrefs.BallGesture.LONG_PRESS
                    )
                )
            } else {
                // 抓住的视觉提示：球微微放大一下
                view.animate().scaleX(1.15f).scaleY(1.15f).setDuration(120).start()
            }
            scheduleBallIdle()
        }

        /** 滑动后把球的视觉位移（translation）弹簧弹回 0，窗口位置不动。 */
        private fun springTranslationBack() {
            springBackAnimator?.cancel()
            val startX = view.translationX
            val startY = view.translationY
            if (startX == 0f && startY == 0f) return
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 250
                interpolator = OvershootInterpolator(1.4f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    view.translationX = startX * (1f - t)
                    view.translationY = startY * (1f - t)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        view.translationX = 0f
                        view.translationY = 0f
                        springBackAnimator = null
                    }
                })
            }
            springBackAnimator = anim
            anim.start()
        }

        /** 慢拖确认：窗口位置连续接到当前视觉位置，之后 MOVE 直接改窗口。 */
        private fun confirmDrag(currentRawX: Float, currentRawY: Float) {
            dragConfirmed = true
            // 当前视觉位置 = 窗口位置 + translation；把窗口挪到视觉位置，
            // translation 清零，视觉上不跳，之后手指 1:1 跟手。
            params.x = (params.x + view.translationX).toInt()
            params.y = (params.y + view.translationY).toInt()
            view.translationX = 0f
            view.translationY = 0f
            downRawX = currentRawX
            downRawY = currentRawY
            downParamsX = params.x
            downParamsY = params.y
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val moveMode = SnapPrefs.ballMoveMode(this@SnapAccessibilityService)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // v11.0：按压小 squash——球在画布层缩到 0.92，松手弹回。
                    (view as? BallView)?.let {
                        it.pressScale = 0.92f
                        it.invalidate()
                    }
                    // 闲置缩小后点一下：大小和透明度弹回 100%，位置留在边缘；
                    // 拖动基准就是当前位置，动画进行中一动就取消动画，拖动接管。
                    val wakeTargetX = wakeBallAnimated()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    // 拖动基准就是当前位置（闲置贴边后球就留在边缘）
                    downParamsX = wakeTargetX
                    downParamsY = params.y
                    downTime = SystemClock.uptimeMillis()
                    moved = false
                    longPressFired = false
                    dragConfirmed = false
                    springBackAnimator?.cancel()
                    view.translationX = 0f
                    view.translationY = 0f
                    mainHandler.postDelayed(longPressRunnable, 400)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val elapsed = SystemClock.uptimeMillis() - downTime
                    if (!moved && (abs(dx) > 10f * density || abs(dy) > 10f * density)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                        pendingSingleTap = null
                    }
                    if (!moved) return true
                    // 唤醒动画进行中、手指一动就取消，拖动接管；同时把拖动
                    // 基准重定到窗口当前实际位置（动画可能还没播完），不跳。
                    if (ballWakeAnimator != null) {
                        ballWakeAnimator?.cancel()
                        ballWakeAnimator = null
                        downParamsX = params.x
                        downParamsY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        view.translationX = 0f
                        view.translationY = 0f
                    }
                    if (moveMode == SnapPrefs.BallMoveMode.LONG_PRESS) {
                        // 没抓住之前不移球；抓住后窗口直接跟手
                        if (longPressFired) {
                            if (!dragConfirmed) {
                                dragConfirmed = true
                                view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                            }
                            params.x = (downParamsX + dx).toInt()
                                .coerceIn(-ballViewSizePx() / 2, screenWidthPx() - ballViewSizePx() / 2)
                            params.y = (downParamsY + dy).toInt()
                                .coerceIn(0, screenHeightPx() - ballViewSizePx())
                            try {
                                windowManager.updateViewLayout(view, params)
                            } catch (_: Exception) {
                            }
                        }
                        return true
                    }
                    // 直接拖动模式：先确认是不是慢拖
                    if (!dragConfirmed) {
                        val distDp = kotlin.math.hypot(dx / density, dy / density)
                        val velocity = if (elapsed > 0) distDp / elapsed else 0f
                        if (elapsed >= 250 && velocity < 0.35f) {
                            confirmDrag(event.rawX, event.rawY)
                            return true
                        }
                    }
                    if (dragConfirmed) {
                        // 已确认拖动：窗口 1:1 跟手
                        params.x = (downParamsX + (event.rawX - downRawX)).toInt()
                            .coerceIn(-ballViewSizePx() / 2, screenWidthPx() - ballViewSizePx() / 2)
                        params.y = (downParamsY + (event.rawY - downRawY)).toInt()
                            .coerceIn(0, screenHeightPx() - ballViewSizePx())
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    } else {
                        // 还没确认：只给 0.5 倍橡皮筋视觉反馈，窗口不动
                        val cap = 48f * density
                        view.translationX = (dx * 0.5f).coerceIn(-cap, cap)
                        view.translationY = (dy * 0.5f).coerceIn(-cap, cap)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    // v11.0：松手，squash 弹回。
                    (view as? BallView)?.let {
                        it.pressScale = 1f
                        it.invalidate()
                    }
                    view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    val upTime = SystemClock.uptimeMillis()
                    val duration = upTime - downTime
                    val dxDp = (event.rawX - downRawX) / density
                    val dyDp = (event.rawY - downRawY) / density
                    val distDp = kotlin.math.hypot(dxDp, dyDp)
                    val velocity = if (duration > 0) distDp / duration else 0f
                    // v8.0：快甩先算方向和绑定动作——方向绑的是「无操作」时，
                    // 根本不算滑动，当拖动处理（球跟到松手位置、不弹回、
                    // 不发动作）。旧版先弹回原位再发空动作，看着像卡顿/误触，
                    // 快甩也移不动球。算在分支外面，下面位置保存也要用。
                    val isSwipe = moved && !dragConfirmed &&
                        duration < 500 && distDp > 60f && velocity > 0.35f
                    val swipeGesture = if (abs(dxDp) > abs(dyDp)) {
                        if (dxDp > 0) SnapPrefs.BallGesture.SWIPE_RIGHT
                        else SnapPrefs.BallGesture.SWIPE_LEFT
                    } else {
                        if (dyDp > 0) SnapPrefs.BallGesture.SWIPE_DOWN
                        else SnapPrefs.BallGesture.SWIPE_UP
                    }
                    val swipeIsNoOp = isSwipe &&
                        SnapPrefs.ballAction(
                            this@SnapAccessibilityService, swipeGesture
                        ) == SnapPrefs.BallAction.NONE
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        if (longPressFired) {
                            if (moveMode == SnapPrefs.BallMoveMode.LONG_PRESS && !moved) {
                                // 长按后拖动模式：抓住后没动，松手才发长按动作
                                runBallAction(
                                    SnapPrefs.ballAction(
                                        this@SnapAccessibilityService,
                                        SnapPrefs.BallGesture.LONG_PRESS
                                    )
                                )
                            }
                            // 直接拖动模式：长按动作在 400ms 时已经发了，这里不再发
                        } else if (!dragConfirmed && distDp < 60f && duration < 500) {
                            // 点按：看 300ms 内有没有第二下。
                            // v6.0：不要求“一点都没动”——手指抖 10–60dp 也算点按，
                            // 之前这个条件是 !moved && duration < 200，抖一下就掉进
                            // 死区、什么动作都不发（“点了没反应”的头号原因）。
                            springTranslationBack()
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
                        } else if (isSwipe && !swipeIsNoOp) {
                            // 快甩才是滑动：按主导方向发一个，球弹回原位、位置不动。
                            // （绑了「无操作」的方向不会进这里，见上面 swipeIsNoOp，
                            // 会掉进下面 else if (moved) 当拖动处理。）
                            springTranslationBack()
                            runBallAction(
                                SnapPrefs.ballAction(this@SnapAccessibilityService, swipeGesture)
                            )
                        } else if (moved) {
                            // 拖动收尾：没确认过拖动的话，松手时把窗口移到手指位置
                            if (!dragConfirmed) {
                                params.x = (downParamsX + (event.rawX - downRawX)).toInt()
                                    .coerceIn(-ballViewSizePx() / 2, screenWidthPx() - ballViewSizePx() / 2)
                                params.y = (downParamsY + (event.rawY - downRawY)).toInt()
                                    .coerceIn(0, screenHeightPx() - ballViewSizePx())
                                try {
                                    windowManager.updateViewLayout(view, params)
                                } catch (_: Exception) {
                                }
                                view.translationX = 0f
                                view.translationY = 0f
                            }
                        }
                    } else {
                        // CANCEL：视觉位移弹回，不发任何动作
                        springTranslationBack()
                    }
                    // 松手停哪是哪：位置存 prefs（按球中心比例存，换横竖屏也不跑偏）。
                    // 滑动不存（窗口根本没动过）；点按/长按不动也不存。
                    // v8.0：绑了「无操作」的方向当拖动处理，位置要存下来。
                    if (moved && (dragConfirmed || !isSwipe || swipeIsNoOp)) {
                        val centerX = (params.x + ballViewSizePx() / 2f).coerceIn(0f, screenWidthPx().toFloat())
                        val centerY = (params.y + ballViewSizePx() / 2f).coerceIn(0f, screenHeightPx().toFloat())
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
            SnapPrefs.BallAction.FULL_SHOT_ONLY -> doScreenshotOnly()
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
            // v4.0：对当前获得焦点的输入框操作
            SnapPrefs.BallAction.SELECT_ALL -> performSelectAll()
            SnapPrefs.BallAction.COPY -> performCopy()
            SnapPrefs.BallAction.PASTE -> performPaste()
            SnapPrefs.BallAction.NONE -> { /* 无操作 */ }
        }
    }

    /**
     * 当前获得焦点的可编辑输入框（没有就返回 null）。
     * v5.0：v4 只调了 findFocus(FOCUS_INPUT) + 一次树遍历，而且拿到
     * 节点后既不 refresh、也不校验是不是真能编辑——节点是旧的、
     * 或者根本不是输入框时，performAction 静默失败，用户只看到
     * “什么都没发生”。本版：先 refresh 整棵树，再按 FOCUS_INPUT →
     * FOCUS_ACCESSIBILITY → 树遍历的顺序找，回来先 refresh 节点、
     * 再确认 isEditable，否则继续找下一个候选。
     */
    private fun focusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        try {
            root.refresh()
        } catch (_: Exception) {
        }
        val candidates = listOfNotNull(
            try {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Exception) {
                null
            },
            try {
                root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            } catch (_: Exception) {
                null
            },
            findEditableFocused(root)
        )
        for (node in candidates) {
            try {
                node.refresh()
            } catch (_: Exception) {
            }
            if (node.isEditable) return node
        }
        return null
    }

    /**
     * 全选：API 里根本没有 ACTION_SELECT_ALL 这个动作（API 35 的
     * AccessibilityNodeInfo / AccessibilityAction 里都没有它），
     * 所以直接用 ACTION_SET_SELECTION 选满全程（0..全文长度）。
     * v5.0：v4 的 Bundle key（ACTION_ARGUMENT_SELECTION_START_INT）
     * 本身是对的（javap 查过 android.jar，确实有这两个常量），
     * 真正的问题在别处：节点没 refresh 时 node.text 经常是 null，
     * text.length = 0，选区 0..0 等于没选，用户看不到任何变化；
     * 输入框不支持这个动作时 performAction 直接返回 false，v4 只
     * 弹了句“全选失败”也没说为什么。本版先 refresh、拿刷新后的
     * 文本长度、空输入框直接说明、再校验 actionList 里有没有
     * ACTION_SET_SELECTION，最后把结果和字数都告诉用户、记 Log。
     */
    private fun performSelectAll() {
        val node = focusedEditable()
        if (node == null) {
            Toast.makeText(this, "没找到输入框，先点一下输入框", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "selectAll: no editable focused node")
            return
        }
        val text = node.text?.toString() ?: ""
        if (text.isEmpty()) {
            Toast.makeText(this, "输入框里没有文字", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "selectAll: focused node has empty text")
            return
        }
        val supported = try {
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }
        } catch (_: Exception) {
            true
        }
        if (!supported) {
            Toast.makeText(this, "这个输入框不支持全选", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "selectAll: node does not support ACTION_SET_SELECTION")
            return
        }
        val ok = try {
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
                }
            )
        } catch (e: Exception) {
            Log.w("SnapCopyAction", "selectAll performAction threw", e)
            false
        }
        Log.i("SnapCopyAction", "selectAll: performAction=$ok len=${text.length}")
        Toast.makeText(
            this,
            if (ok) "已全选 ${text.length} 个字" else "全选失败：这个输入框不支持",
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * 复制当前选中内容。v5.0：v4 直接调 ACTION_COPY，没选中任何文字
     * 时框架直接返回 false，用户只看到“复制失败”；本版先查
     * getTextSelectionStart/End，有选区才调，没选区就明说
     * “先选中要复制的文字”，并把结果记 Log。
     */
    private fun performCopy() {
        val node = focusedEditable()
        if (node == null) {
            Toast.makeText(this, "没找到输入框，先点一下输入框", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "copy: no editable focused node")
            return
        }
        val selStart = try {
            node.textSelectionStart
        } catch (_: Exception) {
            -1
        }
        val selEnd = try {
            node.textSelectionEnd
        } catch (_: Exception) {
            -1
        }
        if (selStart < 0 || selEnd < 0 || selEnd <= selStart) {
            Toast.makeText(this, "先选中要复制的文字", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "copy: no selection (start=$selStart end=$selEnd)")
            return
        }
        val ok = try {
            node.performAction(AccessibilityNodeInfo.ACTION_COPY)
        } catch (e: Exception) {
            Log.w("SnapCopyAction", "copy performAction threw", e)
            false
        }
        Log.i("SnapCopyAction", "copy: performAction=$ok sel=$selStart..$selEnd")
        Toast.makeText(
            this,
            if (ok) "已复制 ${selEnd - selStart} 个字" else "复制失败：这个输入框不支持复制",
            Toast.LENGTH_SHORT
        ).show()
    }

    // ---------- 截屏（全程不启动 Activity） ----------

    /**
     * v4.0：截屏前把我们自己的悬浮层全部藏起来（设 INVISIBLE，不移除窗口），
     * 否则悬浮球、悬浮小图、钉住的图、剪贴板面板都会被一起截进图里。
     * 返回当时可见、被藏起来的 view 列表，拍完按原样恢复。
     */
    private fun hideOverlaysForCapture(): List<View> {
        val hidden = mutableListOf<View>()
        for (v in listOfNotNull(
            ballView, thumbnailView, pinView, clipboardWrapper, cropOverlay, ocrResultView
        )) {
            if (v.visibility == View.VISIBLE) {
                v.visibility = View.INVISIBLE
                hidden.add(v)
            }
        }
        return hidden
    }

    private fun restoreOverlays(hidden: List<View>) {
        for (v in hidden) {
            try {
                v.visibility = View.VISIBLE
            } catch (_: Exception) {
            }
        }
    }

    // ---------- v12.1：局部快照磨砂（PanelBlur） ----------

    /**
     * 只藏和矩形相交的悬浮层（一般哪个都不用藏——球在边缘、面板在中间；
     * 藏了才需要等一帧，没藏就直接拍，球不会无故闪一下）。
     * exclude 指定的 view 不藏（剪贴板拖完重拍磨砂时，面板本身留在屏上、
     * 不闪一下；代价是磨砂里会带一点面板自己的像素，出来比新开时略暗一点，
     * 接受这个取舍——闪一下用户一定会骂，略暗一点看不出来）。
     */
    private fun hideOverlaysIntersecting(rect: Rect, exclude: View? = null): List<View> {
        val hidden = mutableListOf<View>()
        for (v in listOfNotNull(
            ballView, thumbnailView, pinView, clipboardWrapper, cropOverlay, ocrResultView,
            editorOverlay
        )) {
            if (v === exclude) continue
            if (v.visibility != View.VISIBLE) continue
            val loc = IntArray(2)
            try {
                v.getLocationOnScreen(loc)
            } catch (_: Exception) {
                continue
            }
            val r = Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
            if (Rect.intersects(r, rect)) {
                v.visibility = View.INVISIBLE
                hidden.add(v)
            }
        }
        return hidden
    }

    /**
     * 给指定屏幕矩形拍一张“背后”的强磨砂（Figma Frost 100 的本地实现）。
     * 先拍后挂面板——面板出来时磨砂已经在底下了，不闪。
     * 800ms 拿不到（su 慢、解码慢）就放弃磨砂、直接用半透明底：不报错、
     * 不重试、不弹 toast。拍完的临时文件自己删，不进“上次截图”。
     */
    private fun captureFrostForRect(
        rect: Rect,
        excludeSelf: View? = null,
        onDone: (Bitmap?) -> Unit
    ) {
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish(bmp: Bitmap?) {
            if (finished.compareAndSet(false, true)) {
                mainHandler.post { onDone(bmp) }
            }
        }
        mainHandler.postDelayed({ finish(null) }, 800)
        val hidden = hideOverlaysIntersecting(rect, excludeSelf)
        val waitMs = if (hidden.isEmpty()) 0L else 250L
        mainHandler.postDelayed({
            Thread {
                val file = ScreenshotHelper.takeScreenshotRaw(this)
                mainHandler.post { restoreOverlays(hidden) }
                if (file == null) {
                    finish(null)
                    return@Thread
                }
                val bmp = try {
                    PanelBlur.frostFromFile(file, rect, realScreenWidthPx(), realScreenHeightPx())
                } catch (_: Exception) {
                    null
                }
                try {
                    file.delete()
                } catch (_: Exception) {
                }
                finish(bmp)
            }.start()
        }, waitMs)
    }

    /**
     * 藏起全部悬浮层 → 等 250ms（等一帧，确保画面里没我们了）→ root 截屏
     * → 恢复悬浮层 → 回调（主线程）。excludeFromRestore 指定的 view
     * 拍完不恢复（比如确认复制后马上要关掉的裁剪 overlay）。
     */
    private fun captureScreenshotHidden(
        excludeFromRestore: View? = null,
        onDone: (File?) -> Unit
    ) {
        val hidden = hideOverlaysForCapture()
        mainHandler.postDelayed({
            Thread {
                val file = ScreenshotHelper.takeScreenshot(this)
                mainHandler.post {
                    restoreOverlays(hidden.filter { it !== excludeFromRestore })
                    onDone(file)
                }
            }.start()
        }, 250)
    }

    /** 默认路径：root 截完直接复制 + 出悬浮小图，当前 App 不被打断。
     * v6.0：截屏 tab 里“截全屏后自动复制”关掉时，这里只出小图、不复制，
     * 复制由小图上的“复制”按钮决定（默认开着，老行为不变）。
     * v7.0：记一条调用日志——球单击 / 广播 ACTION_SCREENSHOT_NOW
     * 各只有这一个入口，一次截屏这里只应出现一次。 */
    private fun doScreenshotAndCopy() {
        Log.i("SnapCopyHistory", "doScreenshotAndCopy at=${System.currentTimeMillis()}")
        captureScreenshotHidden { file ->
            if (file == null) {
                Toast.makeText(this, "截屏失败，请检查 root 权限", Toast.LENGTH_SHORT).show()
            } else {
                if (SnapPrefs.autoCopyAfterShot(this)) {
                    ScreenshotHelper.copyImageToClipboard(this, file)
                }
                showFloatingThumbnail(file)
            }
        }
    }

    /** v6.0：只截屏，不复制、不进剪贴板历史，只出悬浮小图——
     * 小图上的“复制”按钮点了才复制。 */
    private fun doScreenshotOnly() {
        Log.i("SnapCopyHistory", "doScreenshotOnly at=${System.currentTimeMillis()}")
        captureScreenshotHidden { file ->
            if (file == null) {
                Toast.makeText(this, "截屏失败，请检查 root 权限", Toast.LENGTH_SHORT).show()
            } else {
                showFloatingThumbnail(file)
            }
        }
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
            isAllCaps = false
            setTextColor(Color.WHITE)
            // v11.0：药丸圆角玻璃底（之前是纯色方角 setBackgroundColor，
            // OCR 底栏三个主按钮看着方方正正）——圆角 16dp + 淡描边。
            background = GlassKit.buttonBackground(this@SnapAccessibilityService, 16)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { onClick() }
        }.also { OverlayAnim.pressFeedback(it) }
    }

    /** v9.0：图片编辑器工具栏专用按钮。旧版 smallButton 没设最小高，
     * Button 默认最小高 48dp 把工具栏撑得很高，工具排不下只能横滑找。
     * v8：minHeight=0、高 32dp、11sp、横向 6dp 内边距、8dp 圆角，
     * 两排紧凑布局全部一次可见，不用横滑。
     * v9：再压一档——高 28dp、横向 5dp 内边距，工具栏整体更矮。 */
    /** 编辑器工具按钮。v10.0：固定宽（默认 52dp），不再 WRAP_CONTENT——
     * Button 默认最小宽 64dp 没清过，v9 的 ✕ 就是这么被顶出屏的（图三）；
     * 这里 minWidth/minimumWidth 一起清 0，宽度写死，7 个按钮也超不出。
     * widthDp/heightDp 可调：粗细 44dp、马赛克 64dp（“高斯模糊”4 个字）、
     * 完成 72×32dp。 */
    private fun toolBarButton(
        label: String,
        widthDp: Int = 52,
        heightDp: Int = 28,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            // v11.0：玻璃底（半透明 + 淡描边，圆角 10dp），替代纯色方角。
            background = GlassKit.buttonBackground(this@SnapAccessibilityService, 10)
            setPadding(dp(5), 0, dp(5), 0)
            layoutParams = LinearLayout.LayoutParams(
                dp(widthDp), dp(heightDp)
            ).apply { marginEnd = dp(4) }
            setOnClickListener { onClick() }
        }.also { OverlayAnim.pressFeedback(it) }
    }

    /** v4.0 小圆角药丸按钮（裁剪底栏用）。
     * v10.0：图二证明 v9 的条还是太宽、取消被顶出屏——根因是 Button
     * 默认最小宽（AOSP 64dp，ColorOS 上看着更大）：pillButton 只清了
     * 最小高（minHeight/minimumHeight = 0），最小宽一直没清，每颗
     * 药丸再短的文字也至少 64dp 宽，5 颗 + 边距 + 条内边距就超屏宽，
     * WRAP_CONTENT 的条被撑出屏，取消挤到屏外。
     * 改成固定宽 60dp（minWidth/minimumWidth 也清 0，宽度写死、不再
     * 被默认最小宽顶大）：5×60 + 5×2 边距 + 12 条内边距 = 322dp，
     * 360dp 屏上全摆下，取消在复制右边看得见。11sp 两个字约 24dp，
     * 60dp 里绰绰有余。 */
    private fun pillButton(
        label: String,
        onClick: () -> Unit,
        /** v12.2：主按钮（裁剪条的“复制”）用统一蓝底（GlassKit.PRIMARY），白字。 */
        primary: Boolean = false
    ): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            // v11.0：玻璃底（圆角 12dp + 淡描边），替代纯色方角。
            // v12.2：主按钮蓝底（GlassKit.PRIMARY，绿已删）。
            background = GlassKit.buttonBackground(
                this@SnapAccessibilityService, 12, selected = primary
            )
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                dp(60), dp(26)
            ).apply {
                marginStart = dp(1)
                marginEnd = dp(1)
            }
            setOnClickListener { onClick() }
        }.also { OverlayAnim.pressFeedback(it, 0.93f) }
    }

    /**
     * 悬浮小图：120x180dp 左下角，可拖动；下面一排 3 个小格，
     * 每个是线条图标 + 下面 10sp 文字（钉住 / 保存 / 复制），一排全摆下，不用横滑。
     * 点外面（ACTION_OUTSIDE）就关。点一下图片（不拖动）= 打开裁剪 overlay。
     * 全程不启动 Activity，当前 App 一直在下面。
     * v9.0：改回窄版——v8 的 320dp 宽窗用户说不要，容器改回 WRAP_CONTENT
     * （宽度由图片 120dp 决定，约 132dp）。分享格换成复制格，再和保存格
     * 换位置，最终一排 3 格：钉住 / 保存 / 复制（复制在最右）。裁剪格
     * 没了（点图片就是裁剪）、识别格没了（OCR 走裁剪底栏）、关闭格没了
     * （右上角 ✕ 就是关闭）。
     * v8.0：v7 只改格宽没改窗口宽，图一证明容器还是图片宽（132dp），
     * 7 格被两边裁掉只剩 3 格——v9 不再用宽窗方案，窄窗 + 3 格根上就摆得下。
     * v7.0：5 秒自动消失已移除（用户说容易误杀），小图只在用户
     * 主动操作时关闭。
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
                // v11.0：实测过图一——150dp 上限确实生效了（白图 120×150dp，
                // 不是 180dp），卡看着还像小手机是因为白图 + 厚黑框本身，
                // 不是高度超了。这次不重做卡，只换玻璃底（高光 + 描边）
                // 和修关闭闪（见 closeThumbnailAnimated）。
                val cellW = dp(40)
                val iconSize = dp(28)
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    // v11.0：液态玻璃底（半透明 + 顶部高光 + 淡描边，18dp 圆角）。
                    background = GlassKit.panelBackground(
                        this@SnapAccessibilityService, 18
                    )
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
                // 图高按位图宽高比算：120dp 宽的手机截屏原高约 267dp，
                // 压到 150dp 上限（下限 90dp，横图不至于只剩一条缝），
                // CENTER_CROP 取中间一段；圆角 + 深色底，clipToOutline
                // 把图裁进圆角里（背景圆角 drawable 提供 outline）。
                val imgH = (dp(120) * bitmap.height / bitmap.width)
                    .coerceIn(dp(90), dp(150))
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xFF2C2C2E.toInt())
                        cornerRadius = dp(12).toFloat()
                    }
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(dp(120), imgH).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, dp(6), 0, dp(2))
                }
                fun barCell(kind: String, label: String, action: () -> Unit) {
                    val cell = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER_HORIZONTAL
                        setPadding(dp(2), dp(2), dp(2), dp(2))
                        // v9.0：3 格 × 40dp = 120dp，和图片同宽，全摆下。
                        layoutParams = LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT)
                        isClickable = true
                        setOnClickListener {
                            action()
                        }
                        // v12.1：格子按压回缩。
                        OverlayAnim.pressFeedback(this, 0.94f)
                    }
                    val icon = ActionGlyphView(this, kind).apply {
                        layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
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
                // v9.0：最终一排 3 格：钉住 / 保存 / 复制。
                // 分享格换成复制格，再和保存格换位置——复制在最右，顺手。
                barCell("pin", "钉住") { pinImage(file) }
                barCell("save", "保存") { ScreenshotHelper.saveToGallery(this, file) }
                barCell("copy", "复制") {
                    ScreenshotHelper.copyImageToClipboard(this, file)
                    closeThumbnailAnimated()
                }
                container.addView(image)
                container.addView(bar)

                // 小图外面再包一层 FrameLayout，右上角放 ✕（见下面，
                // v10.0 是 24dp、4dp 边距），点一下马上关。窗口的根换成
                // 这一层，拖动和点外面关都走它。
                val thumbRoot = FrameLayout(this).apply {
                    addView(
                        container,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    )
                }
                // v10.0：✕ 24dp、离卡的上边和右边各 4dp，完全落在卡内——
                // 不再是 v6 那个 28dp、0 边距、骑在图角和卡边上的大黑圆。
                // 图的右上角是 12dp 圆角，✕ 压在圆角上看着是故意的浮动钮。
                val thumbClose = TextView(this).apply {
                    text = "✕"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    val bg = android.graphics.drawable.GradientDrawable().apply {
                        setColor(0xCC000000.toInt())
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                    }
                    background = bg
                    layoutParams = FrameLayout.LayoutParams(dp(24), dp(24)).apply {
                        gravity = Gravity.TOP or Gravity.END
                        topMargin = dp(4)
                        marginEnd = dp(4)
                    }
                    setOnClickListener { closeThumbnailAnimated() }
                    // v12.1：✕ 按压回缩。
                    OverlayAnim.pressFeedback(this, 0.9f)
                }
                thumbRoot.addView(thumbClose)

                // 点外面就关：窗口本身只有小图大，FLAG_WATCH_OUTSIDE_TOUCH
                // 会把窗口外的点按以 ACTION_OUTSIDE 送进来。
                thumbRoot.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                        closeThumbnailAnimated()
                        true
                    } else {
                        false
                    }
                }
                // 拖动小图移动位置；轻点图片 = 直接进编辑器（整张图，
                // v12.0：不再先框选——旧版点图片 = showCropOverlay(file)，
                // 又要重新画框选区域，用户说多此一举）
                // v12.1：先量一下卡的尺寸（磨砂矩形和拖完重拍都用；窗口还没挂，
                // 量的是离线尺寸）。
                thumbRoot.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                val thumbW = thumbRoot.measuredWidth
                val thumbH = thumbRoot.measuredHeight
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
                            // v12.1：点图片先缩一下（按压感）。
                            image.animate().cancel()
                            image.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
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
                                    windowManager.updateViewLayout(thumbRoot, params)
                                } catch (_: Exception) {
                                }
                                downRawX = event.rawX
                                downRawY = event.rawY
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            image.animate().scaleX(1f).scaleY(1f).setDuration(180)
                                .setInterpolator(OvershootInterpolator(1.4f)).start()
                            if (!moved && System.currentTimeMillis() - downTime < 300) {
                                openEditorForThumbnail(file)
                            } else if (moved) {
                                // v12.1：拖完重拍磨砂（从同一张截图文件算，不用再截屏）。
                                Thread {
                                    val r = Rect(
                                        params.x,
                                        realScreenHeightPx() - params.y - thumbH,
                                        params.x + thumbW,
                                        realScreenHeightPx() - params.y
                                    )
                                    val frost = try {
                                        PanelBlur.frostFromFile(
                                            file, r, realScreenWidthPx(), realScreenHeightPx()
                                        )
                                    } catch (_: Exception) {
                                        null
                                    }
                                    mainHandler.post {
                                        if (frost != null && thumbnailView === thumbRoot) {
                                            container.background =
                                                GlassKit.panelBackgroundWithFrost(this, 18, frost)
                                        }
                                    }
                                }.start()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            image.animate().scaleX(1f).scaleY(1f).setDuration(180)
                                .setInterpolator(OvershootInterpolator(1.4f)).start()
                            true
                        }
                        else -> true
                    }
                }
                // v12.1：快照磨砂——这张小图就是刚截的屏，磨砂直接从这个文件算，
                // 不用再截一次、不用藏悬浮层。先算磨砂、再挂面板。
                val frostRect = Rect(
                    dp(16),
                    realScreenHeightPx() - dp(120) - thumbH,
                    dp(16) + thumbW,
                    realScreenHeightPx() - dp(120)
                )
                fun showThumbWithFrost(frost: Bitmap?) {
                    if (frost != null) {
                        container.background =
                            GlassKit.panelBackgroundWithFrost(this, 18, frost)
                    }
                    try {
                        windowManager.addView(thumbRoot, params)
                        thumbnailView = thumbRoot
                        // 从底部弹簧滑入
                        animateAppear(thumbRoot, slideUpFromDp = 80)
                    } catch (_: Exception) {
                        bitmap.recycle()
                    }
                }
                Thread {
                    val frost = try {
                        PanelBlur.frostFromFile(
                            file, frostRect, realScreenWidthPx(), realScreenHeightPx()
                        )
                    } catch (_: Exception) {
                        null
                    }
                    mainHandler.post { showThumbWithFrost(frost) }
                }.start()
            }
        }.start()
    }

    /** v12.0：点小图的图片直接进编辑器（整张图，不再先框选）。
     * 旧版点图片 = showCropOverlay(file)，又要重新画框选区域，
     * 用户说多此一举。编完保存后回到小图（编好的图重新挂小图），
     * 取消则小图还挂在下面（编辑器只是盖在上面，没关小图）。 */
    private fun openEditorForThumbnail(file: File) {
        Toast.makeText(this, "正在打开编辑器…", Toast.LENGTH_SHORT).show()
        // v12.1：记下小图在屏上的位置/大小，编辑器从它身上长出来。
        val originRect = thumbnailView?.let { v ->
            val loc = IntArray(2)
            try {
                v.getLocationOnScreen(loc)
                Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
            } catch (_: Exception) {
                null
            }
        }
        Thread {
            val bitmap = decodeScaled(file, 1600)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "打不开这张图", Toast.LENGTH_SHORT).show()
                    return@post
                }
                showImageEditor(
                    bitmap,
                    onDone = { edited ->
                        val out = ScreenshotHelper.saveBitmapFile(this, edited)
                        edited.recycle()
                        if (out != null) {
                            showFloatingThumbnail(out)
                        } else {
                            Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onCancel = {
                        // 小图还挂在下面（编辑器只是盖在上面），取消就直接回来。
                        // v12.1：小图弹一下，接住这次回来（关闭本身不播动画，同步移除）。
                        thumbnailView?.let { OverlayAnim.springPop(it) }
                    },
                    originRect = originRect
                )
            }
        }.start()
    }

    /** v11.0：关闭动画整个删掉——150ms Decelerate 淡出就是「闪一下」
     * 的元凶（和 v8 剪贴板那个 150ms 淡出同一个毛病）：深色面板突然
     * 变透，亮底屏一下子透出来就是闪，淡完再 removeView 又是第二次
     * 跳变。点 ✕ / 复制 / 外面都直接移除，不播动画。thumbnailClosing
     * 这个中间态字段也随之删掉（关闭是同步的，不再有“正在关”）。
     * v7.0：5 秒自动消失已移除——resetThumbnailTimer /
     * thumbnailDismissRunnable 已删，小图只在用户主动操作时关闭
     * （✕ / 关闭格 / 点外面 / 关总开关）。 */
    private fun closeThumbnailAnimated() {
        closeThumbnail()
    }

    private fun closeThumbnail() {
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

    // ---------- 钉住：跨 App 一直悬在屏幕上的图（v4.0：无框重写） ----------

    /**
     * v4.0 钉住重写：只要内容本身（图或文字），没有框、没有背景卡、
     * 没有标题栏、没有透明度条。
     * - 单指拖内容 = 移动；点一下 = 显示/隐藏角手柄 + ✕；双击 = 关闭。
     * - 双指捏合缩放（ScaleGestureDetector）；四个角拖着改大小
     *   （24dp 触点，平时隐藏，点一下内容才出现；图片按比例改，
     *   文字只改宽、高度自适应换行）。
     * - v4.0：透明度按存着的 pinOpacity 画，不再给 UI 调。
     * v6.0：钉住改成完全不透明——之前图片 alpha 只有 0.85，
     * 盖在花花绿绿的屏幕上整张图都发灰、看不清；现在 alpha = 1f，
     * pinOpacity 那套（SnapPrefs 里的 KEY_PIN_OPACITY）直接删了。
     */
    fun pinImage(file: File) {
        closePin()
        // v11.0：点钉住迟钝的根因——旧版先在后台线程把整张大图解出来
        // （decodeScaled 到 1600px，PNG 解码几百毫秒），解完才建窗口；
        // 点下去半天没反应，用户就觉得迟钝。修法：先用文件头量尺寸
        // （inJustDecodeBounds，不解像素，几毫秒），立刻把钉住窗口摆
        // 出来，图在后台解出来再贴进去淡入——点下去马上就有东西，
        // 图随后到。窗口出现本身不走解码。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            Toast.makeText(this, "钉住失败", Toast.LENGTH_SHORT).show()
            return
        }
        val aspect = bounds.outWidth.toFloat() / bounds.outHeight
        val w = min(dp(360), (screenWidthPx() * 0.85f).toInt())
        val h = (w / aspect).toInt()
            .coerceIn(dp(120), (screenHeightPx() * 0.7f).toInt())
        val image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 1f
            // 图还没到之前是一块深色占位，不是一片透明。
            setBackgroundColor(0xFF1E1E1E.toInt())
        }
        showPin(image, w, h, aspect, isText = false, showToast = false)
        Thread {
            // v7.0：720 → 1600——之前钉住的图先被压到最长边 720px，
            // 再放大到 320dp（约 1120px）显示，放大 1.6 倍所以发糊。
            // 现在最长边 1600px，显示怎么都不用放大，画质和原图一样。
            val bitmap = decodeScaled(file, 1600)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "钉住失败", Toast.LENGTH_SHORT).show()
                    closePin()
                    return@post
                }
                image.setImageBitmap(bitmap)
                image.setBackgroundColor(Color.TRANSPARENT)
                image.alpha = 0f
                image.animate().alpha(1f).setDuration(120).start()
                Toast.makeText(this, "已钉住，点一下显示手柄，双击关闭", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /** v4.0：钉一段文字——同样无框，只有文字本身（白字 + 黑色阴影保证可读）。 */
    fun pinText(text: String) {
        closePin()
        val tv = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val w = min(dp(320), (screenWidthPx() * 0.8f).toInt())
        showPin(tv, w, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, isText = true)
    }

    private fun showPin(
        content: View, contentW: Int, contentH: Int, aspect: Float, isText: Boolean,
        /** v11.0：钉住图片时先出窗、图后到，提示等图到了再弹（见 pinImage），
         * 所以 toast 要能关；文字钉住还是立刻弹。 */
        showToast: Boolean = true
    ) {
        // v12.0：钉住缩放/改大小彻底重建。旧版 v11 的毛病——窗口始终
        // 紧包内容：捏合中图一放大就被窗口边裁掉（松手才改大），看着
        // 就是“卡在边上”；角拖每帧 applyPinSize + updateViewLayout
        // 全量布局，也卡。新设计：窗口 = 内容 + 两层垫边——平时 24dp、
        // 手势中 240dp（捏合/角拖开始时把窗口向左上撑大，内容在屏上的
        // 位置不动）；手势中只改 content 的 scaleX/scaleY（硬件变换，
        // 轴心是捏合焦点或拖角的对角），图放 2 倍都碰不到窗口边；
        // 松手才 commitPinTransform：按渲染时的内容位置和最终倍数，
        // 真正改一次窗口尺寸（内容复位、垫边收回）。位图只解一次、
        // 缓存在 ImageView 里（pinImage 的 decodeScaled 不动）。
        // 根布局完全透明：没有背景、没有卡片，窗口大小就是内容 + 垫边。
        val padIdle = dp(24)
        val padGesture = dp(240)
        pinAspect = aspect
        pinIsText = isText
        pinContentW = contentW
        pinContentH = if (isText) {
            // 文字高度是 WRAP_CONTENT：按宽量一次，拿到实际高度。
            content.measure(
                View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            content.measuredHeight
        } else {
            contentH
        }
        pinSelected = false
        pinZoom = 1f
        var pinPad = padIdle
        // v12.2：单指拖动是否正扩着窗（全屏，见下面 content 触摸监听）——
        // 捏合开始时要先把拖动提交收回（见 onScaleBegin），两套扩窗不能叠加。
        // 必须在这里声明（scaleDetector 的 onScaleBegin 在下面引用它）。
        var dragExpanded = false
        val root = FrameLayout(this)
        val params = overlayParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        ).apply {
            x = dp(32)
            y = dp(200)
            width = pinContentW + pinPad * 2
            height = pinContentH + pinPad * 2
        }
        // 内容（图/文字）：在根里的位置是 (pinPad, pinPad)。
        content.layoutParams = FrameLayout.LayoutParams(pinContentW, pinContentH).apply {
            leftMargin = pinPad
            topMargin = pinPad
        }
        root.addView(content)
        // 角手柄 + ✕ 放在一层 handleLayer 里，位置跟着内容走
        // （比内容各边多 16dp，32dp 触点中心正好落在内容角上）。
        val handleLayer = FrameLayout(this).apply {
            visibility = View.GONE
        }
        root.addView(handleLayer)
        pinHandleLayer = handleLayer

        /** v12.1：拖动/捏合“抬起”——根放大 1.02（窗口有垫边，不会被裁），
         * 松手弹簧落回。只动 GPU 变换，不碰布局。 */
        var pinLifted = false
        fun pinLift() {
            if (pinLifted) return
            pinLifted = true
            root.animate().cancel()
            root.animate().scaleX(1.02f).scaleY(1.02f).setDuration(150).start()
        }
        fun pinSettle() {
            if (!pinLifted) return
            pinLifted = false
            root.animate().scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(OvershootInterpolator(1.4f)).start()
        }

        /** 窗口/内容/手柄层按当前 pinContentW/H 和 pinPad 重新布局
         * （窗口 = 内容 + 两倍垫边）。手势中和提交时调，窗口已挂上。 */
        fun layoutPinWindow() {
            params.width = pinContentW + pinPad * 2
            params.height = pinContentH + pinPad * 2
            content.layoutParams = FrameLayout.LayoutParams(pinContentW, pinContentH).apply {
                leftMargin = pinPad
                topMargin = pinPad
            }
            handleLayer.layoutParams = FrameLayout.LayoutParams(
                pinContentW + dp(32), pinContentH + dp(32)
            ).apply {
                leftMargin = pinPad - dp(16)
                topMargin = pinPad - dp(16)
            }
            content.requestLayout()
            handleLayer.requestLayout()
            try {
                windowManager.updateViewLayout(root, params)
            } catch (_: Exception) {
            }
        }

        /** 手势开始：窗口向左上撑大（x/y 各减垫边差），内容在屏上的
         * 位置不动；手柄藏起来（手势中图在动，手柄位置不对，松手再按需恢复）。 */
        fun expandForGesture() {
            if (pinPad == padGesture) return
            params.x -= (padGesture - pinPad)
            params.y -= (padGesture - pinPad)
            pinPad = padGesture
            handleLayer.visibility = View.GONE
            layoutPinWindow()
        }

        /**
         * 手势结束：按渲染时的内容位置和最终倍数，真正改一次窗口尺寸。
         * 渲染时的内容左上角（屏坐标）= 窗口位置 + 垫边 + 轴心 × (1 - zoom)
         * （轴心在屏上不动，内容按轴心放大）；提交后内容复位（变换清零）、
         * 垫边收回，窗口位置按渲染时的左上角放——视觉上图不动，
         * 只是窗口贴回图边。zoom == 1f 时只是收回垫边。
         */
        fun commitPinTransform(zoom: Float, pivotX: Float, pivotY: Float) {
            val renderedLeft = params.x + pinPad + pivotX * (1f - zoom)
            val renderedTop = params.y + pinPad + pivotY * (1f - zoom)
            val minSize = dp(120)
            val maxW = (screenWidthPx() * 0.95f).toInt()
            val maxH = (screenHeightPx() * 0.8f).toInt()
            var newW = (pinContentW * zoom).toInt()
            var newH = if (pinIsText) pinContentH else (pinContentH * zoom).toInt()
            if (pinIsText) {
                newW = newW.coerceIn(minSize, maxW)
            } else {
                var w = newW.coerceIn(minSize, maxW)
                var h = (w / pinAspect).toInt()
                if (h > maxH) {
                    h = maxH
                    w = (h * pinAspect).toInt()
                }
                if (h < minSize) {
                    h = minSize
                    w = (h * pinAspect).toInt()
                }
                if (w > maxW) {
                    w = maxW
                    h = (w / pinAspect).toInt()
                }
                newW = w
                newH = h
            }
            content.scaleX = 1f
            content.scaleY = 1f
            pinZoom = 1f
            pinContentW = newW
            pinContentH = if (pinIsText) {
                // 文字：按新宽重测高度（捏的过程中是均匀缩放，
                // 提交后按新宽重新排版，高度可能和缩放时略有出入）。
                content.measure(
                    View.MeasureSpec.makeMeasureSpec(newW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                content.measuredHeight
            } else {
                newH
            }
            // 位置按渲染时的左上角放（视觉上不动）；夹一下，保证至少
            // 64dp 的内容留在屏内，图不会被一下子甩出屏外找不回来。
            params.x = (renderedLeft - padIdle).toInt()
                .coerceIn(-(pinContentW - dp(64)), screenWidthPx() - dp(64))
            params.y = (renderedTop - padIdle).toInt()
                .coerceIn(-(pinContentH - dp(64)), screenHeightPx() - dp(64))
            pinPad = padIdle
            layoutPinWindow()
            if (pinSelected) handleLayer.visibility = View.VISIBLE
        }

        // 四个角的改大小手柄：32dp 触点（v6.0：之前 24dp，手指不好捏）、
        // 中间 8dp 小白点，平时隐藏（在 handleLayer 里，跟着内容走）。
        // v12.0：角拖也走“变换再提交”——手势中只改 content 的
        // scaleX/scaleY（轴心是对角），不重新布局、不调窗口；松手才
        // commitPinTransform 真正改尺寸。旧版每帧 applyPinSize +
        // updateViewLayout 全量布局，又卡，图还会被窗口边裁。
        pinHandles = mutableListOf()
        fun addPinCornerHandle(gravity: Int, adjustLeft: Boolean, adjustTop: Boolean) {
            val handle = FrameLayout(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32)).apply {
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
            var pivotX = 0f
            var pivotY = 0f
            handle.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startW = pinContentW
                        // 对角是轴心（捏住的角动，对角不动）。
                        pivotX = if (adjustLeft) startW.toFloat() else 0f
                        pivotY = if (adjustTop) pinContentH.toFloat() else 0f
                        expandForGesture()
                        content.pivotX = pivotX
                        content.pivotY = pivotY
                        // v12.1：角拖“抬起”，圆点也变大一点。
                        pinLift()
                        dot.animate().cancel()
                        dot.animate().scaleX(1.3f).scaleY(1.3f).setDuration(100).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val newW = if (adjustLeft) startW - dx else startW + dx
                        // 均匀缩放（图片按比例，文字只改宽、高度提交时重测，
                        // 和旧版 applyPinSize 的行为一致）。
                        val zoom = (newW.toFloat() / startW).coerceIn(0.2f, 4f)
                        content.scaleX = zoom
                        content.scaleY = zoom
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        // v12.1：松手弹簧落回，圆点恢复。
                        pinSettle()
                        dot.animate().scaleX(1f).scaleY(1f).setDuration(180)
                            .setInterpolator(OvershootInterpolator(1.4f)).start()
                        commitPinTransform(content.scaleX, pivotX, pivotY)
                        true
                    }
                    else -> true
                }
            }
            handleLayer.addView(handle)
            pinHandles.add(handle)
        }
        addPinCornerHandle(Gravity.TOP or Gravity.START, adjustLeft = true, adjustTop = true)
        addPinCornerHandle(Gravity.TOP or Gravity.END, adjustLeft = false, adjustTop = true)
        addPinCornerHandle(Gravity.BOTTOM or Gravity.START, adjustLeft = true, adjustTop = false)
        addPinCornerHandle(Gravity.BOTTOM or Gravity.END, adjustLeft = false, adjustTop = false)

        // ✕ 关闭按钮：28dp 小圆，平时隐藏，和角手柄一起出现
        // （在 handleLayer 里，往里 16dp 就落在内容右上角）。
        val closeBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(Color.WHITE)
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xCC1E1E1E.toInt())
                shape = android.graphics.drawable.GradientDrawable.OVAL
            }
            background = bg
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(16)
                marginEnd = dp(16)
            }
            setOnClickListener { closePin() }
            // v12.1：✕ 按压回缩。
            OverlayAnim.pressFeedback(this, 0.9f)
        }
        handleLayer.addView(closeBtn)
        pinCloseBtn = closeBtn

        // 内容上的手势：单指拖动移位、点按开关手柄、双击关闭、双指捏合缩放
        // v12.0：捏合彻底重建——捏合中只改 content 的 scaleX/scaleY
        // （硬件变换），窗口早已按 240dp 垫边撑大，图放 2 倍都碰不到
        // 窗口边；松手才 commitPinTransform 真正改尺寸。旧版 v11 的毛病：
        // 窗口还是紧包内容，捏的过程中图一放大就被窗口边裁掉（松手才
        // 改大），看着就是“卡在边上”。
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    // v12.2：捏合开始时如果单指拖动正扩着窗（全屏），先把拖动
                    // 提交收回（位置落袋、窗口缩回），再按捏合的 240dp 垫边
                    // 展开——两套扩窗状态不能叠在一起算（commitPinTransform
                    // 不算 root 的 translation，叠着算图会跳）。
                    if (dragExpanded) {
                        params.x = root.translationX.toInt()
                            .coerceIn(-(pinContentW - dp(64)), screenWidthPx() - dp(64))
                        params.y = root.translationY.toInt()
                            .coerceIn(-(pinContentH - dp(64)), screenHeightPx() - dp(64))
                        root.translationX = 0f
                        root.translationY = 0f
                        dragExpanded = false
                        layoutPinWindow()
                    }
                    // 以捏合焦点为轴心缩放，视觉上跟手。
                    content.pivotX = detector.focusX
                    content.pivotY = detector.focusY
                    expandForGesture()
                    // v12.1：捏合“抬起”。
                    pinLift()
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    pinZoom = (pinZoom * detector.scaleFactor).coerceIn(0.5f, 4f)
                    content.scaleX = pinZoom
                    content.scaleY = pinZoom
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    // v12.1：松手弹簧落回。
                    pinSettle()
                    commitPinTransform(pinZoom, content.pivotX, content.pivotY)
                }
            }
        )
        var downRawX = 0f
        var downRawY = 0f
        var downParamsX = 0
        var downParamsY = 0
        var downTime = 0L
        var moved = false
        var lastTapUp = 0L
        var pendingSingleTap: Runnable? = null
        content.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    downParamsX = params.x
                    downParamsY = params.y
                    downTime = System.currentTimeMillis()
                    moved = false
                    dragExpanded = false
                    // v12.0：拖动时开硬件层，GPU 变换跟手（见 MOVE）。
                    root.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (abs(dx) > dp(10) || abs(dy) > dp(10)) moved = true
                    if (moved) {
                        // v12.2：裁剪根因——旧版窗口只比内容大 24dp 垫边，
                        // 单指拖动只改 root 的 translation，内容一移出窗口边
                        // 就被裁，松手提交位置才恢复（240dp 垫边只在捏合/
                        // 角拖时才撑开，单指拖动没份）。修法和剪贴板拖动条
                        // 一样：第一次真正移动时把窗口扩成全屏透明，
                        // translation 改成屏坐标，内容随便移都碰不到窗口边；
                        // 松手再缩回（layoutPinWindow）。抬起缩放随玻璃一起
                        // 删了（捏合/角拖的 pinLift 还在，那两处窗口对称，
                        // 轴心就是内容中心，不会移位）。
                        if (!dragExpanded) {
                            params.x = 0
                            params.y = 0
                            params.width = screenWidthPx()
                            params.height = screenHeightPx()
                            try {
                                windowManager.updateViewLayout(root, params)
                                dragExpanded = true
                                root.translationX = downParamsX.toFloat()
                                root.translationY = downParamsY.toFloat()
                            } catch (_: Exception) {
                                // 扩窗失败：回退旧参数，继续用相对平移
                                // （会裁边，但不丢图）。
                                params.x = downParamsX
                                params.y = downParamsY
                                params.width = pinContentW + pinPad * 2
                                params.height = pinContentH + pinPad * 2
                            }
                        }
                        if (dragExpanded) {
                            root.translationX = downParamsX + dx
                            root.translationY = downParamsY + dy
                        } else {
                            root.translationX = dx
                            root.translationY = dy
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    root.setLayerType(View.LAYER_TYPE_NONE, null)
                    if (moved) {
                        if (dragExpanded) {
                            // translation 现在是屏坐标：直接提交，窗口缩回
                            // 内容 + 24dp 垫边（layoutPinWindow）。
                            params.x = root.translationX.toInt()
                                .coerceIn(-(pinContentW - dp(64)), screenWidthPx() - dp(64))
                            params.y = root.translationY.toInt()
                                .coerceIn(-(pinContentH - dp(64)), screenHeightPx() - dp(64))
                            root.translationX = 0f
                            root.translationY = 0f
                            dragExpanded = false
                            layoutPinWindow()
                        } else {
                            params.x = (downParamsX + root.translationX).toInt()
                            params.y = (downParamsY + root.translationY).toInt()
                            root.translationX = 0f
                            root.translationY = 0f
                            try {
                                windowManager.updateViewLayout(root, params)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (!moved && System.currentTimeMillis() - downTime < 200) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapUp < 300) {
                            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                            pendingSingleTap = null
                            lastTapUp = 0L
                            closePin()
                        } else {
                            lastTapUp = now
                            val r = Runnable {
                                pendingSingleTap = null
                                togglePinSelection()
                            }
                            pendingSingleTap = r
                            mainHandler.postDelayed(r, 300)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    root.setLayerType(View.LAYER_TYPE_NONE, null)
                    if (dragExpanded) {
                        // 手势被抢走：位置不提交，按原位置缩回窗口。
                        params.x = downParamsX
                        params.y = downParamsY
                        dragExpanded = false
                        layoutPinWindow()
                    }
                    root.translationX = 0f
                    root.translationY = 0f
                    true
                }
                else -> true
            }
        }

        try {
            windowManager.addView(root, params)
            pinView = root
            pinParams = params
            pinContent = content
            animateAppear(root)
            if (showToast) {
                Toast.makeText(this, "已钉住，点一下显示手柄，双击关闭", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
        }
    }

    /** 点一下内容：显示/隐藏角手柄 + ✕（v12.0：手柄和 ✕ 都在
     * handleLayer 里，开关只改这一层的显隐）。 */
    private fun togglePinSelection() {
        pinSelected = !pinSelected
        pinHandleLayer?.visibility = if (pinSelected) View.VISIBLE else View.GONE
    }

    private fun closePin() {
        pinView?.let { safeRemoveView(it) }
        pinView = null
        pinParams = null
        pinContent = null
        pinCloseBtn = null
        pinHandleLayer = null
        pinHandles.clear()
        pinSelected = false
        pinZoom = 1f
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
        /** v7.0：框变了就通知外面（底栏要跟着框走）。 */
        var onRectChanged: ((RectF?) -> Unit)? = null
        /** v7.0：开始画一个新框（框外按下）——外面用它清除底栏的手动位置，重新跟框。 */
        var onNewRectStarted: (() -> Unit)? = null
        /** v7.0：已经吸附上的边（位掩码，和 resizeEdge 同一套：1 左 2 右 4 上 8 下）。
         * 只有新吸附上某条边时才震一下，拖着贴边滑不会一直震。 */
        private var snappedEdges = 0
        /** v8.0：拖动中吸附阈值 12dp → 6dp（用户说 12dp 还是太大，吸住难拖开）。 */
        private val snapDragPx: Float get() = 6f * resources.displayMetrics.density
        /** v8.0：松手时吸附阈值 24dp → 12dp。 */
        private val snapUpPx: Float get() = 12f * resources.displayMetrics.density
        /** v8.0：脱开吸附要的距离——吸住后，手指累计挪开超过 20dp 才松开。 */
        private val snapBreakAwayPx: Float get() = 20f * resources.displayMetrics.density
        /** v8.0：已吸附并锁住的边（位掩码：1 左 2 右 4 上 8 下）。锁住期间这条边
         * 固定在边上不动，直到手指累计挪开 >20dp 才释放——旧版每次 MOVE 都
         * 重新按阈值吸，手指单次位移 <12dp 就永远脱不开，慢拖永远粘住。 */
        private var snapLatched = 0
        /** v8.0：刚脱开吸附的边（位掩码）。脱开后这条边暂时不吸，直到手指
         * 完全离开吸附区（距边 > 拖动阈值 6dp）再重新进入才可再吸。 */
        private var snapDisarmed = 0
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

        /** v12.1：正抓着框/边（触摸反馈用——边加粗、手柄变大）。 */
        private var grabbed = false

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
            // v12.1：抓着框时边加粗、手柄变大一圈（触摸反馈）。
            borderPaint.strokeWidth =
                (if (grabbed) 4f else 3f) * resources.displayMetrics.density
            canvas.drawRect(r, borderPaint)
            // 四个角的小白方块，提示这里能拖着改大小（抓着时变大一圈）
            val h = (if (grabbed) 13f else 10f) * resources.displayMetrics.density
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
            snappedEdges = 0
            snapLatched = 0
            snapDisarmed = 0
            invalidate()
            onRectChanged?.invoke(null)
        }

        /** v7.0：编辑完回来直接选满整张图，点“复制”就能拷走。 */
        fun selectFullRect() {
            if (imgRect.width() <= 0f) return
            rect = RectF(imgRect)
            snappedEdges = 0
            snapLatched = 0
            snapDisarmed = 0
            invalidate()
            onRectChanged?.invoke(RectF(rect!!))
        }

        /**
         * v8.0 边缘吸附（带滞后 hysteresis）：把一个值吸到图片（真屏模式就是
         * 屏幕）的边上，只吸离得近的那条边。拖动中阈值 6dp，松手时 12dp。
         * 吸住后锁住（snapLatched）：这条边固定在边上不动，直到手指累计挪开
         * 超过 20dp 才释放；释放后解除吸附（snapDisarmed），直到手指完全离开
         * 吸附区（距边 >6dp）再重新进入才可再吸。返回吸完的值和吸上的边掩码
         * （0 = 没吸上；1 左 2 右 4 上 8 下——直接用最终位，不再是轴内编号）。
         */
        private fun snapEdge(v: Float, edgePos: Float, bit: Int, threshold: Float): Pair<Float, Int> {
            if (snapLatched and bit != 0) {
                // 已锁住：手指累计挪开 >20dp 才松开，松开后解除吸附
                return if (kotlin.math.abs(v - edgePos) > snapBreakAwayPx) {
                    snapLatched = snapLatched and bit.inv()
                    snapDisarmed = snapDisarmed or bit
                    v to 0
                } else {
                    edgePos to bit
                }
            }
            if (snapDisarmed and bit != 0) {
                // 已解除：手指完全离开吸附区才重新武装；这一帧不吸
                if (kotlin.math.abs(v - edgePos) > snapDragPx) {
                    snapDisarmed = snapDisarmed and bit.inv()
                }
                return v to 0
            }
            return if (kotlin.math.abs(v - edgePos) <= threshold) {
                snapLatched = snapLatched or bit
                edgePos to bit
            } else {
                v to 0
            }
        }

        private fun snapValue(v: Float, lo: Float, hi: Float, threshold: Float, bitLo: Int, bitHi: Int): Pair<Float, Int> {
            val (vLo, sLo) = snapEdge(v, lo, bitLo, threshold)
            if (sLo != 0) return vLo to sLo
            return snapEdge(v, hi, bitHi, threshold)
        }

        /** 新吸上的边震一下（只有从“没吸上”变“吸上”时才震）。 */
        private fun tickNewSnaps(newSnapped: Int) {
            val gained = newSnapped and snappedEdges.inv()
            if (gained != 0) {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
            snappedEdges = newSnapped
        }

        /** 当前框（view 坐标）。真屏模式下这就是屏幕坐标，截图模式下要再换算。 */
        fun viewRect(): RectF? = rect?.let { RectF(it) }

        /**
         * v5.0：当前框的屏幕坐标 = view 坐标 + view 在屏上的位置。
         * 真屏模式下裁剪必须用它，不能直接用 viewRect()——v4 直接把
         * view 坐标当位图坐标用，窗口一旦被系统往下错一位（状态栏
         * 那一下），裁出来的图就跟着错一位。窗口纠正到位时它和
         * viewRect() 是一样的；纠不回来时它至少保证裁的位置是对的。
         */
        fun screenRect(): RectF? {
            val r = rect ?: return null
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            return RectF(r.left + loc[0], r.top + loc[1], r.right + loc[0], r.bottom + loc[1])
        }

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

        /** v12.1：把 view 坐标的任意矩形换算成原图里的像素区域（截图模式；
         * 真屏模式返回 null）。裁剪条磨砂用：条在屏上的位置 → 图里的位置。 */
        fun viewRectToBitmapRect(r: RectF): Rect? {
            val bmp = bitmap ?: return null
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
                    // v8.0：新一笔手势开始，上一笔的吸附锁住/解除状态清零，
                    // 不然上一笔脱开的边这一笔一开始就不吸。
                    snapLatched = 0
                    snapDisarmed = 0
                    snappedEdges = 0
                    val current = rect
                    if (current == null) {
                        dragMode = 0
                        rect = RectF(event.x, event.y, event.x, event.y)
                        onNewRectStarted?.invoke()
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
                        if (dragMode == 0) {
                            rect = RectF(event.x, event.y, event.x, event.y)
                            onNewRectStarted?.invoke()
                        }
                    }
                    // v12.1：抓着框/边时手柄变大、边加粗（见 onDraw）。
                    grabbed = dragMode != 0
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val current = rect ?: return true
                    // v8.0 边缘吸附（拖动中 6dp + 滞后）：只吸正在动的那条边；
                    // 吸住后锁住，手指累计挪开 >20dp 才松开，松开后须完全离开
                    // 吸附区再重新进入才可再吸。
                    var snapped = 0
                    when (dragMode) {
                        0 -> {
                            // 新建：正在拖的那个角吸到边上
                            var ex = event.x
                            var ey = event.y
                            val (sx, sEdgeX) = snapValue(ex, imgRect.left, imgRect.right, snapDragPx, 1, 2)
                            val (sy, sEdgeY) = snapValue(ey, imgRect.top, imgRect.bottom, snapDragPx, 4, 8)
                            ex = sx
                            ey = sy
                            // v8.0：snapValue 现在直接返回最终位掩码（x: 1/2，y: 4/8）
                            snapped = snapped or sEdgeX or sEdgeY
                            rect = RectF(
                                min(startX, ex), min(startY, ey),
                                max(startX, ex), max(startY, ey)
                            )
                        }
                        1 -> {
                            // 整体移动：整框平移，靠近哪条边就吸哪条边（对边不动）
                            val dx = event.x - startX
                            val dy = event.y - startY
                            var r = RectF(
                                startRect.left + dx, startRect.top + dy,
                                startRect.right + dx, startRect.bottom + dy
                            )
                            val (nl, lSnap) = snapValue(r.left, imgRect.left, imgRect.right, snapDragPx, 1, 2)
                            if (lSnap == 1) {
                                r.offset(nl - r.left, 0f)
                                snapped = snapped or 1
                            } else {
                                val (nr, rSnap) = snapValue(r.right, imgRect.left, imgRect.right, snapDragPx, 1, 2)
                                if (rSnap == 2) {
                                    r.offset(nr - r.right, 0f)
                                    snapped = snapped or 2
                                }
                            }
                            val (nt, tSnap) = snapValue(r.top, imgRect.top, imgRect.bottom, snapDragPx, 4, 8)
                            if (tSnap == 4) {
                                r.offset(0f, nt - r.top)
                                snapped = snapped or 4
                            } else {
                                val (nb, bSnap) = snapValue(r.bottom, imgRect.top, imgRect.bottom, snapDragPx, 4, 8)
                                if (bSnap == 8) {
                                    r.offset(0f, nb - r.bottom)
                                    snapped = snapped or 8
                                }
                            }
                            rect = r
                            // v8.0：吸附的轴不更新起点——起点留在吸住那一刻，
                            // dx/dy 从那里累计，手指累计挪开 >20dp 时 break-away
                            // 才能算出来。旧版每帧都更新起点，每帧位移都很小，
                            // 锁住的边永远等不到 20dp，永远脱不开。
                            if (snapped and 3 == 0) {
                                startX = event.x
                                startRect.left = rect!!.left
                                startRect.right = rect!!.right
                            }
                            if (snapped and 12 == 0) {
                                startY = event.y
                                startRect.top = rect!!.top
                                startRect.bottom = rect!!.bottom
                            }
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
                            if (r - l > 20 && b - t > 20) {
                                // 只吸正在改的那几条边；吸完框还得有 20px 以上，
                                // 不然这条边不吸（避免框被吸没）。
                                if (resizeEdge and 1 != 0) {
                                    val (v, s) = snapValue(l, imgRect.left, imgRect.right, snapDragPx, 1, 2)
                                    if (s == 1 && r - v > 20) {
                                        l = v
                                        snapped = snapped or 1
                                    }
                                }
                                if (resizeEdge and 2 != 0) {
                                    val (v, s) = snapValue(r, imgRect.left, imgRect.right, snapDragPx, 1, 2)
                                    if (s == 2 && v - l > 20) {
                                        r = v
                                        snapped = snapped or 2
                                    }
                                }
                                if (resizeEdge and 4 != 0) {
                                    val (v, s) = snapValue(t, imgRect.top, imgRect.bottom, snapDragPx, 4, 8)
                                    if (s == 4 && b - v > 20) {
                                        t = v
                                        snapped = snapped or 4
                                    }
                                }
                                if (resizeEdge and 8 != 0) {
                                    val (v, s) = snapValue(b, imgRect.top, imgRect.bottom, snapDragPx, 4, 8)
                                    if (s == 8 && v - t > 20) {
                                        b = v
                                        snapped = snapped or 8
                                    }
                                }
                                rect = RectF(l, t, r, b)
                            }
                        }
                    }
                    tickNewSnaps(snapped)
                    // 框不能拖出图片范围
                    rect?.let {
                        it.left = it.left.coerceIn(imgRect.left, imgRect.right)
                        it.top = it.top.coerceIn(imgRect.top, imgRect.bottom)
                        it.right = it.right.coerceIn(imgRect.left, imgRect.right)
                        it.bottom = it.bottom.coerceIn(imgRect.top, imgRect.bottom)
                    }
                    invalidate()
                    onRectChanged?.invoke(rect?.let { RectF(it) })
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    // v12.1：松手，手柄恢复正常大小。
                    if (grabbed) {
                        grabbed = false
                        invalidate()
                    }
                    // v8.0 松手再吸一次（12dp）：四条边各看各的，只吸真正贴上的边，
                    // 吸上的震一下；没贴上的边不动（避免框被吸没）。
                    // 锁住的边继续贴着，刚脱开的边不吸（snapValue 里有滞后逻辑）。
                    val r = rect
                    if (r != null) {
                        var snapped = 0
                        val (l, ls) = snapValue(r.left, imgRect.left, imgRect.right, snapUpPx, 1, 2)
                        if (ls == 1 && r.right - l > 20) {
                            r.left = l
                            snapped = snapped or 1
                        }
                        val (rr, rs) = snapValue(r.right, imgRect.left, imgRect.right, snapUpPx, 1, 2)
                        if (rs == 2 && rr - r.left > 20) {
                            r.right = rr
                            snapped = snapped or 2
                        }
                        val (t, ts) = snapValue(r.top, imgRect.top, imgRect.bottom, snapUpPx, 4, 8)
                        if (ts == 4 && r.bottom - t > 20) {
                            r.top = t
                            snapped = snapped or 4
                        }
                        val (b, bs) = snapValue(r.bottom, imgRect.top, imgRect.bottom, snapUpPx, 4, 8)
                        if (bs == 8 && b - r.top > 20) {
                            r.bottom = b
                            snapped = snapped or 8
                        }
                        if (snapped != 0) {
                            tickNewSnaps(snapped)
                            invalidate()
                            onRectChanged?.invoke(RectF(r))
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // v12.1：手势被抢走，手柄恢复正常大小。
                    grabbed = false
                    invalidate()
                    return true
                }
            }
            return true
        }
    }

    /** 截屏位图的宽 ÷ 裁剪 view 的宽（view 是物理像素，正常是 1，
     * 屏幕密度/截图尺寸有出入时也按这个比例换算，不会裁错位置）。 */
    private fun bitmapScale(file: File, view: View): Float {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth > 0 && view.width > 0) opts.outWidth.toFloat() / view.width else 1f
        } catch (_: Exception) {
            1f
        }
    }

    /**
     * 统一裁剪入口。file == null：直接在真屏上画框（确认时再截屏）；
     * file != null：截图铺底裁剪。点“复制”才截+裁+复制，之前只改框。
     *
     * v4.0：
     * - 窗口全屏盖到状态栏：显式用整屏宽高 + FLAG_LAYOUT_INSET_DECOR，
     *   不再靠 MATCH_PARENT（系统会对 overlay 窗口做 inset，
     *   之前顶部状态栏那一块框选不到）；框的 top 允许到 0。
     * - 顶部提示文字删掉（挡视线，用户已经知道怎么画框）。
     * - 底栏 5 个小圆角药丸按钮：编辑 / OCR / 钉住 / 复制 / 取消
     *   （v9.0：26dp 高、11sp、12dp 圆角，整条约 34dp 高；取消在最右）。
     *   复制/钉住/OCR 执行完自己关掉，不用再点取消。
     *
     * v5.0（用户实测：框顶到不了状态栏、底栏被盖住一半）：
     * - v4 的参数在真机上没生效：窗口被系统往下错了一截。
     *   本版窗口改用物理屏尺寸 + FLAG_LAYOUT_NO_LIMITS，
     *   加完窗口后实测位置、偏了就把 y 补回来（自纠正）；
     *   底栏留出导航栏高度 + 16dp，探出屏底也现场再加；
     *   真屏裁剪用屏幕坐标 + 位图比例换算，不再直接拿 view 坐标当位图坐标。
     *
     * v7.0：
     * - 底栏不再固定在屏幕底部（用户说挡操作）：改成跟着框走——
     *   框下面有地方就贴在框下 12dp，没地方就贴在框上 12dp；
     *   框一动它就跟；按住底栏空白处还能上下拖着挪位置（松手停哪是哪，
     *   下次画新框时再重新跟框）。
     * - 按钮改小：32dp 高、11sp（pillButton 已改）。
     * - “识别文字”改名“OCR”；“重选”改成“编辑”（见 openEditorForCurrentRect：
     *   文字 / 马赛克 / 涂鸦 / 箭头 / 形状，编完回裁剪流程再复制）。
     * - 框的边缘吸附在 UnifiedCropView 里：拖动中 12dp、松手 24dp。
     * - preselectFull = 编辑完回来：直接选满整张图，点“复制”就能拷走。
     */
    fun showCropOverlay(file: File?, preselectFull: Boolean = false) {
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
                // v9.0：再缩短——内边距 6dp/4dp（v8 是 8dp/6dp），按钮 26dp，
                // 整条约 34dp 高。顺序也改了：取消从最左挪到最右（右手顺手），
                // 最终顺序：编辑 / OCR / 钉住 / 复制 / 取消。
                // v8.0：紧凑圆角矩形工具条——按内容宽（不再满宽）、单个
                // GradientDrawable 圆角背景（16dp，深色玻璃 0xCC1E1E1E），
                // 不再是图二那条满宽灰色长条。仍跟着框走、可拖。
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    // v12.2：玻璃已删——只有磨砂 + 纯色底（见 GlassKit），投影也不要了。
                    background = GlassKit.panelBackground(
                        this@SnapAccessibilityService, 16
                    )
                }
                fun barButton(label: String, primary: Boolean = false, action: () -> Unit) {
                    bar.addView(pillButton(label, action, primary))
                }
                // v9.0：复制本来就在两种模式里（同一条 bar，liveMode 只在
                // 动作内部走不同分支）——直接画框和截图裁剪都有复制格，
                // 之前没缺过；用户觉得它难找是因为它在最右又被取消挤着，
                // 这次取消挪到最右之后，复制在取消左边，更显眼。
                // v7.0：“重选”改成“编辑”——在当前框的图上加文字 / 马赛克 /
                // 涂鸦 / 箭头 / 形状（见 openEditorForCurrentRect）。
                barButton("编辑") { openEditorForCurrentRect(liveMode, file, cropView, root) }
                barButton("OCR") {
                    // v12.1：记下条在屏上的位置，OCR 面板从条的位置升起来。
                    val barLoc = IntArray(2)
                    bar.getLocationOnScreen(barLoc)
                    val barRect = Rect(
                        barLoc[0], barLoc[1],
                        barLoc[0] + bar.width, barLoc[1] + bar.height
                    )
                    // v9.0：OCR 面板打开后裁剪 overlay 自己关掉（用户说
                    // 每次操作完都要多点一下取消）。识别失败时不关，留着重调框。
                    // v8 之前是“识别面板关掉后裁剪 overlay 还在，可以继续调框”，
                    // v9 改成执行完就关。
                    if (liveMode) {
                        // 先截一张干净的（悬浮层都藏起来），再按框裁出来识别。
                        captureScreenshotHidden(excludeFromRestore = root) { shot ->
                            root.visibility = View.VISIBLE
                            if (shot == null) {
                                Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                                return@captureScreenshotHidden
                            }
                            // v5.0：用屏幕坐标裁（不是 view 坐标），再按位图/view
                            // 的比例换算——窗口被系统错位时 view 坐标会偏，屏幕
                            // 坐标才是截出来的整屏位图的坐标。
                            val sr = cropView.screenRect()
                            val s = bitmapScale(shot, cropView)
                            val target = if (sr != null && sr.width() >= 10 && sr.height() >= 10) {
                                ScreenshotHelper.cropBitmap(
                                    shot, (sr.left * s).toInt(), (sr.top * s).toInt(),
                                    (sr.width() * s).toInt(), (sr.height() * s).toInt()
                                )
                            } else {
                                BitmapFactory.decodeFile(shot.absolutePath)
                            }
                            shot.delete()
                            if (target != null) {
                                showOcrResultBitmap(target, originRect = barRect)
                                closeCropOverlay()
                            } else Toast.makeText(this, "识别失败", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val br = cropView.bitmapRect()
                        val target = if (br != null) {
                            ScreenshotHelper.cropBitmap(file!!, br.left, br.top, br.width(), br.height())
                        } else {
                            BitmapFactory.decodeFile(file!!.absolutePath)
                        }
                        if (target != null) {
                            showOcrResultBitmap(target, originRect = barRect)
                            closeCropOverlay()
                        } else {
                            Toast.makeText(this, "识别失败", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                barButton("钉住") {
                    val r = cropView.viewRect()
                    if (liveMode) {
                        if (r == null || r.width() < 10 || r.height() < 10) {
                            Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                            return@barButton
                        }
                        captureScreenshotHidden(excludeFromRestore = root) { shot ->
                            if (shot == null) {
                                Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                                closeCropOverlay()
                                return@captureScreenshotHidden
                            }
                            // v5.0：屏幕坐标 + 比例换算（同“识别文字”）。
                            val sr = cropView.screenRect()
                            val s = bitmapScale(shot, cropView)
                            val cropped = if (sr != null) {
                                ScreenshotHelper.cropBitmap(
                                    shot, (sr.left * s).toInt(), (sr.top * s).toInt(),
                                    (sr.width() * s).toInt(), (sr.height() * s).toInt()
                                )
                            } else null
                            shot.delete()
                            if (cropped == null) {
                                Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                            } else {
                                val out = ScreenshotHelper.saveBitmapFile(this, cropped)
                                cropped.recycle()
                                if (out != null) pinImage(out)
                            }
                            closeCropOverlay()
                        }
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
                                    if (out != null) pinImage(out)
                                }
                                closeCropOverlay()
                            }
                        }.start()
                    }
                }
                // v10.0：区域选完点复制，只弹“已复制”（copyImageToClipboard
                // 自己会弹），不再出悬浮小窗——之前这里调 showFloatingThumbnail，
                // 用户说多此一举，已删（两处：真屏模式和截图模式）。全屏截屏
                // 的小窗不动（doScreenshotAndCopy / doScreenshotOnly 照旧）。
                barButton("复制", primary = true) {
                    val r = cropView.viewRect()
                    if (r == null || r.width() < 10 || r.height() < 10) {
                        Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                        return@barButton
                    }
                    // 确认复制给一下触觉反馈
                    bar.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    if (liveMode) {
                        // 截一张干净的（悬浮层都藏起来，包括这个裁剪 overlay
                        // 本身——它在 excludeFromRestore 里，拍完不恢复，
                        // 回调里直接关掉，不闪）。
                        captureScreenshotHidden(excludeFromRestore = root) { shot ->
                            if (shot == null) {
                                Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                            } else {
                                // v5.0：屏幕坐标 + 比例换算（同“识别文字”）。
                                val sr = cropView.screenRect()
                                val s = bitmapScale(shot, cropView)
                                val cropped = if (sr != null) {
                                    ScreenshotHelper.cropBitmap(
                                        shot,
                                        (sr.left * s).toInt(), (sr.top * s).toInt(),
                                        (sr.width() * s).toInt(), (sr.height() * s).toInt()
                                    )
                                } else null
                                if (cropped == null) {
                                    Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                                } else {
                                    val out = ScreenshotHelper.saveBitmapFile(this, cropped)
                                    cropped.recycle()
                                    if (out != null) {
                                        ScreenshotHelper.copyImageToClipboard(this, out)
                                    }
                                }
                                shot.delete()
                            }
                            closeCropOverlay()
                        }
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
                                    }
                                }
                                closeCropOverlay()
                            }
                        }.start()
                    }
                }
                // v9.0：取消挪到最右（右手顺手）。最终顺序：
                // 编辑 / OCR / 钉住 / 复制 / 取消。
                barButton("取消") { closeCropOverlay() }
                root.addView(cropView, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                // v7.0：底栏不再固定在屏幕底部——它跟着框走。框下面有地方
                // 就贴在框下 12dp，没地方就贴在框上 12dp；框一动它就跟。
                // 按住底栏空白处还能上下拖着挪位置（松手停哪是哪；下次画
                // 新框时再重新跟框）。底栏按在按钮上照样点按钮，不冲突。
                // v8.0：底栏按内容宽、水平居中（不再 MATCH_PARENT 满宽）。
                val barLp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }
                var manualBarY: Int? = null
                fun barHeightPx(): Int = if (bar.height > 0) bar.height else dp(34)
                // v12.1：裁剪条磨砂（截图模式）——条后面是截图里的画面，直接从
                // 内存里的位图取一块强磨砂，不用再截屏。条跟着框走、能手动拖，
                // 磨砂不能每动一帧就重算：防抖 150ms，停稳了再算一次。
                // 真屏模式没有位图，留半透明底。
                var cropBarFrostRunnable: Runnable? = null
                fun refreshCropBarFrost() {
                    val bmp = bitmap ?: return
                    cropBarFrostRunnable?.let { mainHandler.removeCallbacks(it) }
                    val r = Runnable {
                        val barLoc = IntArray(2)
                        val cropLoc = IntArray(2)
                        try {
                            bar.getLocationOnScreen(barLoc)
                            cropView.getLocationOnScreen(cropLoc)
                        } catch (_: Exception) {
                            return@Runnable
                        }
                        if (bar.width <= 0 || bar.height <= 0) return@Runnable
                        val viewRect = RectF(
                            (barLoc[0] - cropLoc[0]).toFloat(),
                            (barLoc[1] - cropLoc[1]).toFloat(),
                            (barLoc[0] - cropLoc[0] + bar.width).toFloat(),
                            (barLoc[1] - cropLoc[1] + bar.height).toFloat()
                        )
                        val bmpRect = cropView.viewRectToBitmapRect(viewRect) ?: return@Runnable
                        Thread {
                            val frost = try {
                                PanelBlur.frostFromBitmap(bmp, bmpRect)
                            } catch (_: Exception) {
                                null
                            }
                            mainHandler.post {
                                if (frost != null && cropOverlay != null) {
                                    bar.background =
                                        GlassKit.panelBackgroundWithFrost(this, 16, frost)
                                }
                            }
                        }.start()
                    }
                    cropBarFrostRunnable = r
                    mainHandler.postDelayed(r, 150)
                }
                fun positionCropBar(rect: RectF?) {
                    manualBarY?.let { y ->
                        barLp.topMargin = y.coerceIn(
                            0, max(0, realScreenHeightPx() - barHeightPx() - navigationBarHeightPx())
                        )
                        bar.layoutParams = barLp
                        refreshCropBarFrost()
                        return
                    }
                    val h = barHeightPx()
                    val screenH = realScreenHeightPx()
                    val navH = navigationBarHeightPx()
                    val top = if (rect == null) {
                        screenH - h - navH - dp(16)
                    } else {
                        val below = (rect.bottom + dp(12)).toInt()
                        val above = (rect.top - dp(12) - h).toInt()
                        when {
                            below + h <= screenH - navH - dp(8) -> below
                            above >= 0 -> above
                            else -> screenH - h - navH - dp(16)
                        }
                    }
                    barLp.topMargin = top.coerceIn(0, max(0, screenH - h))
                    bar.layoutParams = barLp
                    refreshCropBarFrost()
                }
                cropView.onRectChanged = { rect -> positionCropBar(rect) }
                cropView.onNewRectStarted = { manualBarY = null }
                var barDownY = 0f
                var barStartTop = 0
                var barDragging = false
                // 底栏本身可点：空白处按下就由它接管这次手势（不会漏到下面
                // 的 cropView 去画框）；点在按钮上时按钮先拿到事件，照样点按钮。
                bar.isClickable = true
                bar.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            barDownY = event.rawY
                            barStartTop = barLp.topMargin
                            barDragging = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dy = event.rawY - barDownY
                            if (!barDragging && abs(dy) > dp(6)) barDragging = true
                            if (barDragging) {
                                manualBarY = (barStartTop + dy).toInt().coerceIn(
                                    0,
                                    max(
                                        0,
                                        realScreenHeightPx() - barHeightPx() - navigationBarHeightPx()
                                    )
                                )
                                positionCropBar(cropView.viewRect())
                                true
                            } else false
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            barDragging
                        }
                        else -> false
                    }
                }
                root.addView(bar, barLp)
                // 全屏窗口：显式整屏尺寸 + 顶起 0,0，盖住状态栏那一块，
                // 框选范围才能到屏幕最顶上（y=0）。
                val params = fullScreenOverlayParams()
                try {
                    windowManager.addView(root, params)
                    cropOverlay = root
                    // 全屏 overlay 只淡入，不缩放（整屏缩放会很难看），220ms 和全套动效对齐。
                    root.alpha = 0f
                    root.animate().alpha(1f).setDuration(220).start()
                    // v7.0：30 秒自动移除已删（用户说容易误杀），裁剪只在用户
                    // 主动操作时关闭。
                    // v5.0 自纠正：加完窗口后实测它在屏上的真实位置。
                    // v4 在真机上窗口仍被系统往下错了一截（状态栏那一下），
                    // 框顶到不了状态栏、底栏被顶出屏外——光改参数不够，
                    // 这里实测 top：偏了就把 params.y 减回来；底栏要是还
                    // 探出屏底，就把它往上挪。两种错位都现场纠。
                    root.post {
                        try {
                            val loc = IntArray(2)
                            root.getLocationOnScreen(loc)
                            if (loc[1] != 0) {
                                params.y = params.y - loc[1]
                                windowManager.updateViewLayout(root, params)
                            }
                            // 底栏先按框的位置摆好（没框就放底部默认位置）
                            positionCropBar(cropView.viewRect())
                            // v12.1：底栏弹簧一下（根只淡入，条再弹一下，层次分开）。
                            OverlayAnim.springPop(bar, 0.9f)
                            val barLoc = IntArray(2)
                            bar.getLocationOnScreen(barLoc)
                            val overflow = barLoc[1] + bar.height -
                                (realScreenHeightPx() - dp(8))
                            if (overflow > 0) {
                                // 探出屏底：把底栏往上挪到屏内
                                barLp.topMargin = (barLp.topMargin - overflow)
                                    .coerceAtLeast(0)
                                bar.layoutParams = barLp
                                bar.requestLayout()
                            }
                            // v7.0：编辑完回来直接选满整张图，点“复制”就能拷走。
                            if (preselectFull) cropView.selectFullRect()
                        } catch (_: Exception) {
                        }
                    }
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

    // ---------- 图片编辑（v7.0：裁剪底栏“编辑”） ----------

    /**
     * v7.0：把当前框里的图裁出来，交给图片编辑器（文字 / 马赛克 / 涂鸦 /
     * 箭头 / 形状）。真屏模式先按框截一张干净的（和“复制”同一条路）；
     * 截图模式直接按框裁。编完点“完成”：编好的图回到裁剪流程
     * （showCropOverlay，整张图已选满），点“复制”就能拷走；
     * 点“取消”：直接回裁剪（真屏模式下把藏起来的裁剪 overlay 恢复显示）。
     */
    private fun openEditorForCurrentRect(
        liveMode: Boolean,
        file: File?,
        cropView: UnifiedCropView,
        cropRoot: View
    ) {
        val r = cropView.viewRect()
        if (r == null || r.width() < 10 || r.height() < 10) {
            Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
            return
        }
        fun openEditorOnBitmap(cropped: Bitmap?) {
            if (cropped == null) {
                Toast.makeText(this, "裁剪失败", Toast.LENGTH_SHORT).show()
                return
            }
            showImageEditor(
                cropped,
                onDone = { edited ->
                    val out = ScreenshotHelper.saveBitmapFile(this, edited)
                    edited.recycle()
                    if (out != null) {
                        showCropOverlay(out, preselectFull = true)
                    } else {
                        Toast.makeText(this, "保存失败", Toast.LENGTH_SHORT).show()
                    }
                },
                onCancel = {
                    // 真屏模式：裁剪 overlay 在截屏时被藏起来且不恢复，
                    // 取消编辑就把它恢复显示，回到裁剪继续调框。
                    if (liveMode) cropRoot.visibility = View.VISIBLE
                }
            )
        }
        if (liveMode) {
            // v11.0：点 编辑 迟钝的根因——截屏后 cropBitmap（几百毫秒的
            // 大图解码 + 裁剪）直接跑在主线程的 captureScreenshotHidden
            // 回调里，主线程被占住，编辑器半天打不开（截图模式那支早就
            // 在 Thread 里裁了，只有真屏模式还留在主线程）。修法：先弹
            // 一句“正在打开编辑器…”，裁剪挪到后台线程，裁完再开编辑器。
            Toast.makeText(this, "正在打开编辑器…", Toast.LENGTH_SHORT).show()
            captureScreenshotHidden(excludeFromRestore = cropRoot) { shot ->
                if (shot == null) {
                    Toast.makeText(this, "截屏失败，请检查 root", Toast.LENGTH_SHORT).show()
                    return@captureScreenshotHidden
                }
                val sr = cropView.screenRect()
                val s = bitmapScale(shot, cropView)
                Thread {
                    val cropped = if (sr != null) {
                        ScreenshotHelper.cropBitmap(
                            shot, (sr.left * s).toInt(), (sr.top * s).toInt(),
                            (sr.width() * s).toInt(), (sr.height() * s).toInt()
                        )
                    } else null
                    shot.delete()
                    mainHandler.post { openEditorOnBitmap(cropped) }
                }.start()
            }
        } else {
            val br = cropView.bitmapRect()
            if (br == null) {
                Toast.makeText(this, "先拖出一个框", Toast.LENGTH_SHORT).show()
                return
            }
            Thread {
                val cropped = ScreenshotHelper.cropBitmap(
                    file!!, br.left, br.top, br.width(), br.height()
                )
                mainHandler.post { openEditorOnBitmap(cropped) }
            }.start()
        }
    }

    /** v7.0：图片编辑器 overlay（全屏）。工具栏两排：第一排是工具
     * （文字 / 马赛克 / 涂鸦 / 箭头 / 形状）+ 撤销 + 红色 ✕ 退出；
     * 第二排是 6 个颜色、粗细（细/中/粗）和完成。
     * v9.0：按钮 28dp、工具栏内边距收紧、✕ 在第一排最右（点一下丢弃
     * 编辑回裁剪）；马赛克效果只剩像素 / 高斯模糊。
     * 文字用 AlertDialog（TYPE_APPLICATION_OVERLAY 窗口）输，点画布
     * 就落在那个位置。 */
    private var editorOverlay: View? = null
    /** v11.0：编辑器的关闭动画进行中（防重复关）。 */
    private fun showImageEditor(
        source: Bitmap,
        onDone: (Bitmap) -> Unit,
        onCancel: () -> Unit,
        /** v12.1：从哪个矩形长出来（小图点图片进编辑器时传小图的位置/大小，
         * 没有就淡入；裁剪“编辑”进来时不传）。 */
        originRect: Rect? = null
    ) {
        closeImageEditor()
        val editorView = ImageEditorView(this, source)
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            // v11.0：编辑器里点下面 App 也会被点到——根布局没设 clickable，
            // 加上窗口是 FLAG_NOT_TOUCH_MODAL，没被子 view 吃掉的触摸
            // 全漏到下面的 App 去了。修法：根布局自己吞掉所有触摸
            // （clickable + 触摸监听返回 true）。子 view（画布、工具栏）
            // 先拿到事件，只有漏到根布局的才被吞，不影响正常操作。
            isClickable = true
            setOnTouchListener { _, _ -> true }
        }
        // v10.0：工具栏挪到画布下面（底部，拇指够得着），上面只剩圆角
        // 顶边——v9 的顶栏又丑又够不着，✕ 还被顶出屏（图三）。底部工具栏
        // 上边两个角 16dp 圆角，像一张底板托着画布。
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // v12.2：玻璃已删——只有纯色底（见 GlassKit），上边 16dp 圆角，投影不要了。
            background = GlassKit.panelBackground(
                this@SnapAccessibilityService, 16,
                cornerRadii = floatArrayOf(
                    dp(16).toFloat(), dp(16).toFloat(),
                    dp(16).toFloat(), dp(16).toFloat(),
                    0f, 0f, 0f, 0f
                )
            )
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        // ---- 第一排：6 个工具（v12.2：撤销挪到第二排最右边，这里只剩
        // 6 个工具；按钮按权重均分整行宽，不再包 HorizontalScrollView，
        // 再窄的屏也不用横滑。退出 ✕ 仍是画布右上角固定的浮动 ✕。）
        // shapeRow / textSizeRow / mosaicRow / blurRow / cornerRow 在下面才建，
        // 但工具按钮点一下就要切它们的显隐，所以先声明、后赋值（lateinit）。
        lateinit var shapeRow: LinearLayout
        lateinit var textSizeRow: LinearLayout
        lateinit var mosaicRow: LinearLayout
        lateinit var blurRow: LinearLayout
        lateinit var cornerRow: LinearLayout
        val toolRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val toolButtons = mutableMapOf<ImageEditorView.Tool, Button>()
        // v11.0：两条新滑杆的显隐跟工具走——模糊程度只在“马赛克 +
        // 高斯模糊”时露面，矩形圆角只在“形状 + 矩形”时露面。
        fun refreshShapeRows() {
            if (editorView.tool == ImageEditorView.Tool.MOSAIC &&
                editorView.mosaicEffect == ImageEditorView.MosaicEffect.GAUSSIAN) {
                OverlayAnim.showRowFade(blurRow)
            } else blurRow.visibility = View.GONE
            if (editorView.tool == ImageEditorView.Tool.SHAPE &&
                editorView.shapeKind == ImageEditorView.ShapeKind.RECT) {
                OverlayAnim.showRowFade(cornerRow)
            } else cornerRow.visibility = View.GONE
        }
        fun toolBtn(tool: ImageEditorView.Tool, label: String): Button {
            val btn = toolBarButton(label) {
                editorView.tool = tool
                toolButtons.forEach { (t, b) -> styleToolButton(b, t == tool) }
                // v12.1：工具行切换淡入（出现淡入、隐藏直接没，不播淡出）。
                if (tool == ImageEditorView.Tool.SHAPE) OverlayAnim.showRowFade(shapeRow)
                else shapeRow.visibility = View.GONE
                if (tool == ImageEditorView.Tool.TEXT) OverlayAnim.showRowFade(textSizeRow)
                else textSizeRow.visibility = View.GONE
                if (tool == ImageEditorView.Tool.MOSAIC) OverlayAnim.showRowFade(mosaicRow)
                else mosaicRow.visibility = View.GONE
                refreshShapeRows()
            }
            // v12.2：6 个工具按权重均分行宽（不再固定 52dp），窄屏也不溢出、不横滑。
            btn.layoutParams = LinearLayout.LayoutParams(0, dp(28)).apply {
                weight = 1f
                marginEnd = dp(4)
            }
            toolButtons[tool] = btn
            toolRow.addView(btn)
            return btn
        }
        toolBtn(ImageEditorView.Tool.TEXT, "文字")
        toolBtn(ImageEditorView.Tool.MOSAIC, "马赛克")
        toolBtn(ImageEditorView.Tool.DOODLE, "涂鸦")
        toolBtn(ImageEditorView.Tool.ARROW, "箭头")
        toolBtn(ImageEditorView.Tool.SHAPE, "形状")
        // v12.0：高亮是选框聚光（用户纠正：不是荧光笔）——框内原亮度、
        // 框外变暗（见 ImageEditorView.Tool.HIGHLIGHT）。
        toolBtn(ImageEditorView.Tool.HIGHLIGHT, "高亮")
        styleToolButton(toolButtons[ImageEditorView.Tool.DOODLE]!!, true)
        // 最后一个工具按钮不留右间距，和下面两排的右缘对齐。
        (toolButtons[ImageEditorView.Tool.HIGHLIGHT]!!.layoutParams
            as LinearLayout.LayoutParams).marginEnd = 0
        toolbar.addView(toolRow)
        // ---- 第二排：颜色 + 粗细 + 撤销（最右边；v10.0：完成挪到最底下的
        // 固定动作行，这里只剩颜色和粗细；粗细按钮 44dp 宽）----
        val optRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        val colors = listOf(
            0xFFFFFFFF.toInt() to "白", 0xFF000000.toInt() to "黑",
            0xFFFF5252.toInt() to "红", 0xFFFFD740.toInt() to "黄",
            0xFF69F0AE.toInt() to "绿", 0xFF448AFF.toInt() to "蓝"
        )
        val swatches = mutableListOf<View>()
        for ((color, _) in colors) {
            val swatch = View(this).apply {
                val bg = android.graphics.drawable.GradientDrawable().apply {
                    setColor(color)
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setStroke(dp(2), 0xFFFFFFFF.toInt())
                }
                background = bg
                // v9.0：色块 24dp → 20dp，间距 4dp 不变
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                    marginEnd = dp(4)
                }
                alpha = if (color == editorView.strokeColor) 1f else 0.45f
                setOnClickListener {
                    editorView.strokeColor = color
                    swatches.forEachIndexed { i, v ->
                        v.alpha = if (colors[i].first == color) 1f else 0.45f
                    }
                }
            }
            swatches.add(swatch)
            optRow.addView(swatch)
        }
        val widths = listOf(4f to "细", 8f to "中", 14f to "粗")
        val widthBtns = mutableListOf<Button>()
        for ((w, label) in widths) {
            val btn = toolBarButton(label, widthDp = 44) {
                editorView.strokeWidthDp = w
                widthBtns.forEachIndexed { i, b ->
                    styleToolButton(b, widths[i].first == w)
                }
            }
            widthBtns.add(btn)
            optRow.addView(btn)
        }
        styleToolButton(widthBtns[1], true)
        // v12.2：撤销放第二排最右边——颜色/粗细之后留一个弹性空位，
        // 撤销顶到行尾；两排都不再横滑，全部一次摆下。
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
        }
        optRow.addView(spacer)
        val undoBtn = toolBarButton("撤销") { editorView.undo() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }
        optRow.addView(undoBtn)
        toolbar.addView(optRow)
        // ---- 形状子项（矩形/圆形/直线）：只在形状工具时显示 ----
        shapeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val shapeBtns = mutableListOf<Button>()
        for ((kind, label) in listOf(
            ImageEditorView.ShapeKind.RECT to "矩形",
            ImageEditorView.ShapeKind.CIRCLE to "圆形",
            ImageEditorView.ShapeKind.LINE to "直线"
        )) {
            val btn = toolBarButton(label) {
                editorView.shapeKind = kind
                shapeBtns.forEachIndexed { i, b ->
                    styleToolButton(
                        b,
                        listOf(
                            ImageEditorView.ShapeKind.RECT,
                            ImageEditorView.ShapeKind.CIRCLE,
                            ImageEditorView.ShapeKind.LINE
                        )[i] == kind
                    )
                }
                refreshShapeRows()
            }
            shapeBtns.add(btn)
            shapeRow.addView(btn)
        }
        styleToolButton(shapeBtns[0], true)
        toolbar.addView(shapeRow)
        // ---- 文字大小 +/−：只在文字工具时显示 ----
        textSizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val sizeDown = toolBarButton("A−") { editorView.adjustSelectedTextSize(-1) }
        val sizeUp = toolBarButton("A＋") { editorView.adjustSelectedTextSize(+1) }
        textSizeRow.addView(sizeDown)
        textSizeRow.addView(sizeUp)
        val sizeHint = TextView(this).apply {
            text = "点画布放文字，拖动已放的文字可移动"
            textSize = 12f
            setTextColor(0xFF8E8E93.toInt())
            setPadding(dp(8), 0, 0, 0)
        }
        textSizeRow.addView(sizeHint)
        toolbar.addView(textSizeRow)
        // ---- 马赛克效果（像素 / 高斯模糊）：只在马赛克工具时显示 ----
        // v9.0：磨砂和模糊都删了，换成真正的高斯模糊（3 遍 box blur 近似
        // 高斯，见 ImageEditorView.gaussianBitmapFor）。选择行只剩两项：
        // 像素 / 高斯模糊。
        mosaicRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val mosaicBtns = mutableListOf<Button>()
        val mosaicEffects = listOf(
            ImageEditorView.MosaicEffect.PIXEL to "像素",
            ImageEditorView.MosaicEffect.GAUSSIAN to "高斯模糊"
        )
        for ((effect, label) in mosaicEffects) {
            // “高斯模糊”4 个字，52dp 塞不下，给 64dp。
            val btn = toolBarButton(label, widthDp = 64) {
                editorView.mosaicEffect = effect
                mosaicBtns.forEachIndexed { i, b ->
                    styleToolButton(b, mosaicEffects[i].first == effect)
                }
                refreshShapeRows()
            }
            mosaicBtns.add(btn)
            mosaicRow.addView(btn)
        }
        // v12.2：默认高斯模糊（ImageEditorView.mosaicEffect 默认值也是它），
        // 强度默认最低 4——用户点名：默认高斯、默认最弱。
        styleToolButton(mosaicBtns[1], true)
        toolbar.addView(mosaicRow)
        // ---- 模糊程度滑杆：只在“马赛克 + 高斯模糊”时显示 ----
        // v11.0：高斯模糊的强度可调（半径 4–32）；v12.2：默认 4（最低）。滑一下，
        // 新画的马赛克就按新半径模糊，已经画好的不受影响（半径存在
        // 每个 MosaicOp 里）。像素模式不露这条。
        blurRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val blurLabel = TextView(this).apply {
            text = "模糊程度"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(8), 0)
        }
        // 数值先声明——滑杆的监听器里要改它，Kotlin 局部变量必须先声明后引用。
        val blurValue = TextView(this).apply {
            text = "${editorView.gaussianRadius}"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, 0, 0)
        }
        val blurSeek = SeekBar(this).apply {
            max = 28 // 4–32：progress + 4 = 半径
            progress = (editorView.gaussianRadius - 4).coerceIn(0, 28)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    editorView.gaussianRadius = progress + 4
                    blurValue.text = "${editorView.gaussianRadius}"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        blurRow.addView(blurLabel)
        blurRow.addView(blurSeek)
        blurRow.addView(blurValue)
        toolbar.addView(blurRow)
        // ---- 矩形圆角滑杆：只在“形状 + 矩形”时显示 ----
        // v11.0：矩形圆角 0–40dp，默认 0（直角）；滑一下，之后画的
        // 矩形就按新圆角画（圆角存在每个 ShapeOp 里，已画的不变）。
        cornerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        val cornerLabel = TextView(this).apply {
            text = "矩形圆角"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(8), 0)
        }
        // 数值先声明——滑杆的监听器里要改它，Kotlin 局部变量必须先声明后引用。
        val cornerValue = TextView(this).apply {
            text = "${editorView.rectCornerRadiusDp.toInt()}"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, 0, 0)
        }
        val cornerSeek = SeekBar(this).apply {
            max = 40
            progress = editorView.rectCornerRadiusDp.toInt().coerceIn(0, 40)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?, progress: Int, fromUser: Boolean
                ) {
                    editorView.rectCornerRadiusDp = progress.toFloat()
                    cornerValue.text = "$progress"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        cornerRow.addView(cornerLabel)
        cornerRow.addView(cornerSeek)
        cornerRow.addView(cornerValue)
        toolbar.addView(cornerRow)
        // ---- 最底下一排：固定动作行（不在横滑里，永远看得见）----
        // v10.0：完成从第二排挪到这里，右对齐、72dp 宽，点一下渲染并回裁剪流程。
        // v12.2：主按钮统一蓝底（GlassKit.PRIMARY，绿已删），高 36dp（统一主按钮高）。
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(2))
        }
        val doneBtn = toolBarButton("完成", widthDp = 72, heightDp = 36) {
            val edited = editorView.render()
            closeImageEditor()
            onDone(edited)
        }.apply {
            // v12.2：完成按钮是蓝色主按钮（选中态蓝底，10dp 圆角）。
            background = GlassKit.buttonBackground(
                this@SnapAccessibilityService, 10, selected = true
            )
        }
        actionRow.addView(doneBtn)
        toolbar.addView(actionRow)

        // v11.0：文字工具修好了——旧版是这样接的：
        //   editorView.onRequestText = { x, y -> showTextInputDialog { text ->
        //       if (text.isNotBlank()) editorView.addText(text, x, y)
        //   } }
        // TextOp 只在弹窗“确定”之后才 addText：点了 文字 工具、点了画布，
        // 画布上什么都没有，打字时也看不见字，关了弹窗文字才突然冒出来
        // （而且是落在弹窗关掉那一刻的位置，不是边打边长在点的地方）。
        // 新流程：点画布 → 先在画布上放一个空的 live TextOp →
        // 输入框里每敲一个字就 updateLiveText 改它、invalidate 重画，
        // 字直接长在点的地方；确定保留，取消/点外面丢掉。
        // v12.2：输入框从 AlertDialog 改成编辑器窗口内的卡片（见
        // showTextInputCard）——AlertDialog 是 TYPE_APPLICATION_OVERLAY
        // 窗口，层级在编辑器的 TYPE_ACCESSIBILITY_OVERLAY 之下，弹窗弹
        // 出来也被编辑器全屏盖住，看不见也点不到。
        editorView.onRequestText = { x, y ->
            editorView.startLiveText(x, y)
            showTextInputCard(
                root,
                onTextChanged = { editorView.updateLiveText(it) },
                onOk = { text ->
                    editorView.endLiveText(keep = text.isNotBlank())
                },
                onCancel = { editorView.endLiveText(keep = false) }
            )
        }
        // 画布在上、工具栏在下（竖向排布，画布占满剩余高度）：
        // 工具栏在底部，拇指够得着；画布不能盖在工具栏上面，
        // 否则工具栏的按钮点不到。
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(editorView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        content.addView(toolbar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        // v10.0：固定退出 ✕——画布右上角，36dp 深色圆钮，离边 12dp，
        // 直接加在 root 的 FrameLayout 最上层，不管工具行怎么滑都在。
        // 点一下丢弃本次编辑、回裁剪流程（和以前“取消”同一个动作）。
        // v9 把 ✕ 放工具行行尾，结果被顶出屏，用户进编辑器就出不去
        // （图三）；这次退出再也不进任何可滑的行。
        val editorExit = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val bg = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xCC000000.toInt())
                shape = android.graphics.drawable.GradientDrawable.OVAL
            }
            background = bg
            layoutParams = FrameLayout.LayoutParams(dp(36), dp(36)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(12)
                marginEnd = dp(12)
            }
            setOnClickListener {
                closeImageEditor()
                onCancel()
            }
            // v12.1：✕ 按压回缩。
            OverlayAnim.pressFeedback(this, 0.9f)
        }
        root.addView(editorExit)
        val params = fullScreenOverlayParams()
        try {
            windowManager.addView(root, params)
            editorOverlay = root
            if (originRect != null) {
                // v12.1：从小图的位置/大小长出来（共享元素式生长，不是凭空淡入）。
                root.pivotX = originRect.centerX().toFloat()
                root.pivotY = originRect.centerY().toFloat()
                val startScale =
                    (originRect.width().toFloat() / realScreenWidthPx()).coerceIn(0.05f, 1f)
                root.scaleX = startScale
                root.scaleY = startScale
                root.alpha = 0f
                root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(OvershootInterpolator(1.4f)).start()
            } else {
                // v11.0：开场淡入 180→220ms（和液态玻璃统一动效对齐）。
                root.alpha = 0f
                root.animate().alpha(1f).setDuration(220).start()
            }
            // v12.1：工具栏单独弹簧一下（根在生长/淡入，工具栏再弹一下，层次分开）。
            OverlayAnim.springPop(toolbar, 0.9f)
        } catch (_: Exception) {
            source.recycle()
        }
    }

    private fun styleToolButton(btn: Button, selected: Boolean) {
        // v11.0：玻璃底（选中蓝底 / 未选半透明灰，10dp 圆角 + 淡描边）。
        btn.background = GlassKit.buttonBackground(this, 10, selected = selected)
    }

    private fun closeImageEditor() {
        editorOverlay?.let { safeRemoveView(it) }
        editorOverlay = null
    }

    /**
     * v12.2：文字输入改成编辑器窗口内的卡片——旧版 showTextInputDialog 是
     * AlertDialog（TYPE_APPLICATION_OVERLAY 窗口）。Android 的窗口层级里
     * TYPE_ACCESSIBILITY_OVERLAY（编辑器）盖在 TYPE_APPLICATION_OVERLAY
     * 之上，所以弹窗其实弹出来了，却被编辑器的全屏根挡在下面：看不见、
     * 点不到，异常还被 catch (_) 吞掉，一点动静没有。
     * 修法：输入卡片直接加进编辑器根布局的最上层（最后加的孩子画在最上面，
     * 层级问题不存在），同时临时去掉窗口的 FLAG_NOT_FOCUSABLE 让 EditText
     * 能拿焦点、出键盘；关卡片时把 flag 加回去。卡片锚在屏幕上方（不盖
     * 住画布中间），打字时 live 文字长在点的地方看得见。
     * 确定走 onOk，取消 / 点遮罩 / 返回键走 onCancel——endLiveText 是幂等
     * 的，两条路都调也不会重复删。
     */
    private fun showTextInputCard(
        root: FrameLayout,
        onTextChanged: (String) -> Unit,
        onOk: (String) -> Unit,
        onCancel: () -> Unit
    ) {
        // 编辑器窗口的参数就是 root 的 layoutParams（addView 时传进去那份）。
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: run {
            onCancel()
            return
        }
        // 全屏遮罩：半透明黑，点外面 = 取消；卡片盖在它上面。
        val backdrop = View(this).apply {
            setBackgroundColor(0x80000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 纯色深灰卡（实色不透明；编辑器根是纯黑底，卡要看得出来）。
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF2C2C2E.toInt())
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP
                topMargin = dp(96)
                leftMargin = dp(24)
                rightMargin = dp(24)
            }
            // 卡片自己吞触摸，别漏到遮罩上（点卡片空白处不算取消）。
            isClickable = true
        }
        val title = TextView(this).apply {
            text = "添加文字"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        }
        val edit = android.widget.EditText(this).apply {
            hint = "输入文字"
            textSize = 16f
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8E8E93.toInt())
            // 输入框描一圈 40% 白的圆角边（卡是深色，默认下划线看不见）。
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0x00000000)
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x66FFFFFF.toInt())
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?, start: Int, count: Int, after: Int
                ) {}
                override fun onTextChanged(
                    s: CharSequence?, start: Int, before: Int, count: Int
                ) {
                    onTextChanged(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        var dismissed = false
        fun dismiss(ok: Boolean) {
            if (dismissed) return
            dismissed = true
            // 先收键盘（要在摘 view 之前，token 还在），再摘遮罩 + 卡片，
            // 最后把 NOT_FOCUSABLE 加回去，编辑器回到不抢焦点的状态。
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager
                imm.hideSoftInputFromWindow(edit.windowToken, 0)
            } catch (_: Exception) {
            }
            root.removeView(backdrop)
            root.removeView(card)
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            try {
                windowManager.updateViewLayout(root, lp)
            } catch (_: Exception) {
            }
            if (ok) onOk(edit.text.toString()) else onCancel()
        }
        val cancelBtn = smallButton("取消") { dismiss(false) }
        val okBtn = smallButton("确定") { dismiss(true) }.apply {
            background = GlassKit.buttonBackground(
                this@SnapAccessibilityService, 16, selected = true
            )
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(okBtn)
        card.addView(title)
        card.addView(edit)
        card.addView(btnRow)
        backdrop.setOnClickListener { dismiss(false) }
        edit.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP
            ) {
                dismiss(false)
                true
            } else false
        }
        // 挂上去（遮罩先、卡片后，卡片在最上层）+ 让窗口可聚焦、出键盘。
        root.addView(backdrop)
        root.addView(card)
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        try {
            windowManager.updateViewLayout(root, lp)
        } catch (_: Exception) {
        }
        // 焦点要等窗口真正拿到焦点之后再要，晚 150ms 再拉键盘。
        edit.postDelayed({
            if (!dismissed) {
                try {
                    edit.requestFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                        as android.view.inputmethod.InputMethodManager
                    imm.showSoftInput(
                        edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT
                    )
                } catch (_: Exception) {
                }
            }
        }, 150)
    }

    // ---------- 剪贴板 overlay（v3.0 item 4：可拖可改大小，仍是 service overlay） ----------

    /**
     * v4.0：剪贴板面板改成纯 View 实现（ClipboardPanelView），
     * 不再用 ComposeView / OverlayLifecycleOwner / SavedStateRegistry /
     * recomposer。
     *
     * 为什么重写：v3 的面板是挂在无障碍服务里的 ComposeView（自己拼的
     * OverlayLifecycleOwner + SavedStateRegistry + WindowRecomposerPolicy）。
     * 用户一点“打开剪贴板”就直接退回桌面——服务和 App 是同一个进程，
     * 服务主线程上一个未捕获异常（面板打开时的 lifecycle/recomposer 初始化）
     * 会把整个进程拖垮，表现就是 App 直接消失。静态读代码定位不到是哪一行
     * 先炸（setContent 本身不同步执行，异常发生在重组时），
     * 所以本版把整条可疑链路一次拆掉：面板里没有任何 Compose，
     * 打开面板不可能再死在那上面。
     * 外观保持 v2/v3：深色磨砂底、顶部标题、全部 / 收藏 / 图片 / 文本
     * 小药丸 tab、两列瀑布流卡片、相对时间、收藏星、... 菜单（卡片内展开
     * 的小按钮，不用 PopupWindow）、图片按原图比例、文字大字。
     * 顶栏拖位置 + 四角拉大小 + 尺寸位置存 prefs（v3 的机制照搬）。
     * MainActivity 的“打开剪贴板”和悬浮球长按都调这一个入口。
     */
    fun showClipboardOverlay() {
        // v8.0：关闭已经是同步的（closeClipboardOverlay 立即 removeView），
        // 不再有「正在关、动画还没播完」的中间态：面板开着就只刷新一次。
        if (clipboardWrapper != null) {
            clipboardPanelView?.refresh()
            return
        }
        try {
            // v8.0 item 7：四角改大小 = 整个面板均匀缩放，不是独立改宽高。
            //   基准尺寸（baseW/baseH）是 1.0 倍时的内容尺寸，存在 prefs 的
            //   KEY_PANEL_W/H 里；窗口实际尺寸 = 基准 × scale，面板内容按同一
            //   倍数整体缩放（文字/卡片/tab 一起变，不重排、不换列）。
            //   scale 存在 KEY_PANEL_SCALE，夹在 0.5–2.0（v11.0：原来 0.7–1.5，
            //   用户要更小也能更小、更大也能更大）。
            val screenW = screenWidthPx()
            val screenH = screenHeightPx()
            // v11.0：窗口最小尺寸也放宽（280/360→160/200），不然
            // minW/baseW 这一夹会把 0.5 挡在外面（基准宽小的时候，
            // 0.7 倍的下限就是 minW/baseW≈0.9，缩不到 0.5）。
            val minW = dp(160)
            val minH = dp(200)
            // v12.0：窗口上限放宽到 98%/95% 屏（原来 90%）——配合下面
            // 的 rebase，面板才能一路拖到接近全屏；卡片跟不上就是死在
            // 90% 这个上限和永远不变的基准上（见角手柄 MOVE 的注释）。
            val maxW = (screenW * 0.98f).toInt()
            val maxH = (screenH * 0.95f).toInt()
            val defW = (screenW * 0.85f).toInt()
            val defH = (screenH * 0.7f).toInt()
            // v12.0：baseW/baseH 改成 var——拖到 scale 表达不了的尺寸时
            // 要改基准（rebase：基准改成想要的窗口尺寸、scale 回 1.0）。
            var baseW = (SnapPrefs.panelWidth(this).takeIf { it > 0 } ?: defW)
                .coerceIn(minW, maxW)
            var baseH = (SnapPrefs.panelHeight(this).takeIf { it > 0 } ?: defH)
                .coerceIn(minH, maxH)
            var currentScale = SnapPrefs.panelScale(this)
            // 缩放后的窗口也要落在最大/最小尺寸里
            currentScale = currentScale
                .coerceIn(minW.toFloat() / baseW, maxW.toFloat() / baseW)
                .coerceIn(
                    (minH - dp(24)).toFloat() / baseH,
                    (maxH - dp(24)).toFloat() / baseH
                )
                .coerceIn(0.5f, 2.0f)
            val width = (baseW * currentScale).toInt()
            val height = (dp(24) + baseH * currentScale).toInt()
            var x = SnapPrefs.panelX(this).takeIf { it >= 0 } ?: (screenW - width) / 2
            var y = SnapPrefs.panelY(this).takeIf { it >= 0 } ?: (screenH - height) / 2
            x = x.coerceIn(0, max(0, screenW - width))
            y = y.coerceIn(0, max(0, screenH - height))

            val wrapper = FrameLayout(this)
            // 纯 View 面板，不再经过 Compose
            val panel = ClipboardPanelView(this) { closeClipboardOverlay(animated = true) }
            clipboardPanelView = panel
            // 面板按基准尺寸布局，再整体缩放；pivot 左上，保证缩放后左上角对齐拖动条下沿
            panel.scaleX = currentScale
            panel.scaleY = currentScale
            panel.pivotX = 0f
            panel.pivotY = 0f
            // 面板从拖动条下面开始，免得拖动条盖住面板自己的标题/搜索/关闭
            val contentLp = FrameLayout.LayoutParams(baseW, baseH)
                .apply { topMargin = dp(24) }
            wrapper.addView(panel, contentLp)

            val params = overlayParams(width, height, Gravity.TOP or Gravity.START).apply {
                this.x = x
                this.y = y
            }
            // 松手时把尺寸位置和缩放倍数存 prefs（基准尺寸不变，只存 scale）
            fun persistRect() {
                SnapPrefs.setPanelRect(this, params.x, params.y, baseW, baseH)
                SnapPrefs.setPanelScale(this, currentScale)
            }
            /** v12.1：拖完/改完大小重拍磨砂（面板本身不藏、不闪；磨砂里会带一点
             * 面板自己的像素，出来比新开时略暗一点，接受——闪一下更糟）。
             * 拿不到就留着旧磨砂，不降级回半透明底。 */
            fun refreshClipboardFrost() {
                if (clipboardWrapper !== wrapper) return
                val rect = Rect(
                    params.x, params.y + dp(24),
                    params.x + params.width, params.y + params.height
                )
                captureFrostForRect(rect, excludeSelf = wrapper) { frost ->
                    if (frost != null && clipboardWrapper === wrapper) {
                        panel.setFrostBackground(frost)
                    }
                }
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
            // v12.2：拖动扩窗用的状态（见拖动条 MOVE）——基准尺寸、窗口是否已扩成全屏。
            var dragPanelW = 0
            var dragPanelH = 0
            var dragExpanded = false
            // v12.2：四角手柄列表——拖动扩窗时要先藏起来（见拖动条 MOVE），
            // 不然它们会跟着 wrapper 跑到屏幕四角。
            val cornerHandles = mutableListOf<View>()
            dragBar.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        barDownX = event.rawX
                        barDownY = event.rawY
                        barStartX = params.x
                        barStartY = params.y
                        // v12.2：拖动中窗口扩成全屏（见 MOVE）才不裁剪；
                        // 这里先只记基准尺寸，扩不扩由 MOVE 里第一次真正
                        // 移动时决定（点一下拖动条不算拖动，不扩窗口）。
                        dragPanelW = params.width
                        dragPanelH = params.height
                        dragExpanded = false
                        // v12.0：拖动时开硬件层，GPU 变换跟手（见 MOVE）。
                        wrapper.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // v12.0：拖动掉帧的根因——旧版每个 MOVE 事件都调
                        // 一次 windowManager.updateViewLayout（跨进程 IPC，
                        // 一秒几十次），主线程被 IPC 占满就掉帧。修法：拖动
                        // 中只改 wrapper 的 translationX/Y（GPU 变换，
                        // 不跨进程、不重新布局），松手才一次 updateViewLayout
                        // 提交最终位置。
                        // v12.2：裁剪根因——旧版窗口紧包面板，translation
                        // 一移内容就出窗口边、被裁掉，松手提交位置才恢复
                        // （1.02 抬起缩放也一样，内容比窗口大一圈就裁边）。
                        // 修法：第一次真正移动时把窗口扩成全屏透明（一次
                        // updateViewLayout），translation 改成屏坐标，内容
                        // 在屏上随便移都碰不到窗口边；松手再缩回面板尺寸提交。
                        // 抬起缩放随玻璃一起删了（拖动只剩平移，不用再算轴心）。
                        val dx = (event.rawX - barDownX).coerceIn(
                            (-barStartX).toFloat(),
                            (max(0, screenW - dragPanelW) - barStartX).toFloat()
                        )
                        val dy = (event.rawY - barDownY).coerceIn(
                            (-barStartY).toFloat(),
                            (max(0, screenH - dragPanelH) - barStartY).toFloat()
                        )
                        if (!dragExpanded && (dx != 0f || dy != 0f)) {
                            // 拖动条是 MATCH_PARENT：窗口一扩它就拉满屏宽，
                            // 中间的抓手会跳到屏幕中央——先把条宽锁成面板宽。
                            dragBar.layoutParams = FrameLayout.LayoutParams(
                                dragPanelW, dp(24)
                            ).apply { gravity = Gravity.TOP or Gravity.START }
                            // 四角手柄挂在 wrapper 的四角上，窗口扩了它们
                            // 会跳到屏幕四角——拖动时藏起来，松手再恢复。
                            cornerHandles.forEach { it.visibility = View.GONE }
                            params.x = 0
                            params.y = 0
                            params.width = screenW
                            params.height = screenH
                            try {
                                windowManager.updateViewLayout(wrapper, params)
                                dragExpanded = true
                                wrapper.translationX = barStartX.toFloat()
                                wrapper.translationY = barStartY.toFloat()
                            } catch (_: Exception) {
                                // 扩窗失败：条宽/手柄/窗口参数都回退，
                                // 继续用相对平移（会裁边，但不丢面板）。
                                dragBar.layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
                                ).apply { gravity = Gravity.TOP }
                                cornerHandles.forEach { it.visibility = View.VISIBLE }
                                params.x = barStartX
                                params.y = barStartY
                                params.width = dragPanelW
                                params.height = dragPanelH
                            }
                        }
                        if (dragExpanded) {
                            wrapper.translationX = barStartX + dx
                            wrapper.translationY = barStartY + dy
                        } else {
                            wrapper.translationX = dx
                            wrapper.translationY = dy
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragExpanded) {
                            // translation 现在是屏坐标：直接提交，窗口缩回面板尺寸。
                            params.x = wrapper.translationX.toInt()
                                .coerceIn(0, max(0, screenW - dragPanelW))
                            params.y = wrapper.translationY.toInt()
                                .coerceIn(0, max(0, screenH - dragPanelH))
                            params.width = dragPanelW
                            params.height = dragPanelH
                            wrapper.translationX = 0f
                            wrapper.translationY = 0f
                            // 条宽和角手柄恢复。
                            dragBar.layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
                            ).apply { gravity = Gravity.TOP }
                            cornerHandles.forEach { it.visibility = View.VISIBLE }
                            dragExpanded = false
                        } else {
                            params.x = (barStartX + wrapper.translationX).toInt()
                                .coerceIn(0, max(0, screenW - params.width))
                            params.y = (barStartY + wrapper.translationY).toInt()
                                .coerceIn(0, max(0, screenH - params.height))
                            wrapper.translationX = 0f
                            wrapper.translationY = 0f
                        }
                        wrapper.setLayerType(View.LAYER_TYPE_NONE, null)
                        try {
                            windowManager.updateViewLayout(wrapper, params)
                        } catch (_: Exception) {
                        }
                        persistRect()
                        // v12.2：位置变了，重拍磨砂（抬起缩放和亮边都已删）。
                        refreshClipboardFrost()
                        true
                    }
                    else -> true
                }
            }
            wrapper.addView(dragBar)

            // 4 个角的改大小触点：32dp 触摸区（v6.0：之前 20dp，手指不好捏），中间 8dp 小圆点
            // v12.0：本轮拖动里有没有改过基准（rebase），松手时改过就要
            // refresh 一次，让卡片按新基准重建（图高按新基准算）。
            var rebasedThisDrag = false
            fun addCornerHandle(gravity: Int, adjustLeft: Boolean, adjustTop: Boolean) {
                val handle = FrameLayout(this).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(32), dp(32)).apply {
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
                            // v12.0：复制块跟不上面板大小的根因——旧版 scale
                            // 被窗口尺寸夹死了：scale.coerceIn(minW/baseW,
                            // maxW/baseW)，而 baseW 是首次打开时的 85% 屏宽、
                            // maxW 是 90% 屏宽，往大拖最多只能到 90/85 ≈
                            // 1.06 倍，面板和卡片都长不大；baseW 又永远不变
                            // （persistRect 只存 scale），所以放大永远到不了
                            // 2.0。修法：scale 路走不通时改基准（rebase）——
                            // 把 baseW/baseH 改成当前想要的窗口尺寸、scale
                            // 回 1.0，面板就能一路拖到窗口上限，卡片跟着长
                            // （scale 内走整体缩放，rebase 后走新基准 + 松手
                            // 时 refresh 重建卡片）。
                            val dx = (event.rawX - downX).toInt()
                            val dy = (event.rawY - downY).toInt()
                            val candW = if (adjustLeft) startW - dx else startW + dx
                            val candH = if (adjustTop) startH - dy else startH + dy
                            val wantW = candW.coerceIn(minW, maxW)
                            val wantH = candH.coerceIn(minH, maxH)
                            var scale = max(
                                wantW.toFloat() / baseW,
                                (wantH - dp(24)).toFloat() / baseH
                            ).coerceIn(0.5f, 2.0f)
                            scale = scale
                                .coerceIn(minW.toFloat() / baseW, maxW.toFloat() / baseW)
                                .coerceIn(
                                    (minH - dp(24)).toFloat() / baseH,
                                    (maxH - dp(24)).toFloat() / baseH
                                )
                            currentScale = scale
                            val scaleW = (baseW * scale).toInt()
                            val scaleH = (dp(24) + baseH * scale).toInt()
                            // scale 路表达不了想要的尺寸就改基准：往大拖
                            // 时 scale 被 2.0 帽或窗口上限夹住（scaleW/H
                            // 小于想要的）；往小拖时 scale 被 0.5 底或窗口
                            // 下限夹住（宽高都比想要的大）。没被夹住时，
                            // 宽高里至少一个正好等于想要的（均匀缩放的定义）。
                            val undershoot = scaleW < wantW - 2 || scaleH < wantH - 2
                            val overshootBoth = scaleW > wantW + 2 && scaleH > wantH + 2
                            val newW: Int
                            val newH: Int
                            if (undershoot || overshootBoth) {
                                baseW = wantW
                                baseH = wantH - dp(24)
                                currentScale = 1f
                                newW = wantW
                                newH = wantH
                                panel.scaleX = 1f
                                panel.scaleY = 1f
                                panel.layoutParams = FrameLayout.LayoutParams(
                                    baseW, baseH
                                ).apply { topMargin = dp(24) }
                                panel.requestLayout()
                                rebasedThisDrag = true
                            } else {
                                newW = scaleW
                                newH = scaleH
                                panel.scaleX = scale
                                panel.scaleY = scale
                            }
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
                            // v12.2：大小变了，重拍磨砂（亮边已删）。
                            refreshClipboardFrost()
                            if (rebasedThisDrag) {
                                // 基准变了，卡片里的图高还是按旧基准算的，
                                // 重建一次（只在改过基准的拖动后做一次，
                                // 不是每帧都刷）。
                                rebasedThisDrag = false
                                clipboardPanelView?.refresh()
                            }
                            true
                        }
                        else -> true
                    }
                }
                wrapper.addView(handle)
                cornerHandles.add(handle)
            }
            addCornerHandle(Gravity.TOP or Gravity.START, adjustLeft = true, adjustTop = true)
            addCornerHandle(Gravity.TOP or Gravity.END, adjustLeft = false, adjustTop = true)
            addCornerHandle(Gravity.BOTTOM or Gravity.START, adjustLeft = true, adjustTop = false)
            addCornerHandle(Gravity.BOTTOM or Gravity.END, adjustLeft = false, adjustTop = false)

            // 先把悬浮小图收起来，避免窗口叠窗口（收在拍磨砂之前，小图不能进磨砂里）。
            closeThumbnail()
            // v12.1：快照磨砂——先拍背后、再挂面板。800ms 拿不到就直接用半透明底挂出来。
            val frostRect = Rect(
                params.x, params.y + dp(24),
                params.x + params.width, params.y + params.height
            )
            captureFrostForRect(frostRect) { frost ->
                if (frost != null) panel.setFrostBackground(frost)
                try {
                    windowManager.addView(wrapper, params)
                    clipboardWrapper = wrapper
                    animateAppear(wrapper)
                } catch (e: Exception) {
                    Toast.makeText(this, "打开剪贴板失败：" + (e.message ?: "未知错误"), Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "打开剪贴板失败：" + (e.message ?: "未知错误"), Toast.LENGTH_LONG).show()
        }
    }

    /**
     * v8.0：关闭闪一下的真正原因（读代码证实，不是二次关闭、不是广播重建）：
     *   1) 主因是 v6 的 150ms Decelerate 淡出动画本身。DecelerateInterpolator 把
     *      alpha 下降集中在前 ~50ms：整块 85% 不透明的深色面板突然变透，亮底屏一下子
     *      透出来，眼睛看到的就是「闪一下」；淡完再 removeView 又是第二次视觉跳变。
     *      150ms 内面板还活着，任何待回主线程的刷新/解码回调都可能在动画中途改内容。
     *   2) 每次淡出都会先取消正在跑的出现动画（同个 ViewPropertyAnimator），
     *      出现动画中途被打断会把缩放留在半路值上，再叠加淡出，看着又是一跳。
     *   3) buildCard 里图片解码完成后的内层 image.post { ... requestLayout() }
     *      没有 closing 检查：解码在关闭前一刻完成，它的回调会在淡出期间改布局。
     *   修法：关闭动画整个删掉——同一调用内立即 removeView，不播动画；
     *   同时给 ClipboardPanel.buildCard 的内层 post 加 closing 检查。
     *   关闭是同步的，不再有「正在关闭」的中间态，代次字段也随之删掉。
     *   animated 参数留着兼容旧调用点，不再有实际作用。
     */
    private fun closeClipboardOverlay(animated: Boolean = true) {
        val wrapper = clipboardWrapper ?: return
        clipboardPanelView?.shutdown()
        safeRemoveView(wrapper)
        clipboardWrapper = null
        clipboardPanelView = null
    }

    // ---------- OCR / 扫码结果 overlay（v3.0 item 5：分词 chips） ----------

    private fun showOcrResult(file: File, originRect: Rect? = null) {
        Thread {
            val bitmap = decodeScaled(file, 1600)
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "打不开这张图", Toast.LENGTH_SHORT).show()
                    return@post
                }
                showOcrResultBitmap(bitmap, originRect = originRect)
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
                    totalHeight += lineHeight + dp(6)
                    maxLineWidth = max(maxLineWidth, lineWidth)
                    lineWidth = cw + dp(6)
                    lineHeight = ch
                } else {
                    lineWidth += cw + dp(6)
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
                    y += lineHeight + dp(6)
                    lineHeight = 0
                }
                child.layout(x, y, x + cw, y + ch)
                x += cw + dp(6)
                lineHeight = max(lineHeight, ch)
            }
        }

        private fun dp(value: Int): Int =
            (value * resources.displayMetrics.density).toInt()
    }

    private fun showOcrResultBitmap(bitmap: Bitmap, originRect: Rect? = null) {
        OcrHelper.recognizeAll(this, bitmap) { result ->
            closeOcrResult()
            val root = FrameLayout(this).apply {
                // v12.1：全屏黑罩删掉（0xB3 的暗角）——Figma 玻璃没有全屏暗角，
                // 卡片自己的磨砂 + 底色就够聚焦；全屏效果一律不要（blurBehind 的教训）。
                setBackgroundColor(Color.TRANSPARENT)
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                // v12.2：玻璃已删——只有磨砂 + 纯色底（见 GlassKit），24dp 圆角，投影不要了。
                background = GlassKit.panelBackground(
                    this@SnapAccessibilityService, 24
                )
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
            // v6.0：词片不再点一下就复制——点词只切换选中（变蓝），
            // 复制只由底栏“复制已选”做（点复制才拷走）。
            // 滑动连选：按住一个词上下左右滑，滑过的词按阅读顺序
            // （词的下标顺序）成段选中；轻点一个词 = 单独切换它。
            // 长按也不复制。
            // v11.0：词片按原文阅读顺序排——旧版直接拿
            // OcrHelper.segmentWords(result.text) 切整段文字，顺序只能
            // 等于 ML Kit 拼全文的顺序，行一多就容易乱；现在优先用
            // tokensFromVisionText（symbol 框：行按 y 分带从上往下、
            // 带内按 x 从左往右，行内按字间距成词），只有拿不到结构时
            // 才回退到纯文本切分。
            val words = result.visionText
                ?.let { OcrHelper.tokensFromVisionText(it) }
                ?.takeIf { it.isNotEmpty() }
                ?: result.text?.let { OcrHelper.segmentWords(it) }
                ?: emptyList()
            val selected = mutableSetOf<Int>()
            var copySelectedBtn: Button? = null
            var selectAllBtn: Button? = null
            // v4.0：“全选”要把所有词片都刷成选中态，所以留一份引用
            val chips = mutableListOf<TextView>()
            fun refreshCopySelectedLabel() {
                copySelectedBtn?.text = "复制已选 (${selected.size})"
                copySelectedBtn?.isEnabled = selected.isNotEmpty()
                // 没选词时半透明，免得蓝色主按钮看着能点、点了没反应。
                copySelectedBtn?.alpha = if (selected.isNotEmpty()) 1f else 0.5f
            }
            // v11.0：全选按钮是开关——全选了就变“取消全选”，再点就全清掉。
            fun refreshSelectAllLabel() {
                selectAllBtn?.text =
                    if (words.isNotEmpty() && selected.size == words.size) "取消全选" else "全选"
            }
            // v12.0：词片走 GlassKit 的玻璃按钮底（选中蓝 / 未选 60% 透灰
            // + 淡描边），和新玻璃语言一致；v11 是写死的 84% 不透明灰。
            fun chipBackground(isSelected: Boolean): android.graphics.drawable.GradientDrawable {
                return GlassKit.buttonBackground(this, 12, selected = isSelected)
            }
            // v9.0：只刷变了的词片。旧版每次点一下就给全部词片各 new 一个
            // GradientDrawable（词多时一次点按上百次分配，全在主线程），
            // 快点时主线程被背景分配占满，下一次点按就丢了。
            var lastAppliedSelection = setOf<Int>()
            fun applySelection() {
                chips.forEachIndexed { idx, chip ->
                    val want = selected.contains(idx)
                    if (want != lastAppliedSelection.contains(idx)) {
                        chip.background = chipBackground(want)
                        // v12.1：切换时小弹一下（弹簧感）。
                        OverlayAnim.springPop(chip, 0.88f)
                    }
                }
                lastAppliedSelection = selected.toSet()
                refreshCopySelectedLabel()
                refreshSelectAllLabel()
            }
            if (words.isNotEmpty()) {
                val selectHint = TextView(this).apply {
                    text = "点词选中 · 从已选中的词起拖是取消选，从没选的词起拖是连选，点“复制已选”才复制"
                    textSize = 12f
                    setTextColor(0x8CFFFFFF.toInt())
                    setPadding(0, 0, 0, dp(8))
                }
                card.addView(selectHint)
                val scroll = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(260)
                    )
                }
                val flow = FlowLayout(this)
                words.forEachIndexed { index, word ->
                    val chip = TextView(this).apply {
                        text = word
                        // v11.0：词片做小（15sp→13sp，内边距 12/6→8/4），
                        // 一行能放下更多词。
                        textSize = 13f
                        setTextColor(Color.WHITE)
                        background = chipBackground(false)
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        // 没有点击监听——选中全由下面 FlowLayout 的触摸处理接管，
                        // 点词不会再触发任何复制
                    }
                    chips.add(chip)
                    flow.addView(chip)
                }
                // 滑动连选：DOWN 落在哪个词上就以它为锚点；滑出 12dp 就开始
                // 成段选（锚点 ↔ 手指下的词，中间全选上）；松手时没滑过
                // 就是轻点，单独切换那个词。注意：词片区域的滑动现在归连选，
                // 词太多要翻页时，从词和词之间的空隙（或标题区）拖动来滚。
                // v12.0：拖选也能取消选——模式由锚点词决定：从已选中的词
                // 起拖，滑过就取消选；从没选的词起拖，滑过就选中（旧版
                // 只会选中）。拖动开始时先把当时的选中态快照下来，拖动中
                // 按“快照 ± 当前区间”算，不再像旧版那样每动一下就
                // selected.clear() 把区间外的选中全清掉。
                // v9.0 快点失灵的根因：词片在 ScrollView 里，点按归 FlowLayout
                // 的触摸处理，但 DOWN 时没调 requestDisallowInterceptTouchEvent。
                // 快点时手指难免抖一下，位移一超 ScrollView 的 8dp 触摸阈值，
                // ScrollView 就把这串手势抢走当滚动，FlowLayout 只收到
                // ACTION_CANCEL，轻点切换就丢了——点得越快抖得越多，丢得越多。
                // 修法：DOWN 落在词片上就立刻禁掉父 ScrollView 的抢夺，
                // UP/CANCEL 再放开；翻页仍从词间空隙拖（那里 DOWN 返回 false，
                // 本来就归 ScrollView）。另外 applySelection 只刷变了的词片，
                // 不再每次全量 new 背景（见上面）。
                var anchorIndex: Int? = null
                var dragSelecting = false
                // v12.0：拖选模式（由锚点词决定）+ 拖动开始时的选中快照。
                var dragDeselect = false
                var dragStartSelection = setOf<Int>()
                var downX = 0f
                var downY = 0f
                fun chipIndexAt(x: Float, y: Float): Int? {
                    for (i in chips.indices) {
                        val c = chips[i]
                        if (x >= c.left && x <= c.right && y >= c.top && y <= c.bottom) return i
                    }
                    return null
                }
                flow.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            anchorIndex = chipIndexAt(event.x, event.y)
                            downX = event.x
                            downY = event.y
                            dragSelecting = false
                            // v9.0：落在词片上就立刻禁掉 ScrollView 抢手势，
                            // 不然快点时手指一抖就被抢走当滚动，轻点直接丢了。
                            if (anchorIndex != null) {
                                scroll.requestDisallowInterceptTouchEvent(true)
                            }
                            anchorIndex != null
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val anchor = anchorIndex ?: return@setOnTouchListener false
                            val moved = kotlin.math.hypot(event.x - downX, event.y - downY)
                            if (!dragSelecting && moved < dp(12)) {
                                return@setOnTouchListener true
                            }
                            if (!dragSelecting) {
                                dragSelecting = true
                                // 锚点词已选中 → 这次拖动是取消选；没选中 → 选中。
                                dragDeselect = selected.contains(anchor)
                                dragStartSelection = selected.toSet()
                                scroll.requestDisallowInterceptTouchEvent(true)
                            }
                            val current = chipIndexAt(event.x, event.y)
                                ?: return@setOnTouchListener true
                            val from = minOf(anchor, current)
                            val to = maxOf(anchor, current)
                            selected.clear()
                            selected.addAll(dragStartSelection)
                            if (dragDeselect) {
                                selected.removeAll(from..to)
                            } else {
                                selected.addAll(from..to)
                            }
                            applySelection()
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val anchor = anchorIndex
                            val wasDragging = dragSelecting
                            anchorIndex = null
                            dragSelecting = false
                            scroll.requestDisallowInterceptTouchEvent(false)
                            if (anchor != null && !wasDragging) {
                                if (selected.contains(anchor)) selected.remove(anchor)
                                else selected.add(anchor)
                                applySelection()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            anchorIndex = null
                            dragSelecting = false
                            scroll.requestDisallowInterceptTouchEvent(false)
                            true
                        }
                        else -> true
                    }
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
            // v12.0：底栏只剩三颗——分享删掉（用户点名），关闭也拿掉
            // （点卡片外面就能关）。图四的毛病是 4 颗 WRAP_CONTENT 宽窄
            // 不一、“复制全部”被挤成两行；现在三颗按权重均分、同高 36dp、
            // 同圆角 18dp、单行不换行（singleLine + ellipsize 兜底），
            // 复制已选是蓝色主按钮，另外两颗是玻璃次按钮。
            // 宽度验算（360dp 屏）：卡片左右边距 16dp × 2、卡片内边距
            // 16dp × 2 → 底栏可用 296dp；两条 8dp 间隔占 16dp，按钮
            // 共 280dp；权重 1.6 : 1 : 1 → 复制已选 ≈ 124dp、
            // 取消全选 / 复制全部各 ≈ 78dp；12sp 下“复制已选 (10)”
            // 约 100dp，124dp 够放，“取消全选”“复制全部”各 48dp，
            // 78dp 够放。
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            fun ocrBarButton(
                label: String,
                weight: Float,
                primary: Boolean,
                marginStartDp: Int,
                onClick: () -> Unit
            ): Button {
                return Button(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dp(4), 0, dp(4), 0)
                    // 单行不换行（图四“复制全/部”两行的教训），放不下
                    // 就截尾不断行。
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    background = GlassKit.buttonBackground(
                        this@SnapAccessibilityService, 18, selected = primary
                    )
                    layoutParams = LinearLayout.LayoutParams(0, dp(36), weight).apply {
                        if (marginStartDp > 0) marginStart = dp(marginStartDp)
                    }
                    setOnClickListener { onClick() }
                }.also { OverlayAnim.pressFeedback(it) }
            }
            if (result.text != null) {
                val copySelected = ocrBarButton("复制已选 (0)", 1.6f, true, 0) {
                    val text = selected.sorted().joinToString("") { words[it] }
                    if (text.isNotEmpty()) {
                        // v11.0：复制成功就自动关面板（"已复制" toast 在
                        // copyTextToClipboard 里弹，这里不再重复弹）。
                        ScreenshotHelper.copyTextToClipboard(this, text)
                        closeOcrResult()
                    }
                }.apply { isEnabled = false }
                copySelectedBtn = copySelected
                buttons.addView(copySelected)
                // v11.0：全选是开关——全选了就变“取消全选”，再点全清掉；
                // 之前是只管全选的单向按钮。外层 selectAllBtn 变量被
                // refreshSelectAllLabel() 用来改文字，这里赋值给它
                // （旧代码用局部 val 遮住了外层变量，标签永远改不了）。
                selectAllBtn = ocrBarButton("全选", 1f, false, 8) {
                    if (words.isNotEmpty() && selected.size == words.size) {
                        selected.clear()
                    } else {
                        selected.clear()
                        selected.addAll(words.indices)
                    }
                    applySelection()
                }
                buttons.addView(selectAllBtn)
                val copyAllBtn = ocrBarButton("复制全部", 1f, false, 8) {
                    // v11.0：同上，复制成功自动关面板。
                    ScreenshotHelper.copyTextToClipboard(this, result.text)
                    closeOcrResult()
                }
                buttons.addView(copyAllBtn)
            }
            card.addView(buttons)
            val cardLp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
                // v12.0：左右边距 24→16dp，给底栏的三颗按钮多留 16dp
                // （见上面底栏的宽度验算）。
                marginStart = dp(16)
                marginEnd = dp(16)
            }
            root.addView(card, cardLp)
            root.setOnClickListener { closeOcrResult() }
            card.setOnClickListener { /* 点卡片本身不关 */ }
            val params = overlayParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            // v12.1：快照磨砂——先量卡的尺寸、拍背后、再挂面板。
            card.measure(
                View.MeasureSpec.makeMeasureSpec(
                    realScreenWidthPx() - dp(32), View.MeasureSpec.EXACTLY
                ),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val cardH = card.measuredHeight
            val cardRect = Rect(
                dp(16),
                (realScreenHeightPx() - cardH) / 2,
                realScreenWidthPx() - dp(16),
                (realScreenHeightPx() + cardH) / 2
            )
            fun showOcrWithFrost(frost: Bitmap?) {
                if (frost != null) {
                    card.background =
                        GlassKit.panelBackgroundWithFrost(this, 24, frost)
                }
                try {
                    windowManager.addView(root, params)
                    ocrResultView = root
                    if (originRect != null) {
                        // v12.1：从裁剪条的位置升起来——根淡入，卡从条的位置滑到中央。
                        root.alpha = 0f
                        root.animate().alpha(1f).setDuration(220).start()
                        root.post {
                            try {
                                val loc = IntArray(2)
                                card.getLocationOnScreen(loc)
                                val cardCenterY = loc[1] + card.height / 2f
                                card.translationY = originRect.centerY() - cardCenterY
                                card.scaleX = 0.92f
                                card.scaleY = 0.92f
                                card.animate().translationY(0f).scaleX(1f).scaleY(1f)
                                    .setDuration(220)
                                    .setInterpolator(OvershootInterpolator(1.4f)).start()
                            } catch (_: Exception) {
                            }
                        }
                    } else {
                        animateAppear(root)
                    }
                    // v7.0：30 秒自动移除已删（用户说容易误杀），OCR 面板只在
                    // 用户点复制按钮或点卡片外面时关（v12.0：关闭按钮已删，
                    // 点卡片外面就能关；关闭是同步立即移除，不播动画——
                    // 160ms 淡出就是“关的时候闪一下”的元凶）。
                } catch (_: Exception) {
                }
            }
            captureFrostForRect(cardRect) { frost -> showOcrWithFrost(frost) }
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
     * v5.0：v4 没检查剪贴板是不是空的，也没检查节点支不支持粘贴，
     * 失败时只弹一句含糊的“已复制，到输入框粘贴”。本版：先查剪贴板
     * 有没有内容（空就明说“剪贴板是空的”），再查节点支不支持
     * ACTION_PASTE，performAction 的 true/false 和原因都记 Log、弹 toast。
     */
    private fun performPaste() {
        val hasClip = try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip
            clip != null && clip.itemCount > 0
        } catch (_: Exception) {
            false
        }
        if (!hasClip) {
            Toast.makeText(this, "剪贴板是空的", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "paste: clipboard empty")
            return
        }
        val root = rootInActiveWindow
        val target = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findEditableFocused(root)
        if (target == null) {
            Toast.makeText(this, "没找到输入框，先点一下输入框", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "paste: no editable focused node")
            return
        }
        try {
            target.refresh()
        } catch (_: Exception) {
        }
        val supported = try {
            target.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
        } catch (_: Exception) {
            true
        }
        if (!supported) {
            Toast.makeText(this, "这个输入框不支持粘贴", Toast.LENGTH_SHORT).show()
            Log.i("SnapCopyAction", "paste: node does not support ACTION_PASTE")
            return
        }
        val ok = try {
            target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (e: Exception) {
            Log.w("SnapCopyAction", "paste performAction threw", e)
            false
        }
        Log.i("SnapCopyAction", "paste: performAction=$ok")
        Toast.makeText(
            this,
            if (ok) "已粘贴" else "粘贴失败：这个输入框不支持粘贴",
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
