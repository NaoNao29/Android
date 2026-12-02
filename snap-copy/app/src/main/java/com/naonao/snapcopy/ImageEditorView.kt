package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * v7.0：裁剪流程里的“编辑”——全屏图片编辑器。
 * 在裁出来的图的可变副本上画：文字 / 马赛克 / 涂鸦 / 箭头 / 形状 / 高亮。
 * 所有操作都记成 Op 列表（不直接改原图），render() 时把原图 + 全部
 * Op 画到一张新 Bitmap 上交回去；撤销就是删掉最后一个 Op。
 * 坐标一律用 Bitmap 坐标存，画的时候再按显示比例换算，所以 render
 * 出来的图和屏幕上看到的一致。
 * v12.0：高亮是选框聚光（用户纠正：不是荧光笔）——框内原亮度、
 * 框外变暗（见 HighlightOp / drawHighlightDim）。
 */
class ImageEditorView(context: Context, source: Bitmap) : View(context) {

    enum class Tool { TEXT, MOSAIC, DOODLE, ARROW, SHAPE, HIGHLIGHT }
    enum class ShapeKind { RECT, CIRCLE, LINE }

    /** v9.0：马赛克效果只剩两种——PIXEL 像素块 / GAUSSIAN 高斯模糊。
     * v8 的 FROSTED 磨砂和 BLUR 模糊都删了（用户点名要高斯模糊）。
     * 高斯不是“缩到 1/8 再放大”的缩放 trick，是 3 遍可分离 box blur
     * 近似高斯（见下面的 gaussianBitmapFor / boxBlur）。 */
    enum class MosaicEffect { PIXEL, GAUSSIAN }

    var tool: Tool = Tool.DOODLE
    /** v11.0：默认颜色从白色改成红色（所有带颜色的工具共用这一个默认值）。 */
    var strokeColor: Int = 0xFFFF5252.toInt()
    var strokeWidthDp: Float = 8f
    var shapeKind: ShapeKind = ShapeKind.RECT
    var mosaicEffect: MosaicEffect = MosaicEffect.PIXEL
    /** v11.0：矩形圆角（滑杆 0–40dp，默认 0 = 直角），画矩形时用。 */
    var rectCornerRadiusDp: Float = 0f
    /** v11.0：高斯模糊强度（滑杆 4–32，默认 12）= box blur 的半径
     * （1/4 分辨率下的 px）。改了就清缓存，下次画的时候按新半径重算。 */
    var gaussianRadius: Int = 12
        set(value) {
            val v = value.coerceIn(4, 32)
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** 文字工具点画布时回调（Bitmap 坐标），由外层弹输入框：
     * 先调 startLiveText 在画布上放一个空文字 Op，边打字边
     * updateLiveText 实时改它，确定 endLiveText(keep = true) 保留，
     * 取消 endLiveText(keep = false) 删掉。 */
    var onRequestText: ((Float, Float) -> Unit)? = null

    /** v11.0：传进来的图直接当底图用，不再 copy 一份——底图在
     * 整个编辑过程里只被读、从不被改（Op 都画在 render 的新图上），
     * 之前那份全尺寸 copy 白白占一次主线程（大图几十毫秒，点“编辑”
     * 延迟的一部分就来自它）。调用方把图交过来后就不要再 recycle 它。 */
    private val base: Bitmap = source

    // 马赛克用的像素化图：先缩到 1/16 再无滤镜放大回原尺寸，就是方块。
    private val mosaicBitmap: Bitmap by lazy {
        val small = Bitmap.createScaledBitmap(
            base, max(1, base.width / 16), max(1, base.height / 16), true
        )
        Bitmap.createScaledBitmap(small, base.width, base.height, false)
    }

    // v11.0：高斯模糊按半径缓存——每种半径只算一次（下采样 1/4 后
    // 3 遍 box blur 再放大回原尺寸），不同半径的笔画各用各的缓存；
    // 缓存最多留 3 种半径，多的淘汰并 recycle，免得大图一次占几十 MB。
    private val gaussianCache = LinkedHashMap<Int, Bitmap>()
    private fun gaussianBitmapFor(radius: Int): Bitmap {
        gaussianCache[radius]?.let { return it }
        var bmp = Bitmap.createScaledBitmap(
            base, max(1, base.width / 4), max(1, base.height / 4), true
        )
        repeat(3) { bmp = boxBlur(bmp, radius.coerceIn(4, 32)) }
        val out = Bitmap.createScaledBitmap(bmp, base.width, base.height, true)
        gaussianCache[radius] = out
        while (gaussianCache.size > 3) {
            val oldest = gaussianCache.entries.first()
            gaussianCache.remove(oldest.key)
            oldest.value.recycle()
        }
        return out
    }

    /** 一遍可分离 box blur：横向 + 纵向各一次滑动窗口均值滤波，O(w*h)。
     * 边缘用夹取复制（clamp），四个通道分别求和再除。 */
    private fun boxBlur(src: Bitmap, radius: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        val div = radius * 2 + 1
        // 横向：每行滑动窗口
        for (y in 0 until h) {
            val row = y * w
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = pixels[row + i.coerceIn(0, w - 1)]
                aSum += c ushr 24
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = ((aSum / div) shl 24) or ((rSum / div) shl 16) or
                    ((gSum / div) shl 8) or (bSum / div)
                val remove = pixels[row + (x - radius).coerceIn(0, w - 1)]
                val add = pixels[row + (x + radius + 1).coerceIn(0, w - 1)]
                aSum += (add ushr 24) - (remove ushr 24)
                rSum += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
                bSum += (add and 0xFF) - (remove and 0xFF)
            }
        }
        // 纵向：每列滑动窗口
        for (x in 0 until w) {
            var aSum = 0
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (i in -radius..radius) {
                val c = tmp[i.coerceIn(0, h - 1) * w + x]
                aSum += c ushr 24
                rSum += (c shr 16) and 0xFF
                gSum += (c shr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (y in 0 until h) {
                pixels[y * w + x] = ((aSum / div) shl 24) or ((rSum / div) shl 16) or
                    ((gSum / div) shl 8) or (bSum / div)
                val remove = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                val add = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                aSum += (add ushr 24) - (remove ushr 24)
                rSum += ((add shr 16) and 0xFF) - ((remove shr 16) and 0xFF)
                gSum += ((add shr 8) and 0xFF) - ((remove shr 8) and 0xFF)
                bSum += (add and 0xFF) - (remove and 0xFF)
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }

    private sealed class Op
    private data class StrokeOp(val points: MutableList<PointF>, val color: Int, val widthPx: Float) : Op()
    private data class MosaicOp(
        val points: MutableList<PointF>, val brushPx: Float,
        val effect: MosaicEffect,
        /** v11.0：这笔落笔时的高斯半径——滑杆后来改了，已画的笔画不变。 */
        val radiusPx: Int = 12
    ) : Op()
    private data class ArrowOp(val from: PointF, val to: PointF, val color: Int, val widthPx: Float) : Op()
    private data class ShapeOp(
        val kind: ShapeKind, val rect: RectF, val color: Int, val widthPx: Float,
        /** v8.0：直线才有值——起点/当前点原样存（见下面直线 bug 的修法）。 */
        val lineFrom: PointF? = null,
        val lineTo: PointF? = null,
        /** v11.0：矩形才有值——落笔时的圆角半径（Bitmap px）。 */
        val cornerRadiusPx: Float = 0f
    ) : Op()
    private data class TextOp(
        /** v11.0：var——实时文字预览要边打字边改它（见 startLiveText）。 */
        var text: String, var x: Float, var y: Float, var sizePx: Float, val color: Int
    ) : Op()
    /**
     * v12.0：高亮框（选框聚光，不是荧光笔）——rect 是 var，框要能
     * 移动/改大小。亮区 = 全部高亮框的并集，框外全部变暗
     * （见 drawHighlightDim）。支持多个框。
     */
    private data class HighlightOp(var rect: RectF) : Op()

    private val ops = mutableListOf<Op>()

    // 显示换算：图按 fit-center 摆在 View 里。
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    // 正在画的临时状态（还没提交成 Op）。
    private var activeStroke: StrokeOp? = null
    private var activeMosaic: MosaicOp? = null
    private var arrowFrom: PointF? = null
    private var arrowTo: PointF? = null
    private var shapeStart: PointF? = null
    private var shapeRect: RectF? = null
    /** v8.0：直线预览的起点/当前点（原样存，不归一化成矩形）。 */
    private var lineFrom: PointF? = null
    private var lineTo: PointF? = null
    private var dragText: TextOp? = null
    private var lastText: TextOp? = null
    // v12.0：高亮框的拖动状态——0 新建 / 1 移动 / 2 改大小；
    // 改大小时 highlightDragCorner 是拖的角（0 左上 / 1 右上 /
    // 2 右下 / 3 左下），对角不动。
    private var highlightDragOp: HighlightOp? = null
    private var highlightDragMode = 0
    private var highlightDragCorner = 0
    private var highlightDragStart = PointF()
    private var highlightStartRect = RectF()

    private fun density(): Float = resources.displayMetrics.density

    /** 屏幕上 1dp 对应多少 Bitmap 像素（图被缩放显示时要换算）。 */
    private fun dpToBitmapPx(dp: Float): Float = dp * density() / scale

    private fun toBitmapCoords(e: MotionEvent): PointF =
        PointF((e.x - offsetX) / scale, (e.y - offsetY) / scale)

    // v11.0：实时文字预览——点画布后立刻在画布上放一个空文字 Op，
    // 输入框每敲一个字就 updateLiveText 改它、invalidate 重画，
    // 打的字直接长在画布上，不用等弹窗关了才出现；确定保留，取消删掉。
    // 旧流程（addText 只在弹窗“确定”后调）就是用户说的 bug：点了
    // 文字工具什么都加不上，关了弹窗文字才突然冒出来。
    // （旧的 addText 已删，文字只走 startLiveText/updateLiveText/endLiveText。）
    private var liveText: TextOp? = null

    fun startLiveText(x: Float, y: Float) {
        val op = TextOp(
            "", x, y,
            max(24f, base.width * 0.05f),
            strokeColor
        )
        ops.add(op)
        liveText = op
        lastText = op
        invalidate()
    }

    fun updateLiveText(text: String) {
        liveText?.let {
            it.text = text
            invalidate()
        }
    }

    fun endLiveText(keep: Boolean) {
        val op = liveText ?: return
        liveText = null
        if (!keep) {
            ops.remove(op)
            if (lastText === op) lastText = ops.filterIsInstance<TextOp>().lastOrNull()
        }
        invalidate()
    }

    /** A− / A＋：把最近放的一个文字放大/缩小一档（×1.2 或 ÷1.2）。 */
    fun adjustSelectedTextSize(delta: Int) {
        val op = lastText ?: return
        val factor = if (delta > 0) 1.2f else 1f / 1.2f
        op.sizePx = (op.sizePx * factor).coerceIn(16f, 400f)
        invalidate()
    }

    fun undo() {
        if (ops.isNotEmpty()) {
            val removed = ops.removeAt(ops.size - 1)
            if (removed === lastText) lastText = ops.filterIsInstance<TextOp>().lastOrNull()
            invalidate()
        }
    }

    /** 把原图 + 全部 Op 画到一张新图上（调用方负责 recycle）。 */
    fun render(): Bitmap {
        val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawBitmap(base, 0f, 0f, null)
        for (op in ops) drawOp(c, op)
        // v12.0：高亮的暗层画在全部 Op 之后（最上层）——框外的图和
        // 标注一起变暗，框内保持原亮度（见 drawHighlightDim）。
        drawHighlightDim(c)
        return out
    }

    /**
     * v12.0：高亮是选框聚光（用户纠正：不是荧光笔）——框内原亮度、
     * 框外变暗。所有高亮框的并集是亮区，其余全部盖一层 55% 黑
     * （EVEN_ODD 填充：整图矩形 + 每个框矩形，框内就是洞）；
     * 框边描一圈细白边，框才看得见。画在全部 Op 之后（最上层），
     * render() 和 onDraw() 都调它。
     */
    private fun drawHighlightDim(canvas: Canvas) {
        val boxes = ops.filterIsInstance<HighlightOp>().map { it.rect }
        if (boxes.isEmpty()) return
        val path = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(0f, 0f, base.width.toFloat(), base.height.toFloat(), Path.Direction.CW)
            for (r in boxes) addRect(r, Path.Direction.CW)
        }
        val dimPaint = Paint().apply {
            color = 0x8C000000.toInt() // 55% 黑
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        canvas.drawPath(path, dimPaint)
        val edgePaint = Paint().apply {
            color = 0xCCFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = max(2f, dpToBitmapPx(2f))
            isAntiAlias = true
        }
        for (r in boxes) canvas.drawRect(r, edgePaint)
    }

    /**
     * v12.0：高亮框的命中检测——角附近（24 Bitmap px 内）是改大小，
     * 框内是移动，框外是新建。返回 (op, 模式, 角下标)，角下标
     * 0 左上 / 1 右上 / 2 右下 / 3 左下；框外返回 null。
     */
    private fun hitHighlight(p: PointF): Triple<HighlightOp, Int, Int>? {
        val tol = dpToBitmapPx(24f)
        for (i in ops.indices.reversed()) {
            val op = ops[i] as? HighlightOp ?: continue
            val r = op.rect
            val corners = arrayOf(
                PointF(r.left, r.top), PointF(r.right, r.top),
                PointF(r.right, r.bottom), PointF(r.left, r.bottom)
            )
            for (c in corners.indices) {
                if (hypot(p.x - corners[c].x, p.y - corners[c].y) <= tol) {
                    return Triple(op, 2, c)
                }
            }
            if (r.contains(p.x, p.y)) return Triple(op, 1, -1)
        }
        return null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == 0 || h == 0) return
        scale = min(w.toFloat() / base.width, h.toFloat() / base.height)
        offsetX = (w - base.width * scale) / 2f
        offsetY = (h - base.height * scale) / 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawBitmap(base, null, RectF(offsetX, offsetY, offsetX + base.width * scale, offsetY + base.height * scale), null)
        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)
        for (op in ops) drawOp(canvas, op)
        activeStroke?.let { drawOp(canvas, it) }
        activeMosaic?.let { drawOp(canvas, it) }
        if (arrowFrom != null && arrowTo != null) {
            drawArrow(canvas, arrowFrom!!, arrowTo!!, strokeColor, dpToBitmapPx(strokeWidthDp))
        }
        // v8.0：直线预览直接画起点→当前点，不走归一化矩形（见 drawShape）。
        if (shapeKind == ShapeKind.LINE && lineFrom != null && lineTo != null) {
            val paint = Paint().apply {
                color = strokeColor
                style = Paint.Style.STROKE
                strokeWidth = dpToBitmapPx(strokeWidthDp)
                strokeCap = Paint.Cap.ROUND
                isAntiAlias = true
            }
            canvas.drawLine(lineFrom!!.x, lineFrom!!.y, lineTo!!.x, lineTo!!.y, paint)
        } else {
            shapeRect?.let {
                // v11.0：矩形预览也带当前圆角（和落笔后的 Op 一致）。
                drawShape(
                    canvas, shapeKind, it, strokeColor, dpToBitmapPx(strokeWidthDp),
                    cornerRadiusPx = if (shapeKind == ShapeKind.RECT) {
                        dpToBitmapPx(rectCornerRadiusDp)
                    } else 0f
                )
            }
        }
        // v12.0：高亮的暗层画在最上层（框外变暗，框内原亮度）。
        drawHighlightDim(canvas)
        canvas.restore()
    }

    private fun drawOp(canvas: Canvas, op: Op) {
        when (op) {
            is StrokeOp -> {
                if (op.points.size < 2) return
                val paint = Paint().apply {
                    color = op.color
                    style = Paint.Style.STROKE
                    strokeWidth = op.widthPx
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                    isAntiAlias = true
                }
                val path = Path().apply {
                    moveTo(op.points[0].x, op.points[0].y)
                    for (i in 1 until op.points.size) lineTo(op.points[i].x, op.points[i].y)
                }
                canvas.drawPath(path, paint)
            }
            is MosaicOp -> {
                // v11.0：波浪线的根因——旧版把刷子划过的每个点各画一个圆片
                //   path.addCircle(p.x, p.y, brushPx / 2f, CW)
                // 再拼成一条带子裁剪：点是每隔 brushPx/3 才记一个，圆片拼
                // 出来的带子边缘全是扇贝状的凸起，手指一抖就是一条波浪线
                // （图二那条绿波浪就是这么来的）。修法：把全部点连成一条
                // 连续的 Path，用 ROUND 粗线描边再取填充轮廓（getFillPath），
                // 裁剪成这条光滑的带子再画模糊图——边缘平滑、两头是圆的，
                // 带子宽度全程均匀。只点一下没拖动时（1 个点）仍用圆片。
                if (op.points.size < 2) {
                    val path = Path()
                    for (p in op.points) {
                        path.addCircle(p.x, p.y, op.brushPx / 2f, Path.Direction.CW)
                    }
                    canvas.save()
                    canvas.clipPath(path)
                    when (op.effect) {
                        MosaicEffect.PIXEL -> canvas.drawBitmap(mosaicBitmap, 0f, 0f, null)
                        MosaicEffect.GAUSSIAN -> canvas.drawBitmap(
                            gaussianBitmapFor(op.radiusPx), 0f, 0f, null
                        )
                    }
                    canvas.restore()
                    return
                }
                val stroke = Path().apply {
                    moveTo(op.points[0].x, op.points[0].y)
                    for (i in 1 until op.points.size) lineTo(op.points[i].x, op.points[i].y)
                }
                val strokePaint = Paint().apply {
                    style = Paint.Style.STROKE
                    strokeWidth = op.brushPx
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val band = Path()
                strokePaint.getFillPath(stroke, band)
                canvas.save()
                canvas.clipPath(band)
                when (op.effect) {
                    MosaicEffect.PIXEL -> canvas.drawBitmap(mosaicBitmap, 0f, 0f, null)
                    MosaicEffect.GAUSSIAN -> canvas.drawBitmap(
                        gaussianBitmapFor(op.radiusPx), 0f, 0f, null
                    )
                }
                canvas.restore()
            }
            is ArrowOp -> drawArrow(canvas, op.from, op.to, op.color, op.widthPx)
            is ShapeOp -> drawShape(
                canvas, op.kind, op.rect, op.color, op.widthPx,
                op.lineFrom, op.lineTo, op.cornerRadiusPx
            )
            is TextOp -> {
                val paint = Paint().apply {
                    color = op.color
                    textSize = op.sizePx
                    isAntiAlias = true
                }
                canvas.drawText(op.text, op.x, op.y, paint)
            }
            is HighlightOp -> {
                // 亮区由 drawHighlightDim 统一画（多框取并集），这里不单画。
            }
        }
    }

    private fun drawArrow(canvas: Canvas, from: PointF, to: PointF, color: Int, widthPx: Float) {
        val paint = Paint().apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = widthPx
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }
        canvas.drawLine(from.x, from.y, to.x, to.y, paint)
        val len = hypot(to.x - from.x, to.y - from.y)
        if (len < 4f) return
        val angle = atan2(to.y - from.y, to.x - from.x)
        val headLen = min(len * 0.3f, max(24f, base.width * 0.03f))
        val spread = 0.45f // 约 26°
        val p1 = PointF(
            (to.x - headLen * cos(angle - spread)).toFloat(),
            (to.y - headLen * sin(angle - spread)).toFloat()
        )
        val p2 = PointF(
            (to.x - headLen * cos(angle + spread)).toFloat(),
            (to.y - headLen * sin(angle + spread)).toFloat()
        )
        canvas.drawLine(to.x, to.y, p1.x, p1.y, paint)
        canvas.drawLine(to.x, to.y, p2.x, p2.y, paint)
    }

    private fun drawShape(
        canvas: Canvas, kind: ShapeKind, rect: RectF, color: Int, widthPx: Float,
        lineFrom: PointF? = null, lineTo: PointF? = null,
        /** v11.0：矩形的圆角半径（Bitmap px），0 = 直角。 */
        cornerRadiusPx: Float = 0f
    ) {
        val paint = Paint().apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = widthPx
            // v11.0：直线两头圆角——之前画形状的 paint 没设 strokeCap，
            // 直线两头是平切的；现在 ROUND，两头和涂鸦、箭头一样圆。
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            isAntiAlias = true
        }
        when (kind) {
            // v11.0：矩形按圆角半径画（drawRoundRect，半径 0 就是直角矩形）。
            ShapeKind.RECT -> canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, paint)
            ShapeKind.CIRCLE -> canvas.drawOval(rect, paint)
            // v8.0：直线的 bug 在这里——旧版画的是
            //   canvas.drawLine(rect.left, rect.top, rect.right, rect.bottom, paint)
            // 而 rect 是 MOVE 里把起点和当前点归一化成的矩形
            //   RectF(min(s.x, p.x), min(s.y, p.y), max(s.x, p.x), max(s.y, p.y))
            // 所以不管往哪个方向拖，画出来的永远是矩形左上→右下的 ↘ 对角线
            // （往右上 ↗ 拖也画 ↘）。修法：ShapeOp 另存起点/当前点原样
            // （lineFrom/lineTo），直线直接画这两点；矩形/圆形仍用归一化矩形。
            ShapeKind.LINE -> if (lineFrom != null && lineTo != null) {
                canvas.drawLine(lineFrom.x, lineFrom.y, lineTo.x, lineTo.y, paint)
            } else {
                canvas.drawLine(rect.left, rect.top, rect.right, rect.bottom, paint)
            }
        }
    }

    private fun hitText(p: PointF): TextOp? {
        // 从后往前找（后放的在上面），点在文字框附近 20 Bitmap px 内就算点中。
        val paint = Paint()
        for (i in ops.indices.reversed()) {
            val op = ops[i]
            if (op !is TextOp) continue
            paint.textSize = op.sizePx
            val w = paint.measureText(op.text)
            val bounds = RectF(op.x - 20f, op.y - op.sizePx - 20f, op.x + w + 20f, op.y + 20f)
            if (bounds.contains(p.x, p.y)) return op
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val p = toBitmapCoords(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                when (tool) {
                    Tool.TEXT -> {
                        val hit = hitText(p)
                        if (hit != null) {
                            dragText = hit
                            lastText = hit
                        } else {
                            onRequestText?.invoke(p.x, p.y)
                        }
                    }
                    Tool.DOODLE -> {
                        activeStroke = StrokeOp(
                            mutableListOf(p), strokeColor, dpToBitmapPx(strokeWidthDp)
                        )
                    }
                    Tool.MOSAIC -> {
                        activeMosaic = MosaicOp(
                            mutableListOf(p), dpToBitmapPx(strokeWidthDp) * 3f,
                            mosaicEffect, gaussianRadius
                        )
                    }
                    Tool.ARROW -> arrowFrom = p
                    Tool.SHAPE -> {
                        shapeStart = p
                        lineFrom = null
                        lineTo = null
                    }
                    Tool.HIGHLIGHT -> {
                        // v12.0：高亮是选框——点在已有框的角上是改大小，
                        // 框内是移动，框外是新建一个框。
                        val hit = hitHighlight(p)
                        if (hit != null) {
                            highlightDragOp = hit.first
                            highlightDragMode = hit.second
                            highlightDragCorner = hit.third
                            highlightDragStart = PointF(p.x, p.y)
                            highlightStartRect = RectF(hit.first.rect)
                        } else {
                            // 新框：先放一个空框进 ops（拖的过程中就能预览，
                            // 松手太小就删掉；撤销也按 Op 走）。
                            val op = HighlightOp(RectF(p.x, p.y, p.x, p.y))
                            ops.add(op)
                            highlightDragOp = op
                            highlightDragMode = 0
                            highlightDragStart = PointF(p.x, p.y)
                            highlightStartRect = RectF(op.rect)
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                dragText?.let {
                    it.x = p.x
                    it.y = p.y
                    invalidate()
                    return true
                }
                activeStroke?.let {
                    val last = it.points.last()
                    if (hypot(p.x - last.x, p.y - last.y) > 2f) it.points.add(p)
                    invalidate()
                    return true
                }
                activeMosaic?.let {
                    val last = it.points.last()
                    if (hypot(p.x - last.x, p.y - last.y) > it.brushPx / 3f) it.points.add(p)
                    invalidate()
                    return true
                }
                if (arrowFrom != null) {
                    arrowTo = p
                    invalidate()
                    return true
                }
                if (shapeStart != null) {
                    val s = shapeStart!!
                    if (shapeKind == ShapeKind.LINE) {
                        // v8.0：直线不归一化成矩形——起点/当前点原样存，
                        // 画的就是按下点 → 当前点。归一化会丢方向（见 drawShape）。
                        lineFrom = s
                        lineTo = p
                        shapeRect = null
                    } else {
                        shapeRect = RectF(
                            min(s.x, p.x), min(s.y, p.y), max(s.x, p.x), max(s.y, p.y)
                        )
                    }
                    invalidate()
                    return true
                }
                highlightDragOp?.let { op ->
                    when (highlightDragMode) {
                        0 -> {
                            // 新框：起点 ↔ 当前点归一化成矩形。
                            val s = highlightDragStart
                            op.rect.set(
                                min(s.x, p.x), min(s.y, p.y), max(s.x, p.x), max(s.y, p.y)
                            )
                        }
                        1 -> {
                            // 移动：整个框跟着手指走（不改大小）。
                            val dx = p.x - highlightDragStart.x
                            val dy = p.y - highlightDragStart.y
                            op.rect.set(highlightStartRect)
                            op.rect.offset(dx, dy)
                        }
                        2 -> {
                            // 改大小：拖的那个角跟手指走，对角不动。
                            val r = RectF(highlightStartRect)
                            when (highlightDragCorner) {
                                0 -> {
                                    r.left = p.x
                                    r.top = p.y
                                }
                                1 -> {
                                    r.right = p.x
                                    r.top = p.y
                                }
                                2 -> {
                                    r.right = p.x
                                    r.bottom = p.y
                                }
                                3 -> {
                                    r.left = p.x
                                    r.bottom = p.y
                                }
                            }
                            op.rect.set(
                                min(r.left, r.right), min(r.top, r.bottom),
                                max(r.left, r.right), max(r.top, r.bottom)
                            )
                        }
                    }
                    invalidate()
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragText = null
                activeStroke?.let { ops.add(it) }
                activeStroke = null
                activeMosaic?.let { ops.add(it) }
                activeMosaic = null
                val from = arrowFrom
                val to = arrowTo
                if (from != null && to != null &&
                    hypot(to.x - from.x, to.y - from.y) > 8f
                ) {
                    ops.add(ArrowOp(from, to, strokeColor, dpToBitmapPx(strokeWidthDp)))
                }
                arrowFrom = null
                arrowTo = null
                val rect = shapeRect
                if (shapeKind == ShapeKind.LINE) {
                    // v8.0：直线按两点长度判有效，起点/当前点原样存进 Op。
                    val lf = lineFrom
                    val lt = lineTo
                    if (lf != null && lt != null &&
                        hypot(lt.x - lf.x, lt.y - lf.y) > 8f
                    ) {
                        ops.add(
                            ShapeOp(
                                shapeKind,
                                RectF(min(lf.x, lt.x), min(lf.y, lt.y), max(lf.x, lt.x), max(lf.y, lt.y)),
                                strokeColor, dpToBitmapPx(strokeWidthDp), lf, lt
                            )
                        )
                    }
                } else if (rect != null && (rect.width() > 8f || rect.height() > 8f)) {
                    // v11.0：矩形把落笔时的圆角存进 Op（之后滑杆再改也不影响已画的）。
                    ops.add(
                        ShapeOp(
                            shapeKind, rect, strokeColor, dpToBitmapPx(strokeWidthDp),
                            cornerRadiusPx = if (shapeKind == ShapeKind.RECT) {
                                dpToBitmapPx(rectCornerRadiusDp)
                            } else 0f
                        )
                    )
                }
                shapeStart = null
                shapeRect = null
                lineFrom = null
                lineTo = null
                highlightDragOp?.let { op ->
                    // 新框太小（点一下没拖）就删掉，不留一个点大的框。
                    if (highlightDragMode == 0 &&
                        op.rect.width() < 8f && op.rect.height() < 8f
                    ) {
                        ops.remove(op)
                    }
                }
                highlightDragOp = null
                highlightDragMode = 0
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
