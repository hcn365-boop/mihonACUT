package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import eu.kanade.translation.recognizer.HybridTextRecognizer
import eu.kanade.translation.recognizer.MlKitTextRecognizer
import eu.kanade.translation.recognizer.PaddleTextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

class OcrSession private constructor(
    private val appContext: Context,
    private val language: TextRecognizerLanguage,
    mode: OcrMode,
) : Closeable {

    // the engines are made when first used: the time it takes is written to the trace
    private val mlKitEngine = lazy { traced("ML Kit") { MlKitTextRecognizer(language) } }
    private val paddleEngine = lazy { traced("Paddle") { PaddleTextRecognizer(appContext, language) } }
    private val hybridEngine = lazy { traced("Hybrid (Paddle crops)") { HybridTextRecognizer(appContext, language) } }

    private fun <T> traced(name: String, create: () -> T): T {
        val stopwatch = PipelineTrace.stopwatch()
        val engine = create()
        PipelineTrace.event("engine init $name language=${language.name} took ${stopwatch.lap()}ms")
        return engine
    }

    private val effectiveMode = resolveEffectiveMode(appContext, language, mode)

    val extractor = PageTextExtractor(
        mode = effectiveMode,
        isRtl = language == TextRecognizerLanguage.JAPANESE || language == TextRecognizerLanguage.KOREAN,
        mlKit = if (effectiveMode == OcrMode.PADDLE) null else this::runMlKit,
        paddle = if (effectiveMode == OcrMode.MLKIT) null else this::runPaddle,
        context = appContext,
        recognizerLanguage = language,
        session = this,
    )

    private suspend fun runMlKit(image: InputImage): Text {
        return withContext(Dispatchers.Default) { mlKitEngine.value.process(image) }
    }

    private suspend fun runPaddle(image: InputImage): List<OcrBox> {
        return withContext(Dispatchers.Default) {
            paddleEngine.value.process(image).map {
                OcrBox(text = it.text, x = it.x, y = it.y, width = it.width, height = it.height)
            }
        }
    }

    suspend fun runHybrid(
        image: InputImage,
        boxes: List<HybridTextRecognizer.HybridBox>,
    ): List<HybridTextRecognizer.HybridResult> {
        return withContext(Dispatchers.Default) {
            hybridEngine.value.recognizeBoxes(image, boxes)
        }
    }

    suspend fun recognizeHybridCropDirect(cropBitmap: Bitmap): String {
        if (cropBitmap.isRecycled) return ""
        return withContext(Dispatchers.Default) {
            hybridEngine.value.recognizeDirect(cropBitmap)
        }
    }

    suspend fun recognizeHybridCropsDirect(cropBitmaps: List<Bitmap>): List<String> {
        if (cropBitmaps.isEmpty()) return emptyList()
        return withContext(Dispatchers.Default) {
            hybridEngine.value.recognizeDirectBatch(cropBitmaps)
        }
    }

    suspend fun recognizeHybridCrop(
        bitmap: Bitmap,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        angle: Float,
        fallbackText: String,
    ): String {
        if (bitmap.isRecycled) return fallbackText
        return withContext(Dispatchers.Default) {
            val startX = max(0, x.roundToInt())
            val startY = max(0, y.roundToInt())
            val endX = min(bitmap.width, (x + width).roundToInt())
            val endY = min(bitmap.height, (y + height).roundToInt())

            val cropW = endX - startX
            val cropH = endY - startY
            if (cropW < 4 || cropH < 4) return@withContext fallbackText

            var cropped: Bitmap? = null
            var rotated: Bitmap? = null
            try {
                cropped = Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
                rotated = if (abs(angle) > 1f) {
                    val matrix = Matrix().apply {
                        postRotate(-angle, cropW / 2f, cropH / 2f)
                    }
                    Bitmap.createBitmap(cropped, 0, 0, cropW, cropH, matrix, true)
                } else {
                    cropped
                }

                hybridEngine.value.recognizeDirect(rotated)
            } catch (e: Exception) {
                logcat(LogPriority.ERROR) { "Failed to recognize hybrid crop: ${e.message}" }
                fallbackText
            } finally {
                if (rotated != null && rotated !== cropped && !rotated.isRecycled) {
                    rotated.recycle()
                }
                if (cropped != null && !cropped.isRecycled) {
                    cropped.recycle()
                }
            }
        }
    }

    private fun closeInternal() {
        runCatching { if (mlKitEngine.isInitialized()) mlKitEngine.value.close() }
        runCatching { if (paddleEngine.isInitialized()) paddleEngine.value.close() }
        runCatching { if (hybridEngine.isInitialized()) hybridEngine.value.close() }
    }

    /**
     * لا يُغلق الجلسة المشتركة عند إنهاء فصل طالما لم تتغير الإعدادات،
     * لتبقى المحركات المهيّأة جاهزة للفصول والمانجا التالية حتى الخروج أو التحرير الصريح.
     */
    override fun close() {
        synchronized(OcrSession::class.java) {
            if (sharedSession === this) return
        }
        closeInternal()
    }

    companion object {
        @Volatile
        private var sharedKey: String? = null

        @Volatile
        private var sharedSession: OcrSession? = null

        fun acquire(context: Context, language: TextRecognizerLanguage, mode: OcrMode): OcrSession {
            val app = context.applicationContext
            val resolvedMode = resolveEffectiveMode(app, language, mode)
            val key = "${language.name}_${resolvedMode.name}"
            synchronized(this) {
                val existing = sharedSession
                if (existing != null && sharedKey == key) {
                    return existing
                }
                existing?.closeInternal()
                val created = OcrSession(app, language, mode)
                sharedKey = key
                sharedSession = created
                return created
            }
        }

        fun releaseShared() {
            synchronized(this) {
                sharedSession?.closeInternal()
                sharedSession = null
                sharedKey = null
            }
        }

        private fun resolveEffectiveMode(
            context: Context,
            language: TextRecognizerLanguage,
            mode: OcrMode,
        ): OcrMode = when {
            mode == OcrMode.MLKIT -> mode
            PaddleSupport.supports(context, language) -> mode
            else -> OcrMode.MLKIT
        }
    }
}
