package com.realcheck.wechat.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.realcheck.wechat.checker.ScreenSnapshot
import com.realcheck.wechat.checker.UiBounds
import com.realcheck.wechat.checker.UiElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 离线中文 OCR 引擎：
 * 1. 按需降采样（RGB_565 + inSampleSize=2）将单帧解码内存从 ~12.8MB 压至 ~1.6MB（-87.5%），
 *    并将识别坐标精确映射回原始分辨率；
 * 2. 黑屏/防截屏判定采用 inSampleSize=8 + 批量 getPixels()，单帧仅 ~100KB 且消除万次 JNI getPixel 调用；
 * 3. 支持任务结束后 release() 主动释放 ML Kit Native 权重，闲置时零模型内存常驻。
 */
class OnDeviceOcrEngine {

    private val lock = Any()

    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getOrCreateRecognizer(): TextRecognizer {
        recognizer?.let { return it }
        synchronized(lock) {
            recognizer?.let { return it }
            return TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).also {
                recognizer = it
            }
        }
    }

    private fun computeMeanLumaFast(bitmap: Bitmap): Float {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0f
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val step = maxOf(1, pixels.size / 4096)
        var sum = 0L
        var count = 0
        var i = 0
        while (i < pixels.size) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            sum += (r + g + b)
            count++
            i += step
        }
        return if (count > 0) (sum.toDouble() / (count * 3.0)).toFloat() else 0f
    }

    suspend fun isFileSecureOrBlack(pngFile: File?): Boolean = withContext(Dispatchers.IO) {
        if (pngFile == null || !pngFile.exists() || pngFile.length() < 16) return@withContext true
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 8
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeFile(pngFile.absolutePath, opts) ?: return@withContext true
        return@withContext try {
            computeMeanLumaFast(bmp) < 2.5f
        } finally {
            bmp.recycle()
        }
    }

    suspend fun analyzeScreenFile(
        pngFile: File?,
        cropYRatio: Pair<Float, Float>? = null
    ): ScreenSnapshot = withContext(Dispatchers.IO) {
        if (pngFile == null || !pngFile.exists() || pngFile.length() < 16) {
            return@withContext ScreenSnapshot(
                elements = emptyList(),
                isSecureOrBlack = true,
                meanLuma = 0f,
                captureNote = "screencap 未返回有效图像（可能处于 FLAG_SECURE 防截屏页面）"
            )
        }

        // 阶段 1：仅读取原始尺寸（零像素分配）
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(pngFile.absolutePath, boundsOpts)
        val origW = boundsOpts.outWidth
        val origH = boundsOpts.outHeight
        if (origW <= 0 || origH <= 0) {
            return@withContext ScreenSnapshot(
                elements = emptyList(),
                isSecureOrBlack = true,
                meanLuma = 0f,
                captureNote = "截屏 PNG 解码失败（可能处于 FLAG_SECURE 防截屏页面）"
            )
        }

        // 阶段 2：按目标宽 ~640~900px 降采样解码（RGB_565 内存减半，inSampleSize=2 面积降 75%）
        val sampleSize = if (origW >= 960) 2 else 1
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val sampledBitmap = BitmapFactory.decodeFile(pngFile.absolutePath, decodeOpts)
            ?: return@withContext ScreenSnapshot(
                elements = emptyList(),
                isSecureOrBlack = true,
                meanLuma = 0f,
                captureNote = "截屏 PNG 解码失败（可能处于 FLAG_SECURE 防截屏页面）"
            )

        try {
            val meanLuma = computeMeanLumaFast(sampledBitmap)
            if (meanLuma < 2.5f) {
                return@withContext ScreenSnapshot(
                    elements = emptyList(),
                    isSecureOrBlack = true,
                    meanLuma = meanLuma,
                    width = origW,
                    height = origH,
                    captureNote = "截屏为纯黑画面 (mean_luma=${"%.2f".format(meanLuma)}，由支付安全防截屏导致)"
                )
            }

            val sw = sampledBitmap.width
            val sh = sampledBitmap.height
            val scaleX = origW.toFloat() / sw.toFloat()
            val scaleY = origH.toFloat() / sh.toFloat()

            var yOffsetSampled = 0
            val inferBitmap: Bitmap
            val ownsInferBitmap: Boolean
            if (cropYRatio != null) {
                val y1 = (sh * cropYRatio.first).toInt().coerceIn(0, sh - 1)
                val y2 = (sh * cropYRatio.second).toInt().coerceIn(y1 + 1, sh)
                inferBitmap = Bitmap.createBitmap(sampledBitmap, 0, y1, sw, y2 - y1)
                yOffsetSampled = y1
                ownsInferBitmap = true
            } else {
                inferBitmap = sampledBitmap
                ownsInferBitmap = false
            }

            try {
                val result = recognizeBitmap(inferBitmap)
                val elements = ArrayList<UiElement>(32)
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.trim()
                        val box = line.boundingBox ?: continue
                        if (txt.isEmpty()) continue
                        val mapped = UiBounds(
                            (box.left * scaleX).toInt().coerceIn(0, origW),
                            ((box.top + yOffsetSampled) * scaleY).toInt().coerceIn(0, origH),
                            (box.right * scaleX).toInt().coerceIn(0, origW),
                            ((box.bottom + yOffsetSampled) * scaleY).toInt().coerceIn(0, origH)
                        )
                        if (mapped.width <= 0 || mapped.height <= 0) continue
                        elements.add(UiElement(text = txt, bounds = mapped))
                    }
                }
                ScreenSnapshot(
                    elements = elements,
                    isSecureOrBlack = false,
                    meanLuma = meanLuma,
                    width = origW,
                    height = origH
                )
            } finally {
                if (ownsInferBitmap) {
                    inferBitmap.recycle()
                }
            }
        } finally {
            sampledBitmap.recycle()
        }
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap): Text = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        getOrCreateRecognizer().process(image)
            .addOnSuccessListener { text ->
                if (cont.isActive) cont.resume(text)
            }
            .addOnFailureListener { exc ->
                if (cont.isActive) cont.resumeWithException(exc)
            }
    }

    /** 主动释放 ML Kit Native 识别器与中文模型内存，下次识别时按需懒加载重建。 */
    fun close() {
        synchronized(lock) {
            runCatching { recognizer?.close() }
            recognizer = null
        }
    }
}
