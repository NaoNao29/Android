package com.naonao.snapcopy

import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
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

    data class OcrResult(val text: String?, val qrText: String?)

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
                    onResult(OcrResult(text, qr))
                }
                .addOnFailureListener {
                    onResult(OcrResult(null, qr))
                }
        } catch (_: Exception) {
            onResult(OcrResult(null, qr))
        }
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
