package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.HybridTextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

enum class OcrMode { MLKIT, PADDLE, HYBRID }

class OcrBox(
    val text: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val symWidth: Float = PageTextExtractor.DEFAULT_SYMBOL,
    val symHeight: Float = PageTextExtractor.DEFAULT_SYMBOL,
    val angle: Float = 0f,
)

class PageTextExtractor(
    private val mode: OcrMode,
    private val isRtl: Boolean,
    private val mlKit: (suspend (InputImage) -> Text)?,
    private val paddle: (suspend (InputImage) -> List<OcrBox>)?,
    private val context: Context? = null,
    private val recognizerLanguage: TextRecognizerLanguage = TextRecognizerLanguage.JAPANESE,
    private val session: OcrSession? = null,
) {

    private val grayscalePaint: Paint by lazy {
        val grayMatrix = ColorMatrix().apply {
            setSaturation(0f)
        }
        val contrast = 1.35f
        val translate = -38f
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, translate,
                0f, contrast, 0f, 0f, translate,
                0f, 0f, contrast, 0f, translate,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        grayMatrix.postConcat(contrastMatrix)

        Paint().apply {
            isAntiAlias = true
            isFilterBitmap = true
            colorFilter = ColorMatrixColorFilter(grayMatrix)
        }
    }

    suspend fun extract(bitmap: Bitmap): PageTranslation? {
        val extractStart = SystemClock.elapsedRealtime()
        logcat(LogPriority.ERROR) {
            "[OCR_TRACE] START extract | mode=$mode | lang=$recognizerLanguage | isRtl=$isRtl | img=${bitmap.width}x${bitmap.height}"
        }

        val paddingFactor = AiConfig.translateCollisionPadding
        val page = PageTranslation(imgWidth = bitmap.width.toFloat(), imgHeight = bitmap.height.toFloat())
        val isHybridMode = (mode == OcrMode.HYBRID)

        when (mode) {
            OcrMode.MLKIT -> {
                val boxes = extractMlKitBoxesWithFilter(bitmap)
                if (boxes.isEmpty()) {
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] END extract (EMPTY_MLKIT) | totalMs=${SystemClock.elapsedRealtime() - extractStart}"
                    }
                    return null
                }
                page.blocks = TextBlockMerger.merge(
                    blocks = boxes.map { it.toBlock() },
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    collisionPaddingFactor = paddingFactor,
                    isHybrid = false,
                    resolveCollisionsEnabled = true,
                )
            }
            OcrMode.PADDLE -> {
                val paddleStart = SystemClock.elapsedRealtime()
                val image = InputImage.fromBitmap(bitmap, 0)
                val boxes = paddleBoxes(image)
                logcat(LogPriority.ERROR) {
                    "[OCR_TRACE] STEP paddle_full_page | boxes=${boxes.size} | ms=${SystemClock.elapsedRealtime() - paddleStart}"
                }
                if (boxes.isEmpty()) {
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] END extract (EMPTY_PADDLE) | totalMs=${SystemClock.elapsedRealtime() - extractStart}"
                    }
                    return null
                }
                page.blocks = TextBlockMerger.merge(
                    blocks = boxes.map { it.toBlock() },
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    collisionPaddingFactor = paddingFactor,
                    isHybrid = false,
                    resolveCollisionsEnabled = true,
                )
            }
            OcrMode.HYBRID -> {
                // 1. استدعاء ML Kit (مع التقطيع الرأسي التلقائي للصور الطويلة) لتحديد أماكن الكتل ودمجها على إحداثيات الصورة الكاملة
                val mlBoxes = extractMlKitBoxesWithFilter(bitmap)
                if (mlBoxes.isEmpty()) {
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] END extract (HYBRID_EMPTY_MLKIT) | totalMs=${SystemClock.elapsedRealtime() - extractStart}"
                    }
                    return null
                }

                val mergedMlBlocks = TextBlockMerger.merge(
                    blocks = mlBoxes.map { it.toBlock() },
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    collisionPaddingFactor = paddingFactor,
                    isHybrid = isHybridMode,
                    resolveCollisionsEnabled = false,
                )
                if (mergedMlBlocks.isEmpty()) {
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] END extract (HYBRID_EMPTY_AFTER_MERGE) | totalMs=${SystemClock.elapsedRealtime() - extractStart}"
                    }
                    return null
                }

                // 2. قص الكتل المدمجة من الصورة الأصلية وإعادة تشغيل OCR عليها (مع دعم القراءة المتكررة عند التداخل)
                val hybridCropStart = SystemClock.elapsedRealtime()
                val activeSession = session
                val ctx = context
                var ownedFallbackRecognizer: HybridTextRecognizer? = null

                val recognizedBlocks = try {
                    val directRecognize: suspend (Bitmap) -> String = when {
                        activeSession != null -> { cropBmp: Bitmap ->
                            activeSession.recognizeHybridCropDirect(cropBmp)
                        }
                        ctx != null -> {
                            val fallbackRecognizer = ownedFallbackRecognizer ?: HybridTextRecognizer(ctx, recognizerLanguage).also {
                                ownedFallbackRecognizer = it
                            }
                            val recognizeWithFallback: suspend (Bitmap) -> String = { cropBmp ->
                                fallbackRecognizer.recognizeDirect(cropBmp)
                            }
                            recognizeWithFallback
                        }
                        else -> { cropBmp: Bitmap ->
                            paddleBoxes(InputImage.fromBitmap(cropBmp, 0)).joinToString("\n") { it.text.trim() }
                        }
                    }

                    val semaphore = Semaphore(permits = 2)
                    coroutineScope {
                        mergedMlBlocks.mapIndexed { idx, block ->
                            async(Dispatchers.Default) {
                                semaphore.withPermit {
                                    val blockStart = SystemClock.elapsedRealtime()
                                    val overlappingBlocks = mergedMlBlocks.filterIndexed { otherIdx, other ->
                                        otherIdx != idx && blocksOverlap(block, other)
                                    }
                                    val recognizedText = recognizeBlockCropWithOverlapReOcr(
                                        bitmap = bitmap,
                                        block = block,
                                        overlappingBlocks = overlappingBlocks,
                                        recognizeCropBitmap = directRecognize,
                                    )
                                    val blockMs = SystemClock.elapsedRealtime() - blockStart
                                    if (blockMs > 150L) {
                                        logcat(LogPriority.ERROR) {
                                            "[OCR_TRACE] SLOW_CROP hybrid[$idx/${mergedMlBlocks.size}] | ms=$blockMs | size=${block.width.roundToInt()}x${block.height.roundToInt()} | angle=${block.angle}"
                                        }
                                    }
                                    if (recognizedText.isNotBlank()) {
                                        idx to block.copy(text = recognizedText.trim())
                                    } else {
                                        logcat(LogPriority.ERROR) {
                                            "[OCR_TRACE] DROP_EMPTY_HYBRID_CROP idx=$idx | origText='${block.text.take(30)}'"
                                        }
                                        null
                                    }
                                }
                            }
                        }.awaitAll()
                            .filterNotNull()
                            .sortedBy { it.first }
                            .map { it.second }
                            .toMutableList()
                    }
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) {
                        "[OCR_TRACE] ERROR hybrid_recognition_failed | falling back to ML Kit merged blocks (${mergedMlBlocks.size})"
                    }
                    mergedMlBlocks
                } finally {
                    ownedFallbackRecognizer?.close()
                }

                logcat(LogPriority.ERROR) {
                    "[OCR_TRACE] STEP hybrid_all_crops_done | in=${mergedMlBlocks.size} | out=${recognizedBlocks.size} | ms=${SystemClock.elapsedRealtime() - hybridCropStart}"
                }

                // 3. تشغيل إصلاح التصادمات كدالة مستقلة قبل النتيجة النهائية لوضع Hybrid
                if (recognizedBlocks.isNotEmpty()) {
                    val colStart = SystemClock.elapsedRealtime()
                    TextBlockMerger.resolveCollisions(
                        blocks = recognizedBlocks,
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                    )
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] STEP hybrid_resolve_collisions | blocks=${recognizedBlocks.size} | ms=${SystemClock.elapsedRealtime() - colStart}"
                    }
                }
                page.blocks = recognizedBlocks
            }
        }

        val totalMs = SystemClock.elapsedRealtime() - extractStart
        logcat(LogPriority.ERROR) {
            "[OCR_TRACE] END extract | mode=$mode | finalBlocks=${page.blocks.size} | totalMs=$totalMs"
        }
        return page.takeIf { it.blocks.isNotEmpty() }
    }

    private suspend fun extractMlKitBoxesWithFilter(original: Bitmap): List<OcrBox> {
        val isLongImage = original.height > LONG_IMAGE_HEIGHT_THRESHOLD ||
            (original.width > 0 && original.height.toFloat() / original.width.toFloat() > LONG_IMAGE_ASPECT_RATIO)

        if (!isLongImage) {
            return runMlKitOnBitmap(original, offsetY = 0f, tag = "mlkit_with_filter")
        }

        val tileStart = SystemClock.elapsedRealtime()
        val ranges = buildVerticalTileRanges(original.height, TILE_HEIGHT, TILE_OVERLAP)
        val allBoxes = mutableListOf<OcrBox>()

        for ((tileIdx, range) in ranges.withIndex()) {
            val top = range.first
            val bottom = range.last
            val tileH = bottom - top
            if (tileH < MIN_BOX_PX.toInt()) continue

            var tileBitmap: Bitmap? = null
            try {
                tileBitmap = Bitmap.createBitmap(original, 0, top, original.width, tileH)
                val tileBoxes = runMlKitOnBitmap(
                    sourceBitmap = tileBitmap,
                    offsetY = top.toFloat(),
                    tag = "mlkit_tile[$tileIdx/${ranges.size} y=$top..$bottom]",
                )
                allBoxes.addAll(tileBoxes)
            } finally {
                if (tileBitmap != null && tileBitmap !== original && !tileBitmap.isRecycled) {
                    tileBitmap.recycle()
                }
            }
        }

        val deduped = deduplicateTileBoxes(allBoxes)
        logcat(LogPriority.ERROR) {
            "[OCR_TRACE] STEP mlkit_tiled_done | tiles=${ranges.size} | rawBoxes=${allBoxes.size} | deduped=${deduped.size} | ms=${SystemClock.elapsedRealtime() - tileStart}"
        }
        return deduped
    }

    private suspend fun runMlKitOnBitmap(
        sourceBitmap: Bitmap,
        offsetY: Float,
        tag: String,
    ): List<OcrBox> {
        val filterStart = SystemClock.elapsedRealtime()
        val filteredBitmap = createOcrGrayscaleFilterBitmap(sourceBitmap)
        val filterMs = SystemClock.elapsedRealtime() - filterStart
        return try {
            val mlStart = SystemClock.elapsedRealtime()
            val filteredImage = InputImage.fromBitmap(filteredBitmap, 0)
            val boxes = mlKitBoxes(filteredImage).map { box ->
                if (offsetY != 0f) box.copy(y = box.y + offsetY) else box
            }
            val mlMs = SystemClock.elapsedRealtime() - mlStart
            logcat(LogPriority.ERROR) {
                "[OCR_TRACE] STEP $tag | grayFilterMs=$filterMs | mlKitMs=$mlMs | rawBoxes=${boxes.size}"
            }
            boxes
        } finally {
            if (filteredBitmap !== sourceBitmap && !filteredBitmap.isRecycled) {
                filteredBitmap.recycle()
            }
        }
    }

    private fun buildVerticalTileRanges(totalHeight: Int, tileHeight: Int, overlap: Int): List<IntRange> {
        if (totalHeight <= tileHeight) return listOf(0 until totalHeight)
        val safeOverlap = overlap.coerceIn(0, (tileHeight * 0.4f).toInt())
        val step = max(1, tileHeight - safeOverlap)
        val ranges = mutableListOf<IntRange>()
        var start = 0
        while (start < totalHeight) {
            val end = min(totalHeight, start + tileHeight)
            ranges.add(start until end)
            if (end >= totalHeight) break
            start += step
        }
        return ranges
    }

    private fun deduplicateTileBoxes(boxes: List<OcrBox>): List<OcrBox> {
        if (boxes.size <= 1) return boxes
        val sorted = boxes.sortedByDescending { it.width * it.height }
        val kept = mutableListOf<OcrBox>()

        for (candidate in sorted) {
            val isDuplicate = kept.any { existing ->
                val interLeft = max(existing.x, candidate.x)
                val interTop = max(existing.y, candidate.y)
                val interRight = min(existing.x + existing.width, candidate.x + candidate.width)
                val interBottom = min(existing.y + existing.height, candidate.y + candidate.height)
                val interW = max(0f, interRight - interLeft)
                val interH = max(0f, interBottom - interTop)
                val interArea = interW * interH
                if (interArea <= 0f) return@any false

                val candArea = max(1f, candidate.width * candidate.height)
                val existingArea = max(1f, existing.width * existing.height)
                val minArea = min(candArea, existingArea)
                val unionArea = max(1f, candArea + existingArea - interArea)
                val iou = interArea / unionArea
                val overlapOfSmaller = interArea / minArea

                iou >= 0.45f || overlapOfSmaller >= 0.75f
            }
            if (!isDuplicate) {
                kept.add(candidate)
            }
        }
        return kept
    }

    private fun blocksOverlap(a: TranslationBlock, b: TranslationBlock): Boolean {
        return a.x < b.x + b.width &&
            a.x + a.width > b.x &&
            a.y < b.y + b.height &&
            a.y + a.height > b.y
    }

    private suspend fun recognizeBlockCropWithOverlapReOcr(
        bitmap: Bitmap,
        block: TranslationBlock,
        overlappingBlocks: List<TranslationBlock>,
        recognizeCropBitmap: suspend (Bitmap) -> String,
    ): String {
        val primaryText = recognizeBlockCrop(bitmap, block, recognizeCropBitmap)
        if (overlappingBlocks.isEmpty()) return primaryText

        val overlapParts = mutableListOf<String>()
        for (other in overlappingBlocks) {
            val interLeft = max(block.x, other.x)
            val interTop = max(block.y, other.y)
            val interRight = min(block.x + block.width, other.x + other.width)
            val interBottom = min(block.y + block.height, other.y + other.height)
            val interW = interRight - interLeft
            val interH = interBottom - interTop
            if (interW >= 4f && interH >= 4f) {
                val overlapBlock = TranslationBlock(
                    text = block.text,
                    x = interLeft,
                    y = interTop,
                    width = interW,
                    height = interH,
                    symWidth = block.symWidth,
                    symHeight = block.symHeight,
                    angle = block.angle,
                )
                val reText = recognizeBlockCrop(bitmap, overlapBlock, recognizeCropBitmap).trim()
                if (reText.isNotBlank() && !primaryText.contains(reText, ignoreCase = true)) {
                    overlapParts.add(reText)
                }
            }
        }

        return if (overlapParts.isEmpty()) {
            primaryText
        } else {
            (listOf(primaryText.trim()) + overlapParts).filter { it.isNotBlank() }.joinToString(" ")
        }
    }

    /**
     * فلتر رمادي معتدل التباين بدون تكبير لتحسين قراءة النصوص في ML Kit
     * مع الحفاظ على حواف الحروف الدقيقة ومنع تكسرها أو تغيير الإحداثيات.
     */
    private fun createOcrGrayscaleFilterBitmap(original: Bitmap): Bitmap {
        val config = original.config ?: Bitmap.Config.ARGB_8888
        val output = Bitmap.createBitmap(original.width, original.height, config)
        Canvas(output).drawBitmap(original, 0f, 0f, grayscalePaint)
        return output
    }

    private suspend fun recognizeBlockCrop(
        bitmap: Bitmap,
        block: TranslationBlock,
        recognizeCropBitmap: suspend (Bitmap) -> String,
    ): String {
        val startX = max(0, block.x.roundToInt())
        val startY = max(0, block.y.roundToInt())
        val endX = min(bitmap.width, (block.x + block.width).roundToInt())
        val endY = min(bitmap.height, (block.y + block.height).roundToInt())

        val cropW = endX - startX
        val cropH = endY - startY
        if (cropW < 4 || cropH < 4) {
            logcat(LogPriority.ERROR) {
                "[OCR_TRACE] SKIP_TINY_CROP | size=${cropW}x${cropH} | text='${block.text.take(30)}'"
            }
            return block.text
        }

        var cropped: Bitmap? = null
        var rotated: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
            rotated = if (abs(block.angle) > 1f) {
                val matrix = Matrix().apply {
                    postRotate(-block.angle, cropW / 2f, cropH / 2f)
                }
                Bitmap.createBitmap(cropped, 0, 0, cropW, cropH, matrix, true)
            } else {
                cropped
            }

            recognizeCropBitmap(rotated)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) {
                "[OCR_TRACE] ERROR crop_recognize_failed at (${block.x}, ${block.y}) size=${cropW}x${cropH}"
            }
            block.text
        } finally {
            if (rotated != null && rotated !== cropped && !rotated.isRecycled) {
                rotated.recycle()
            }
            if (cropped != null && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    private suspend fun mlKitBoxes(image: InputImage): List<OcrBox> {
        val recognize = mlKit ?: return emptyList()
        return recognize(image).textBlocks.mapNotNull { block ->
            val bounds = block.boundingBox ?: return@mapNotNull null
            val line = block.lines.firstOrNull()
            val symbol = line?.elements?.firstOrNull()?.symbols?.firstOrNull()?.boundingBox
            OcrBox(
                text = block.text,
                x = bounds.left.toFloat(),
                y = bounds.top.toFloat(),
                width = bounds.width().toFloat(),
                height = bounds.height().toFloat(),
                symWidth = symbol?.width()?.toFloat() ?: DEFAULT_SYMBOL,
                symHeight = symbol?.height()?.toFloat() ?: DEFAULT_SYMBOL,
                angle = line?.angle ?: 0f,
            )
        }
    }

    private suspend fun paddleBoxes(image: InputImage): List<OcrBox> {
        val recognize = paddle ?: return emptyList()
        return recognize(image).filter { it.text.isNotBlank() }
    }

    private fun OcrBox.toBlock() = TranslationBlock(
        text = text,
        width = width,
        height = height,
        symWidth = symWidth,
        symHeight = symHeight,
        angle = angle,
        x = x,
        y = y,
    )

    private fun OcrBox.copy(
        text: String = this.text,
        x: Float = this.x,
        y: Float = this.y,
        width: Float = this.width,
        height: Float = this.height,
        symWidth: Float = this.symWidth,
        symHeight: Float = this.symHeight,
        angle: Float = this.angle,
    ) = OcrBox(
        text = text,
        x = x,
        y = y,
        width = width,
        height = height,
        symWidth = symWidth,
        symHeight = symHeight,
        angle = angle,
    )

    companion object {
        const val DEFAULT_SYMBOL = 15f
        private const val MIN_BOX_PX = 6f
        private const val LONG_IMAGE_HEIGHT_THRESHOLD = 3600
        private const val LONG_IMAGE_ASPECT_RATIO = 2.5f
        private const val TILE_HEIGHT = 2800
        private const val TILE_OVERLAP = 320

        fun isRtlLanguage(language: String): Boolean = language.lowercase().let {
            it.contains("ja") || it.contains("ko") || it.contains("zh") || it.contains("ar")
        }
    }
}

internal object TextBlockMerger {
    private val urlPattern = Regex("(?i)(https?://\\S+|www\\.\\S+|\\S+\\.(com|net|org|io|me|cc|tv|info))")
    private val symbolsFilterPattern = Regex("""[_~•°^@#$&|\-]""")

    fun merge(
        blocks: List<TranslationBlock>,
        imgWidth: Float,
        imgHeight: Float,
        collisionPaddingFactor: Float = 1.3f,
        isHybrid: Boolean = false,
        resolveCollisionsEnabled: Boolean = true,
    ): MutableList<TranslationBlock> {
        val mergeStart = SystemClock.elapsedRealtime()
        if (blocks.isEmpty()) return mutableListOf()

        val filteredBlocks = blocks.mapNotNull { block ->
            val cleanedText = block.text
                .replace(urlPattern, "")
                .replace(symbolsFilterPattern, " ")
                .replace(Regex("\\s+"), " ")
                .trim()

            if (cleanedText.isBlank()) {
                logcat(LogPriority.ERROR) {
                    "[OCR_TRACE] FILTER_EMPTY_SYMBOLS | orig='${block.text.take(40)}'"
                }
                null
            } else {
                block.copy(text = cleanedText)
            }
        }

        if (filteredBlocks.isEmpty()) {
            logcat(LogPriority.ERROR) {
                "[OCR_TRACE] MERGE_ABORT (ALL_EMPTY_AFTER_SYMBOL_CLEAN) | input=${blocks.size}"
            }
            return mutableListOf()
        }

        val filterStart = SystemClock.elapsedRealtime()
        val filterOptions = AiConfig.translation?.filter
        val afterFilterBlocks = if (filterOptions != null) {
            filteredBlocks.filter { block ->
                val kept = PageFilter.keep(block.text, filterOptions)
                if (!kept) {
                    logcat(LogPriority.ERROR) {
                        "[OCR_TRACE] PAGE_FILTER_DROPPED_PRE_MERGE | text='${block.text.take(40)}'"
                    }
                }
                kept
            }
        } else {
            filteredBlocks
        }
        val filterMs = SystemClock.elapsedRealtime() - filterStart

        if (afterFilterBlocks.isEmpty()) {
            logcat(LogPriority.ERROR) {
                "[OCR_TRACE] MERGE_ABORT (ALL_DROPPED_BY_PAGE_FILTER) | beforeFilter=${filteredBlocks.size} | filterMs=$filterMs"
            }
            return mutableListOf()
        }

        val loopStart = SystemClock.elapsedRealtime()
        val isWebtoon = imgHeight > (imgWidth * 2.0f)
        var currentBlocks = afterFilterBlocks.toMutableList()
        var mergedAny: Boolean
        var passes = 0

        do {
            passes++
            mergedAny = false
            val nextPassBlocks = mutableListOf<TranslationBlock>()
            val visited = BooleanArray(currentBlocks.size) { false }

            for (i in currentBlocks.indices) {
                if (visited[i]) continue
                var currentMerged = currentBlocks[i]

                for (j in i + 1 until currentBlocks.size) {
                    if (visited[j]) continue
                    if (shouldMergeTextBlock(currentMerged, currentBlocks[j], isHybrid)) {
                        currentMerged = mergeTextBlock(currentMerged, currentBlocks[j], isWebtoon)
                        visited[j] = true
                        mergedAny = true
                    }
                }
                nextPassBlocks.add(currentMerged)
            }
            currentBlocks = nextPassBlocks
        } while (mergedAny && currentBlocks.size > 1)
        val loopMs = SystemClock.elapsedRealtime() - loopStart

        val mergedBlocks = currentBlocks.mapNotNull { block ->
            if (block.text.trim().isBlank()) null else block
        }.toMutableList()

        if (mergedBlocks.isEmpty()) return mutableListOf()

        val expandedBlocks = mergedBlocks.map { block ->
            val cleanedText = block.text.replace("\n", " ").trim()
            val cleanedTranslation = block.translation?.replace("\n", " ")?.trim() ?: ""

            val textRatio = (cleanedTranslation.length.toFloat() / cleanedText.length.coerceAtLeast(1))
                .coerceIn(1.0f, 1.25f)
            val finalScale = sqrt(textRatio.toDouble()).toFloat()

            var newHeight: Float
            var newWidth: Float
            if (abs(block.angle) in 70.0..110.0) {
                newHeight = block.height * finalScale
                newWidth = block.width * finalScale * collisionPaddingFactor
            } else {
                newHeight = block.height * finalScale * collisionPaddingFactor
                newWidth = block.width * finalScale
            }

            val newX = block.x - (newWidth - block.width) / 2f
            val newY = block.y - (newHeight - block.height) / 2f

            block.copy(
                text = cleanedText,
                translation = cleanedTranslation,
                width = newWidth.coerceAtMost(imgWidth),
                height = newHeight.coerceAtMost(imgHeight),
                x = newX.coerceIn(0f, imgWidth - newWidth.coerceAtMost(imgWidth)),
                y = newY.coerceIn(0f, imgHeight - newHeight.coerceAtMost(imgHeight)),
            )
        }.toMutableList()

        var collisionMs = 0L
        if (resolveCollisionsEnabled) {
            val colStart = SystemClock.elapsedRealtime()
            resolveCollisions(expandedBlocks, imgWidth, imgHeight)
            collisionMs = SystemClock.elapsedRealtime() - colStart
        }

        logcat(LogPriority.ERROR) {
            "[OCR_TRACE] STEP merge_summary | raw=${blocks.size} | afterSym=${filteredBlocks.size} | " +
                "afterFilter=${afterFilterBlocks.size} | mergedOut=${expandedBlocks.size} | passes=$passes | " +
                "filterMs=$filterMs | mergeLoopMs=$loopMs | collisionMs=$collisionMs | totalMergeMs=${SystemClock.elapsedRealtime() - mergeStart}"
        }
        return expandedBlocks
    }

    private data class PairMoveCandidate(
        val ax: Float,
        val ay: Float,
        val bx: Float,
        val by: Float,
        val otherCollisions: Int,
        val totalDisplacement: Float,
    )

    internal fun resolveCollisions(blocks: MutableList<TranslationBlock>, imgWidth: Float, imgHeight: Float) {
        val iterations = 8
        for (step in 0 until iterations) {
            var collisionsResolved = 0
            for (i in blocks.indices) {
                for (j in i + 1 until blocks.size) {
                    val a = blocks[i]
                    val b = blocks[j]
                    if (!isOverlapping(a, b)) continue
                    collisionsResolved++

                    val areaA = max(1f, a.width * a.height)
                    val areaB = max(1f, b.width * b.height)
                    val invA = 1f / areaA
                    val invB = 1f / areaB
                    val shareA = (invA / (invA + invB)).coerceIn(0.2f, 0.8f)
                    val shareB = 1f - shareA

                    val candidates = buildSeparationCandidates(a, b, shareA, shareB, imgWidth, imgHeight, blocks)
                    val best = candidates.minWithOrNull(
                        compareBy<PairMoveCandidate> { it.otherCollisions }
                            .thenBy { it.totalDisplacement },
                    )

                    if (best != null) {
                        blocks[i] = a.copy(x = best.ax, y = best.ay)
                        blocks[j] = b.copy(x = best.bx, y = best.by)
                    }

                    if (isOverlapping(blocks[i], blocks[j])) {
                        val smallerIdx = if (areaA <= areaB) i else j
                        val smaller = blocks[smallerIdx]
                        val shrinkFactor = 1.0f / AiConfig.translateCollisionPadding.coerceAtLeast(1.05f)
                        val newW = max(1f, smaller.width * shrinkFactor)
                        val newH = max(1f, smaller.height * shrinkFactor)
                        blocks[smallerIdx] = smaller.copy(
                            width = newW,
                            height = newH,
                            x = (smaller.x + (smaller.width - newW) / 2f)
                                .coerceIn(0f, max(0f, imgWidth - newW)),
                            y = (smaller.y + (smaller.height - newH) / 2f)
                                .coerceIn(0f, max(0f, imgHeight - newH)),
                        )
                    }
                }
            }
            if (collisionsResolved == 0) break
        }
    }

    private fun buildSeparationCandidates(
        a: TranslationBlock,
        b: TranslationBlock,
        shareA: Float,
        shareB: Float,
        imgWidth: Float,
        imgHeight: Float,
        blocks: List<TranslationBlock>? = null,
    ): List<PairMoveCandidate> {
        val cxA = a.x + a.width / 2f
        val cyA = a.y + a.height / 2f
        val cxB = b.x + b.width / 2f
        val cyB = b.y + b.height / 2f

        val overlapX = max(0f, min(a.x + a.width, b.x + b.width) - max(a.x, b.x))
        val overlapY = max(0f, min(a.y + a.height, b.y + b.height) - max(a.y, b.y))

        val signX = when {
            cxA < cxB -> -1f
            cxA > cxB -> 1f
            else -> if (a.x <= b.x) -1f else 1f
        }
        val signY = when {
            cyA < cyB -> -1f
            cyA > cyB -> 1f
            else -> if (a.y <= b.y) -1f else 1f
        }

        val sepX = overlapX + 1f
        val sepY = overlapY + 1f

        val rawPairs = mutableListOf<Pair<Pair<Float, Float>, Pair<Float, Float>>>()

        fun addPair(dAx: Float, dAy: Float, dBx: Float, dBy: Float) {
            rawPairs.add((dAx to dAy) to (dBx to dBy))
        }

        val preferHorizontal = if (overlapX > 0f && overlapY > 0f) {
            overlapX <= overlapY
        } else {
            overlapX > 0f
        }

        if (preferHorizontal) {
            addPair(signX * sepX * shareA, 0f, -signX * sepX * shareB, 0f)
            addPair(0f, signY * sepY * shareA, 0f, -signY * sepY * shareB)
            addPair(signX * sepX * shareA * 0.7f, signY * sepY * shareA * 0.7f, -signX * sepX * shareB * 0.7f, -signY * sepY * shareB * 0.7f)
        } else {
            addPair(0f, signY * sepY * shareA, 0f, -signY * sepY * shareB)
            addPair(signX * sepX * shareA, 0f, -signX * sepX * shareB, 0f)
            addPair(signX * sepX * shareA * 0.7f, signY * sepY * shareA * 0.7f, -signX * sepX * shareB * 0.7f, -signY * sepY * shareB * 0.7f)
        }

        val avgAngle = (a.angle + b.angle) / 2f
        if (abs(avgAngle) > 20f && abs(avgAngle) < 160f) {
            val rad = Math.toRadians(avgAngle.toDouble())
            var axisX = cos(rad).toFloat()
            var axisY = sin(rad).toFloat()
            val dot = axisX * (cxA - cxB) + axisY * (cyA - cyB)
            if (dot < 0f) {
                axisX = -axisX
                axisY = -axisY
            }
            val mag = max(sepX, sepY)
            addPair(axisX * mag * shareA, axisY * mag * shareA, -axisX * mag * shareB, -axisY * mag * shareB)
        }

        val maxAX = max(0f, imgWidth - a.width)
        val maxAY = max(0f, imgHeight - a.height)
        val maxBX = max(0f, imgWidth - b.width)
        val maxBY = max(0f, imgHeight - b.height)

        return rawPairs.map { (moveA, moveB) ->
            val nextAX = (a.x + moveA.first).coerceIn(0f, maxAX)
            val nextAY = (a.y + moveA.second).coerceIn(0f, maxAY)
            val nextBX = (b.x + moveB.first).coerceIn(0f, maxBX)
            val nextBY = (b.y + moveB.second).coerceIn(0f, maxBY)

            val movedA = a.copy(x = nextAX, y = nextAY)
            val movedB = b.copy(x = nextBX, y = nextBY)

            var otherCollisions = if (isOverlapping(movedA, movedB)) 1 else 0
            if (blocks != null) {
                for (k in blocks.indices) {
                    val other = blocks[k]
                    if (other === a || other === b) continue
                    if (isOverlapping(movedA, other)) otherCollisions++
                    if (isOverlapping(movedB, other)) otherCollisions++
                }
            }

            val disp = abs(nextAX - a.x) + abs(nextAY - a.y) + abs(nextBX - b.x) + abs(nextBY - b.y)
            PairMoveCandidate(
                ax = nextAX,
                ay = nextAY,
                bx = nextBX,
                by = nextBY,
                otherCollisions = otherCollisions,
                totalDisplacement = disp,
            )
        }
    }

    private fun isOverlapping(a: TranslationBlock, b: TranslationBlock): Boolean {
        if (abs(a.angle) < 1f && abs(b.angle) < 1f) {
            return a.x < b.x + b.width && a.x + a.width > b.x &&
                a.y < b.y + b.height && a.y + a.height > b.y
        }
        return checkOBBOverlap(a, b)
    }

    private fun checkOBBOverlap(a: TranslationBlock, b: TranslationBlock): Boolean {
        val radA = Math.toRadians(a.angle.toDouble())
        val cosA = cos(radA).toFloat()
        val sinA = sin(radA).toFloat()
        val cxA = a.x + a.width / 2f
        val cyA = a.y + a.height / 2f
        val hwA = a.width / 2f
        val hhA = a.height / 2f

        val radB = Math.toRadians(b.angle.toDouble())
        val cosB = cos(radB).toFloat()
        val sinB = sin(radB).toFloat()
        val cxB = b.x + b.width / 2f
        val cyB = b.y + b.height / 2f
        val hwB = b.width / 2f
        val hhB = b.height / 2f

        val dx = cxB - cxA
        val dy = cyB - cyA

        fun testAxis(axisX: Float, axisY: Float): Boolean {
            val distance = abs(dx * axisX + dy * axisY)
            val radiusA = hwA * abs(cosA * axisX + sinA * axisY) + hhA * abs(-sinA * axisX + cosA * axisY)
            val radiusB = hwB * abs(cosB * axisX + sinB * axisY) + hhB * abs(-sinB * axisX + cosB * axisY)
            return distance <= (radiusA + radiusB)
        }

        return testAxis(cosA, sinA) && testAxis(-sinA, cosA) && testAxis(cosB, sinB) && testAxis(-sinB, cosB)
    }

    private fun shouldMergeTextBlock(r1: TranslationBlock, r2: TranslationBlock, isHybrid: Boolean): Boolean {
        val angleDiff = abs(r1.angle - r2.angle)
        val angleSimilar = angleDiff < 15 || abs(angleDiff - 180) < 15
        if (!angleSimilar) return false

        val isVertical = abs(r1.angle) in 70.0..110.0
        val r1Right = r1.x + r1.width
        val r1Bottom = r1.y + r1.height
        val r2Right = r2.x + r2.width
        val r2Bottom = r2.y + r2.height

        val sH = max(r1.symHeight, max(r2.symHeight, 12f))
        val sW = max(r1.symWidth, max(r2.symWidth, 12f))

        val gapMultiplier = 1.2f
        val maxAllowedGapX = sW * gapMultiplier
        val maxAllowedGapY = if (isHybrid) sH * 2.0f else sH * gapMultiplier

        val yOverlap = max(0f, min(r1Bottom, r2Bottom) - max(r1.y, r2.y))
        val xOverlap = max(0f, min(r1Right, r2Right) - max(r1.x, r2.x))

        val minHeight = min(r1.height, r2.height)
        val isFullVerticalCover = yOverlap >= (minHeight * 0.75f)

        val minWidth = min(r1.width, r2.width)
        val isFullHorizontalCover = xOverlap >= (minWidth * 0.95f)
        val isInCross = isFullHorizontalCover || isFullVerticalCover
        if (!isInCross) return false

        if (isVertical) {
            val sideGap = if (r1.x < r2.x) r2.x - r1Right else r1.x - r2Right
            if (sideGap > maxAllowedGapX) return false
            if (isFullVerticalCover && sideGap <= 0f) return true

            val vertGap = if (r1.y < r2.y) r2.y - r1Bottom else r1.y - r2Bottom
            if (vertGap > maxAllowedGapY) return false

            val isTouchingOrClose = sideGap <= maxAllowedGapX && vertGap <= maxAllowedGapY
            if (!isTouchingOrClose) return false

            val dy = abs(r1.y - r2.y)
            val dx = abs(r1.x - r2.x)
            val isOriginsClose = dy < maxAllowedGapY && dx < maxAllowedGapX
            val isSideBySide = sideGap < maxAllowedGapX && dy < maxAllowedGapY
            val alignedVertically = yOverlap > (sH * 0.15f)
            val closeHorizontally = sideGap < maxAllowedGapX
            return isOriginsClose || isSideBySide || (closeHorizontally && alignedVertically)
        } else {
            val vGap = max(0f, if (r1.y < r2.y) r2.y - r1Bottom else r1.y - r2Bottom)
            if (vGap > maxAllowedGapY) return false
            if (isFullHorizontalCover && vGap <= maxAllowedGapY) return true

            val sideGap = if (r1.x < r2.x) r2.x - r1Right else r1.x - r2Right
            if (sideGap > maxAllowedGapX) return false

            val hasHighSideOverlap = xOverlap > (minWidth * 0.70f)
            val centerR1X = r1.x + r1.width / 2f
            val centerR2X = r2.x + r2.width / 2f
            val centersAligned = abs(centerR1X - centerR2X) < max(r1.width, r2.width) * 0.35f
            val isTouching = vGap <= maxAllowedGapY
            return (hasHighSideOverlap || centersAligned) && isTouching
        }
    }

    private fun mergeTextBlock(a: TranslationBlock, b: TranslationBlock, isWebtoon: Boolean): TranslationBlock {
        val minX = min(a.x, b.x)
        val minY = min(a.y, b.y)
        val maxX = max(a.x + a.width, b.x + b.width)
        val maxY = max(a.y + a.height, b.y + b.height)
        val isVertical = abs(a.angle) in 70.0..110.0
        val ordered = if (isVertical) {
            if (a.x > b.x) listOf(a, b) else listOf(b, a)
        } else {
            if (abs(a.y - b.y) > max(a.symHeight, b.symHeight) * 0.5f) {
                if (a.y < b.y) listOf(a, b) else listOf(b, a)
            } else {
                if (isWebtoon) {
                    if (a.x < b.x) listOf(a, b) else listOf(b, a)
                } else {
                    if (a.x > b.x) listOf(a, b) else listOf(b, a)
                }
            }
        }

        val totalLen = (a.text.length + b.text.length).coerceAtLeast(1)
        val joinedText = if (ordered.any { it.text.any { c -> c.code in 0x4E00..0x9FFF || c.code in 0x3040..0x309F || c.code in 0x30A0..0x30FF } }) {
            ordered.joinToString("") { it.text.trim() }
        } else {
            ordered.joinToString(" ") { it.text.trim() }
        }

        val joinedTranslation = ordered.joinToString(" ") { it.translation.trim() }.trim()

        return TranslationBlock(
            text = joinedText,
            translation = joinedTranslation,
            width = maxX - minX,
            height = maxY - minY,
            x = minX,
            y = minY,
            angle = if (a.text.length >= b.text.length) a.angle else b.angle,
            symWidth = (a.symWidth * a.text.length + b.symWidth * b.text.length) / totalLen,
            symHeight = (a.symHeight * a.text.length + b.symHeight * b.text.length) / totalLen,
        )
    }
}
