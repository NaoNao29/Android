package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer

/**
 * OCR + 扫码（Snapper 3 式）：离线，不用联网。
 *
 * - OCR 用 ML Kit 中文识别（text-recognition-chinese 16.0.1，捆绑模型，
 *   首次用也不用下载）。回调在主线程。
 * - 扫码用 ZXing core 3.5.3，纯本地解码，只认 QR_CODE。
 * 两个依赖的版本都已在 Maven 上核实存在（见 app/build.gradle 注释）。
 */
object OcrHelper {

    /**
     * visionText 是 ML Kit 认出的完整结构（block → line → element → symbol，
     * 每个 symbol 都有 boundingBox）——词片按原文阅读顺序排、按字间距
     * 分词都要用它；只有它拿不到时才回退到纯文本的 segmentWords。
     */
    data class OcrResult(val text: String?, val qrText: String?, val visionText: Text? = null)

    /** 同步解二维码：有就返回内容，没有返回 null。图太大时先缩到 1200px 以内。 */
    fun decodeQr(bitmap: Bitmap): String? {
        return try {
            val scaled = if (bitmap.width > 1200 || bitmap.height > 1200) {
                val scale = 1200f / maxOf(bitmap.width, bitmap.height)
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                bitmap
            }
            val w = scaled.width
            val h = scaled.height
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
            val binary = BinaryBitmap(HybridBinarizer(source))
            val reader = MultiFormatReader().apply {
                setHints(
                    mapOf(
                        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
                    )
                )
            }
            val result = reader.decode(binary).text
            if (scaled != bitmap) scaled.recycle()
            result
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 先同步扫码，再异步 OCR，两个结果一起回调。
     * OCR 失败（比如模型异常）也不影响扫码结果，text 为空就表示没认出字。
     */
    fun recognizeAll(context: Context, bitmap: Bitmap, onResult: (OcrResult) -> Unit) {
        val qr = try {
            decodeQr(bitmap)
        } catch (_: Exception) {
            null
        }
        try {
            val recognizer = TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            )
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    val text = result.text.trim().ifEmpty { null }
                    onResult(OcrResult(text, qr, result))
                }
                .addOnFailureListener {
                    onResult(OcrResult(null, qr, null))
                }
        } catch (_: Exception) {
            onResult(OcrResult(null, qr, null))
        }
    }

    /**
     * v11.0：按原文阅读顺序分词——不用 segmentWords 那种“把整段文字
     * 当一维字符串切”的办法（它丢掉了位置信息，词片顺序只能等于
     * ML Kit 拼全文的顺序，行一多就容易乱），改用 symbol 的 boundingBox：
     * 1) 行排序：把所有 line 按 y 中心分带（同一带 = 同一行文字），
     *    带与带之间从上往下，带内按 x 从左往右——就是人眼读的顺序；
     * 2) 行内按 x 排 symbol；
     * 3) 按字间距成词：相邻两个字水平间距 > 0.5 个字宽就断词；中文和
     *    字母数字之间也断（“加班3小时”→ 加班 / 3 / 小时，和旧版一致）；
     *    数字、日期、URL、小数点里的 .-/:_ 只要前后都是字母数字就留在
     *    同一个词里（“2026-12-02”“12.5”“www.a.com”不断开）；
     *    中文标点（，。、！？；：等）贴在前一个词后面（复制出来标点还在），
     *    前面没词时自成一片。
     * 注意：这不是 NLP 分词器，只是按框和间距的确定性成词——比旧版
     * “长中文串一律 2 字切块”准得多（旧版会把“中华人民共和国”切成
     * “中华/人民/共和/国”这种错词），但语义切分（比如专有名词边界）
     * 仍然可能不准，不要声称完美。
     */
    fun tokensFromVisionText(visionText: Text): List<String> {
        data class Sym(val ch: Char, val box: Rect)
        // 1) 收集每一行的 symbol（字 + 框）
        val rawLines = mutableListOf<List<Sym>>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val syms = mutableListOf<Sym>()
                for (el in line.elements) {
                    if (el.symbols.isNotEmpty()) {
                        for (s in el.symbols) {
                            val ch = s.text.firstOrNull() ?: continue
                            val box = s.boundingBox ?: el.boundingBox ?: line.boundingBox
                                ?: continue
                            syms.add(Sym(ch, box))
                        }
                    } else {
                        // 极少数情况 element 没有 symbols：按字拆，共用 element 的框
                        val box = el.boundingBox ?: line.boundingBox ?: continue
                        for (ch in el.text) syms.add(Sym(ch, box))
                    }
                }
                if (syms.isNotEmpty()) rawLines.add(syms)
            }
        }
        if (rawLines.isEmpty()) return emptyList()
        // 2) 行排序：按 y 中心分带，带内按 x 排
        data class Line(val syms: List<Sym>, val centerY: Float, val centerX: Float)
        val lines = rawLines.map { syms ->
            val sorted = syms.sortedBy { it.box.left }
            val cy = sorted.map { it.box.centerY() }.average().toFloat()
            val cx = sorted.map { it.box.centerX() }.average().toFloat()
            Line(sorted, cy, cx)
        }
        val lineH = lines.map { line ->
            line.syms.map { it.box.height() }.average()
        }.average().takeIf { it > 0 } ?: 20.0
        val bands = mutableListOf<MutableList<Line>>()
        for (line in lines.sortedBy { it.centerY }) {
            val band = bands.lastOrNull()
            if (band != null &&
                kotlin.math.abs(line.centerY - band.map { it.centerY }.average()) < lineH * 0.5
            ) {
                band.add(line)
            } else {
                bands.add(mutableListOf(line))
            }
        }
        val orderedLines = bands.flatMap { band -> band.sortedBy { it.centerX } }
        // 3) 行内按间距成词
        val out = mutableListOf<String>()
        for (line in orderedLines) {
            val syms = line.syms
            val widths = syms.map { it.box.width().coerceAtLeast(1) }.sorted()
            val mw = widths[widths.size / 2].toFloat()
            val cur = StringBuilder()
            fun flush() {
                if (cur.isNotEmpty()) {
                    out.add(cur.toString())
                    cur.clear()
                }
            }
            var prev: Sym? = null
            for (sym in syms) {
                val ch = sym.ch
                if (ch.isWhitespace()) {
                    flush()
                    prev = null
                    continue
                }
                val p = prev
                if (p != null && cur.isNotEmpty()) {
                    val gap = sym.box.left - p.box.right
                    val typeSwitch = (isCjk(p.ch) != isCjk(ch)) &&
                        (p.ch.isLetterOrDigit() && ch.isLetterOrDigit())
                    // 数字里的连接符（2026-12-02、12.5、a.com）：前后都是
                    // 字母数字就不换词，留在同一个词里。
                    val innerConnector = ch in ".-_/:" && p.ch.isLetterOrDigit()
                    if (!innerConnector && (gap > mw * 0.5f || typeSwitch)) {
                        flush()
                    }
                }
                if (isPunctuation(ch) && cur.isEmpty()) {
                    // 行首标点：自成一片（前面没词可贴）
                    out.add(ch.toString())
                    prev = sym
                    continue
                }
                cur.append(ch)
                prev = sym
            }
            flush()
        }
        return out
    }

    /**
     * v3.0 简单分词：把 ML Kit 认出的整段文字切成可点选的词片。
     * 注意：这不是真正的 NLP 分词器，只是一个确定性切分规则——
     * 先按空白和标点切开，再把长的连续中文串按 2 字切块（余 3 字自成一片，
     * 避免最后剩 1 个单字），字母数字串保持原样（英文单词 / 数字不拆）。
     * 例如“今天加班3小时，很累”→ [今天, 加班, 3, 小时, 很累]。
     */
    fun segmentWords(text: String): List<String> {
        val out = mutableListOf<String>()
        val cjkRun = StringBuilder()
        val alnumRun = StringBuilder()
        fun flushCjk() {
            if (cjkRun.isEmpty()) return
            val run = cjkRun.toString()
            cjkRun.clear()
            if (run.length <= 4) {
                out.add(run)
            } else {
                var i = 0
                while (i < run.length) {
                    val remain = run.length - i
                    val take = if (remain == 3) 3 else minOf(2, remain)
                    out.add(run.substring(i, i + take))
                    i += take
                }
            }
        }
        fun flushAlnum() {
            if (alnumRun.isNotEmpty()) {
                out.add(alnumRun.toString())
                alnumRun.clear()
            }
        }
        for (ch in text) {
            when {
                ch.isWhitespace() || isPunctuation(ch) -> {
                    flushCjk()
                    flushAlnum()
                }
                isCjk(ch) -> {
                    flushAlnum()
                    cjkRun.append(ch)
                }
                ch.isLetterOrDigit() -> {
                    flushCjk()
                    alnumRun.append(ch)
                }
                else -> {
                    flushCjk()
                    flushAlnum()
                }
            }
        }
        flushCjk()
        flushAlnum()
        return out
    }

    private fun isCjk(ch: Char): Boolean {
        val block = Character.UnicodeBlock.of(ch)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES
    }

    private fun isPunctuation(ch: Char): Boolean {
        val type = Character.getType(ch)
        return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
            type == Character.DASH_PUNCTUATION.toInt() ||
            type == Character.START_PUNCTUATION.toInt() ||
            type == Character.END_PUNCTUATION.toInt() ||
            type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
            type == Character.OTHER_PUNCTUATION.toInt() ||
            type == Character.MATH_SYMBOL.toInt() ||
            type == Character.OTHER_SYMBOL.toInt()
    }
}
