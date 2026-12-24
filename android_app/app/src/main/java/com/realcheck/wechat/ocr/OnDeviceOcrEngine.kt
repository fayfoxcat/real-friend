package com.realcheck.wechat.ocr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.realcheck.wechat.checker.ScreenSnapshot
import com.realcheck.wechat.checker.UiElement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OnDeviceOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private fun computeMeanLuma(bitmap: Bitmap): Float {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return 0f
        val stepX = maxOf(1, w / 90)
        val stepY = maxOf(1, h / 160)
        var sum = 0.0
        var count = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                sum += (r + g + b) / 3.0
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) (sum / count).toFloat() else 0f
    }

    suspend fun isFileSecureOrBlack(pngFile: File?): Boolean = withContext(Dispatchers.IO) {
        if (pngFile == null || !pngFile.exists() || pngFile.length() < 16) return@withContext true
        val bmp = BitmapFactory.decodeFile(pngFile.absolutePath) ?: return@withContext true
        return@withContext try {
            computeMeanLuma(bmp) < 2.5f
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

        val fullBitmap = BitmapFactory.decodeFile(pngFile.absolutePath)
            ?: return@withContext ScreenSnapshot(
                elements = emptyList(),
                isSecureOrBlack = true,
                meanLuma = 0f,
                captureNote = "截屏 PNG 解码失败（可能处于 FLAG_SECURE 防截屏页面）"
            )

        try {
            val origW = fullBitmap.width
            val origH = fullBitmap.height
            val meanLuma = computeMeanLuma(fullBitmap)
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

            var yOffset = 0
            val inferBitmap: Bitmap
            val ownsInferBitmap: Boolean
            if (cropYRatio != null) {
                val y1 = (origH * cropYRatio.first).toInt().coerceIn(0, origH - 1)
                val y2 = (origH * cropYRatio.second).toInt().coerceIn(y1 + 1, origH)
                inferBitmap = Bitmap.createBitmap(fullBitmap, 0, y1, origW, y2 - y1)
                yOffset = y1
                ownsInferBitmap = true
            } else {
                inferBitmap = fullBitmap
                ownsInferBitmap = false
            }

            try {
                val result = recognizeBitmap(inferBitmap)
                val elements = mutableListOf<UiElement>()
                for (block in result.textBlocks) {
                    for (line in block.lines) {
                        val txt = line.text.trim()
                        val box = line.boundingBox ?: continue
                        if (txt.isEmpty()) continue
                        val mapped = Rect(
                            box.left.coerceIn(0, origW),
                            (box.top + yOffset).coerceIn(0, origH),
                            box.right.coerceIn(0, origW),
                            (box.bottom + yOffset).coerceIn(0, origH)
                        )
                        if (mapped.width() <= 0 || mapped.height() <= 0) continue
                        elements.add(
                            UiElement(
                                text = txt,
                                bounds = mapped
                            )
                        )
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
            fullBitmap.recycle()
        }
    }

    private suspend fun recognizeBitmap(bitmap: Bitmap): Text = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { text ->
                if (cont.isActive) cont.resume(text)
            }
            .addOnFailureListener { exc ->
                if (cont.isActive) cont.resumeWithException(exc)
            }
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
