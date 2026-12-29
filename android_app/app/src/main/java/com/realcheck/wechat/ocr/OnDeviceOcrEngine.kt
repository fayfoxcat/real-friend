package com.realcheck.wechat.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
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
 * 1. 文字识别保持原生清晰度（RGB_565 降 50% 内存且不模糊底部小号 Tab 字体）；
 *    带 cropYRatio 局部裁剪时使用 BitmapRegionDecoder 仅解码目标区域，进一步降低峰值内存；
 * 2. 黑屏/防截屏判定采用 inSampleSize=8 + 批量 getPixels()，单帧仅 ~100KB 且消除万次 JNI getPixel 调用；
 * 3. 支持任务结束后 close() 主动释放 ML Kit Native 权重，闲置时零模型内存常驻。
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

        // 阶段 2：先用 1/8 缩略图极速判黑（~100KB），避免纯黑支付安全页分配全尺寸位图
        val lumaOpts = BitmapFactory.Options().apply {
            inSampleSize = 8
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val thumbBmp = BitmapFactory.decodeFile(pngFile.absolutePath, lumaOpts)
            ?: return@withContext ScreenSnapshot(
                elements = emptyList(),
                isSecureOrBlack = true,
                meanLuma = 0f,
                captureNote = "截屏 PNG 解码失败（可能处于 FLAG_SECURE 防截屏页面）"
            )
        val meanLuma = try {
            computeMeanLumaFast(thumbBmp)
        } finally {
            thumbBmp.recycle()
        }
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

        // 阶段 3：保持原生清晰度 RGB_565 解码（局部裁剪优先使用 BitmapRegionDecoder 节省内存）
        var yOffset = 0
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = 1
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val inferBitmap: Bitmap = if (cropYRatio != null) {
            val y1 = (origH * cropYRatio.first).toInt().coerceIn(0, origH - 1)
            val y2 = (origH * cropYRatio.second).toInt().coerceIn(y1 + 1, origH)
            yOffset = y1
            decodeRegionOrFallback(pngFile, Rect(0, y1, origW, y2), decodeOpts)
        } else {
            BitmapFactory.decodeFile(pngFile.absolutePath, decodeOpts)
        } ?: return@withContext ScreenSnapshot(
            elements = emptyList(),
            isSecureOrBlack = true,
            meanLuma = meanLuma,
            width = origW,
            height = origH,
            captureNote = "截屏区域解码失败"
        )

        try {
            val result = recognizeBitmap(inferBitmap)
            val elements = ArrayList<UiElement>(32)
            for (block in result.textBlocks) {
                for (line in block.lines) {
                    val txt = line.text.trim()
                    val box = line.boundingBox ?: continue
                    if (txt.isEmpty()) continue
                    val mapped = UiBounds(
                        box.left.coerceIn(0, origW),
                        (box.top + yOffset).coerceIn(0, origH),
                        box.right.coerceIn(0, origW),
                        (box.bottom + yOffset).coerceIn(0, origH)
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
            inferBitmap.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun decodeRegionOrFallback(file: File, region: Rect, opts: BitmapFactory.Options): Bitmap? {
        val regionBmp = runCatching {
            val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(file.absolutePath)
            } else {
                BitmapRegionDecoder.newInstance(file.absolutePath, false)
            }
            try {
                decoder.decodeRegion(region, opts)
            } finally {
                decoder.recycle()
            }
        }.getOrNull()
        if (regionBmp != null) return regionBmp

        val full = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        return try {
            Bitmap.createBitmap(
                full,
                region.left.coerceIn(0, full.width - 1),
                region.top.coerceIn(0, full.height - 1),
                region.width().coerceIn(1, full.width - region.left.coerceIn(0, full.width - 1)),
                region.height().coerceIn(1, full.height - region.top.coerceIn(0, full.height - 1))
            )
        } finally {
            full.recycle()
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
