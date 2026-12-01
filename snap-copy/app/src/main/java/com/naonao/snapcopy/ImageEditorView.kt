package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
 * 在裁出来的图的可变副本上画：文字 / 马赛克 / 涂鸦 / 箭头 / 形状。
 * 所有操作都记成 Op 列表（不直接改原图），render() 时把原图 + 全部
 * Op 画到一张新 Bitmap 上交回去；撤销就是删掉最后一个 Op。
 * 坐标一律用 Bitmap 坐标存，画的时候再按显示比例换算，所以 render
 * 出来的图和屏幕上看到的一致。
 */
class ImageEditorView(context: Context, source: Bitmap) : View(context) {

    enum class Tool { TEXT, MOSAIC, DOODLE, ARROW, SHAPE }
    enum class ShapeKind { RECT, CIRCLE, LINE }

    var tool: Tool = Tool.DOODLE
    var strokeColor: Int = Color.WHITE
    var strokeWidthDp: Float = 8f
    var shapeKind: ShapeKind = ShapeKind.RECT

    /** 文字工具点画布时回调（Bitmap 坐标），由外层弹输入框，输完调 addText。 */
    var onRequestText: ((Float, Float) -> Unit)? = null

    private val base: Bitmap = source.copy(Bitmap.Config.ARGB_8888, true)

    // 马赛克用的像素化图：先缩到 1/16 再无滤镜放大回原尺寸，就是方块。
    private val mosaicBitmap: Bitmap by lazy {
        val small = Bitmap.createScaledBitmap(
            base, max(1, base.width / 16), max(1, base.height / 16), true
        )
        Bitmap.createScaledBitmap(small, base.width, base.height, false)
    }

    private sealed class Op
    private data class StrokeOp(val points: MutableList<PointF>, val color: Int, val widthPx: Float) : Op()
    private data class MosaicOp(val points: MutableList<PointF>, val brushPx: Float) : Op()
    private data class ArrowOp(val from: PointF, val to: PointF, val color: Int, val widthPx: Float) : Op()
    private data class ShapeOp(val kind: ShapeKind, val rect: RectF, val color: Int, val widthPx: Float) : Op()
    private data class TextOp(
        val text: String, var x: Float, var y: Float, var sizePx: Float, val color: Int
    ) : Op()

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
    private var dragText: TextOp? = null
    private var lastText: TextOp? = null

    private fun density(): Float = resources.displayMetrics.density

    /** 屏幕上 1dp 对应多少 Bitmap 像素（图被缩放显示时要换算）。 */
    private fun dpToBitmapPx(dp: Float): Float = dp * density() / scale

    private fun toBitmapCoords(e: MotionEvent): PointF =
        PointF((e.x - offsetX) / scale, (e.y - offsetY) / scale)

    fun addText(text: String, x: Float, y: Float) {
        val op = TextOp(
            text, x, y,
            max(24f, base.width * 0.05f),
            strokeColor
        )
        ops.add(op)
        lastText = op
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
        return out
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
        shapeRect?.let {
            drawShape(canvas, shapeKind, it, strokeColor, dpToBitmapPx(strokeWidthDp))
        }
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
                // 每一点画一个像素化图的圆形切片，刷子划过的地方就打码。
                val path = Path()
                for (p in op.points) {
                    path.addCircle(p.x, p.y, op.brushPx / 2f, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(path)
                canvas.drawBitmap(mosaicBitmap, 0f, 0f, null)
                canvas.restore()
            }
            is ArrowOp -> drawArrow(canvas, op.from, op.to, op.color, op.widthPx)
            is ShapeOp -> drawShape(canvas, op.kind, op.rect, op.color, op.widthPx)
            is TextOp -> {
                val paint = Paint().apply {
                    color = op.color
                    textSize = op.sizePx
                    isAntiAlias = true
                }
                canvas.drawText(op.text, op.x, op.y, paint)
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

    private fun drawShape(canvas: Canvas, kind: ShapeKind, rect: RectF, color: Int, widthPx: Float) {
        val paint = Paint().apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = widthPx
            isAntiAlias = true
        }
        when (kind) {
            ShapeKind.RECT -> canvas.drawRect(rect, paint)
            ShapeKind.CIRCLE -> canvas.drawOval(rect, paint)
            ShapeKind.LINE -> canvas.drawLine(rect.left, rect.top, rect.right, rect.bottom, paint)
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
                            mutableListOf(p), dpToBitmapPx(strokeWidthDp) * 3f
                        )
                    }
                    Tool.ARROW -> arrowFrom = p
                    Tool.SHAPE -> shapeStart = p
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
                    shapeRect = RectF(
                        min(s.x, p.x), min(s.y, p.y), max(s.x, p.x), max(s.y, p.y)
                    )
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
                if (rect != null && (rect.width() > 8f || rect.height() > 8f)) {
                    ops.add(ShapeOp(shapeKind, rect, strokeColor, dpToBitmapPx(strokeWidthDp)))
                }
                shapeStart = null
                shapeRect = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
