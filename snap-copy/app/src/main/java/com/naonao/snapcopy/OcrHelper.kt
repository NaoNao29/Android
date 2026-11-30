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
}
