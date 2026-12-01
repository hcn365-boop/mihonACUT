package eu.kanade.translation.recognizer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import eu.kanade.translation.PageTextExtractor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class HybridTextRecognizer(
    context: Context,
    override val language: TextRecognizerLanguage,
) : TextRecognizer {

    private val tag = "HybridTextRecognizer"

    private val appContext = context.applicationContext
    @Volatile
    private var paddleRecognizer: PaddleTextRecognizer? = null
    private val paddleLock = Any()

    private fun getOrCreatePaddle(): PaddleTextRecognizer {
        paddleRecognizer?.let { return it }
        return synchronized(paddleLock) {
            paddleRecognizer ?: PaddleTextRecognizer(
                appContext,
                language,
                forceHorizontal = true,
            ).also { paddleRecognizer = it }
        }
    }

    data class HybridBox(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val angle: Float,
        val symWidth: Float = PageTextExtractor.DEFAULT_SYMBOL,
        val symHeight: Float = PageTextExtractor.DEFAULT_SYMBOL,
    )

    data class HybridResult(
        val text: String,
        val box: HybridBox,
    )

    override fun recognize(image: InputImage): String {
        val bitmap = image.bitmapInternal ?: return ""
        return recognizeDirect(bitmap)
    }

    /**
     * تشغيل محرك التعرّف مباشرة على منطقة مقصوصة ومعدّلة الزاوية مسبقاً،
     * دون إعادة تشغيل ML Kit على القصّة الصغيرة.
     */
    fun recognizeDirect(cropBitmap: Bitmap): String {
        if (cropBitmap.isRecycled || cropBitmap.width < 4 || cropBitmap.height < 4) return ""
        return runPaddleOnCrop(cropBitmap).trim()
    }

    /**
     * قراءة قائمة قصّات جاهزة ومعدّلة الزاوية ضمن نفس الجلسة لتقليل تكرار الاستدعاءات.
     */
    fun recognizeDirectBatch(cropBitmaps: List<Bitmap>): List<String> {
        if (cropBitmaps.isEmpty()) return emptyList()
        return cropBitmaps.map { cropBmp ->
            if (cropBmp.isRecycled || cropBmp.width < 4 || cropBmp.height < 4) {
                ""
            } else {
                runPaddleOnCrop(cropBmp).trim()
            }
        }
    }

    /**
     * قص وتدوير مناطق محددة مسبقاً وتشغيل Paddle عليها مباشرة بدون استخدام ML Kit.
     */
    fun recognizeBoxes(image: InputImage, boxes: List<HybridBox>): List<HybridResult> {
        val bitmap = image.bitmapInternal ?: return emptyList()
        if (bitmap.isRecycled) return emptyList()
        val results = mutableListOf<HybridResult>()

        try {
            for (rawBox in boxes) {
                val croppedData = cropAndRotateBox(bitmap, rawBox) ?: continue
                try {
                    val paddleText = runPaddleOnCrop(croppedData.rotated)
                    if (paddleText.isNotBlank()) {
                        results.add(
                            HybridResult(
                                text = paddleText.trim(),
                                box = croppedData.adjustedBox,
                            ),
                        )
                    }
                } finally {
                    if (croppedData.rotated !== croppedData.cropped && !croppedData.rotated.isRecycled) {
                        croppedData.rotated.recycle()
                    }
                    if (!croppedData.cropped.isRecycled) {
                        croppedData.cropped.recycle()
                    }
                }
            }
            return results
        } catch (e: Exception) {
            Log.e(tag, "فشل في تشغيل النظام الهجين على الصناديق المحددة", e)
            return emptyList()
        }
    }

    private data class CropResult(
        val cropped: Bitmap,
        val rotated: Bitmap,
        val adjustedBox: HybridBox,
    )

    private fun cropAndRotateBox(bitmap: Bitmap, box: HybridBox): CropResult? {
        if (bitmap.isRecycled) return null

        val startX = max(0, box.x)
        val startY = max(0, box.y)
        val endX = min(bitmap.width, box.x + box.width)
        val endY = min(bitmap.height, box.y + box.height)

        val cropW = endX - startX
        val cropH = endY - startY
        if (cropW < 4 || cropH < 4) return null

        val padX = (cropW * 0.05f).toInt()
        val padY = (cropH * 0.05f).toInt()

        val finalStartX = max(0, startX - padX)
        val finalStartY = max(0, startY - padY)
        val finalEndX = min(bitmap.width, endX + padX)
        val finalEndY = min(bitmap.height, endY + padY)

        val finalCropW = finalEndX - finalStartX
        val finalCropH = finalEndY - finalStartY
        if (finalCropW < 4 || finalCropH < 4) return null

        val adjustedBox = HybridBox(
            x = finalStartX,
            y = finalStartY,
            width = finalCropW,
            height = finalCropH,
            angle = box.angle,
            symWidth = box.symWidth,
            symHeight = box.symHeight,
        )

        var cropped: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(bitmap, finalStartX, finalStartY, finalCropW, finalCropH)
            val rotated = if (abs(box.angle) > 1f) {
                val localMatrix = Matrix().apply {
                    postRotate(-box.angle, finalCropW / 2f, finalCropH / 2f)
                }
                Bitmap.createBitmap(cropped, 0, 0, finalCropW, finalCropH, localMatrix, true)
            } else {
                cropped
            }
            CropResult(cropped, rotated, adjustedBox)
        } catch (e: Exception) {
            if (cropped != null && !cropped.isRecycled) {
                cropped.recycle()
            }
            Log.e(tag, "خطأ في قص الصندوق", e)
            null
        }
    }

    private fun runPaddleOnCrop(bitmap: Bitmap): String {
        if (bitmap.isRecycled) return ""
        return try {
            val input = InputImage.fromBitmap(bitmap, 0)
            getOrCreatePaddle().recognize(input)
        } catch (e: Exception) {
            Log.e(tag, "خطأ في تشغيل Paddle", e)
            ""
        }
    }

    override fun close() {
        synchronized(paddleLock) {
            val instance = paddleRecognizer ?: return
            paddleRecognizer = null
            try {
                instance.close()
            } catch (e: Exception) {
                Log.e(tag, "خطأ أثناء إغلاق محرك Paddle في HybridTextRecognizer", e)
            }
        }
    }
}
