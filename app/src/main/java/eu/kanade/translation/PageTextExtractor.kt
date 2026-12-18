package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.HybridTextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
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

    private val workerPermits: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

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
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null

        val paddingFactor = AiConfig.translateCollisionPadding
        val page = PageTranslation(imgWidth = bitmap.width.toFloat(), imgHeight = bitmap.height.toFloat())
        val isHybridMode = (mode == OcrMode.HYBRID)

        when (mode) {
            OcrMode.MLKIT -> {
                val boxes = extractMlKitBoxesWithFilter(bitmap)
                if (boxes.isEmpty()) return null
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
                val image = InputImage.fromBitmap(bitmap, 0)
                val boxes = paddleBoxes(image)
                if (boxes.isEmpty()) return null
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
                val mlBoxes = extractMlKitBoxesWithFilter(bitmap)
                // Lettering that the small bubble detector sees and ML Kit missed (boxes without text).
                val recoveredBoxes = recoverMissedBoxes(bitmap, mlBoxes)
                if (mlBoxes.isEmpty() && recoveredBoxes.isEmpty()) return null

                val usePaddleBox = AiConfig.translation?.hybridPaddleBox == true
                if (usePaddleBox) {
                    val paddleRefinedBoxes = extractPaddleBoxesFromMlKitCrops(
                        bitmap = bitmap,
                        mlBoxes = mlBoxes + recoveredBoxes,
                    )
                    if (paddleRefinedBoxes.isEmpty()) return null

                    page.blocks = TextBlockMerger.merge(
                        blocks = paddleRefinedBoxes.map { it.toBlock() },
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                        isHybrid = true,
                        resolveCollisionsEnabled = true,
                    )
                    return page.takeIf { it.blocks.isNotEmpty() }
                }

                // دمج الكتل الأصلية بدون توسيع قبل القص والـ OCR حتى لا يلتقط القص نصوصًا مجاورة
                // The recovered boxes are added after the merge: they have no text yet, the crop reading gives it.
                val mergedMlBlocks = TextBlockMerger.merge(
                    blocks = mlBoxes.map { it.toBlock() },
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    collisionPaddingFactor = paddingFactor,
                    isHybrid = isHybridMode,
                    expandBlocksEnabled = false,
                    resolveCollisionsEnabled = false,
                ) + recoveredBoxes.map { it.toBlock() }
                if (mergedMlBlocks.isEmpty()) return null

                val activeSession = session
                val ctx = context
                var ownedCloseable: Closeable? = null
                var fallbackRecognizer: HybridTextRecognizer? = null

                val recognizedBlocks = try {
                    val directRecognize: suspend (Bitmap) -> String = when {
                        activeSession != null -> { cropBmp: Bitmap ->
                            activeSession.recognizeHybridCropDirect(cropBmp)
                        }
                        ctx != null -> {
                            val recognizer = HybridTextRecognizer(ctx, recognizerLanguage)
                            fallbackRecognizer = recognizer
                            ownedCloseable = recognizer
                            { cropBmp: Bitmap -> recognizer.recognizeDirect(cropBmp) }
                        }
                        else -> { cropBmp: Bitmap ->
                            paddleBoxes(InputImage.fromBitmap(cropBmp, 0)).joinToString("\n") { it.text.trim() }
                        }
                    }

                    val semaphore = Semaphore(permits = workerPermits)
                    coroutineScope {
                        mergedMlBlocks.mapIndexed { idx, block ->
                            async(Dispatchers.Default) {
                                semaphore.withPermit {
                                    val overlappingBlocks = mergedMlBlocks.filterIndexed { otherIdx, other ->
                                        otherIdx != idx && blocksOverlap(block, other)
                                    }
                                    val recognizedText = recognizeBlockCropWithOverlapReOcr(
                                        bitmap = bitmap,
                                        block = block,
                                        overlappingBlocks = overlappingBlocks,
                                        recognizeCropBitmap = directRecognize,
                                    )
                                    if (recognizedText.isNotBlank()) {
                                        idx to block.copy(text = recognizedText.trim())
                                    } else {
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
                    logcat(LogPriority.ERROR, e) { "Hybrid OCR recognition failed, falling back to ML Kit blocks" }
                    mergedMlBlocks.filter { it.text.isNotBlank() }
                } finally {
                    fallbackRecognizer?.close()
                    if (fallbackRecognizer == null) {
                        ownedCloseable?.close()
                    }
                }

                if (recognizedBlocks.isNotEmpty()) {
                    val expandedBlocks = TextBlockMerger.expandBlocks(
                        blocks = recognizedBlocks,
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                    )
                    TextBlockMerger.resolveCollisions(
                        blocks = expandedBlocks,
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                    )
                    page.blocks = expandedBlocks
                }
            }
        }

        return page.takeIf { it.blocks.isNotEmpty() }
    }

    /**
     * Asks the small bubble detector for lettering and keeps what ML Kit did not already read.
     * @return boxes with no text (empty if the detector is off, has no model file, or finds nothing new)
     */
    private suspend fun recoverMissedBoxes(bitmap: Bitmap, existing: List<OcrBox>): List<OcrBox> {
        if (!USE_BUBBLE_DETECTOR) return emptyList()
        val ctx = context ?: return emptyList()
        val detected = try {
            BubbleDetector.detect(ctx, bitmap)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Bubble detector failed" }
            return emptyList()
        }
        if (detected.isEmpty()) return emptyList()

        // The size of a character is taken from what ML Kit found on this page, so the boxes fit its scale.
        val symWidth = existing.map { it.symWidth }.sorted().let { if (it.isEmpty()) DEFAULT_SYMBOL else it[it.size / 2] }
        val symHeight = existing.map { it.symHeight }.sorted().let { if (it.isEmpty()) DEFAULT_SYMBOL else it[it.size / 2] }

        val recovered = ArrayList<BubbleDetector.Box>()
        for (box in detected) {
            if (box.classId == BubbleDetector.CLASS_BUBBLE) continue // the bubble itself, not its text
            if (box.classId == BubbleDetector.CLASS_TEXT_FREE && !RECOVER_FREE_TEXT) continue
            if (box.width < MIN_BOX_PX || box.height < MIN_BOX_PX) continue
            if (coveredFraction(box, existing) >= BUBBLE_COVERED_FRACTION) continue
            if (recovered.any { BubbleDetector.iou(it, box) > 0.5f }) continue
            recovered.add(box)
        }
        logcat(LogPriority.DEBUG) {
            "[Perf] BubbleDetector: ${detected.size} boxes, ${recovered.size} not read by ML Kit"
        }
        return recovered.map {
            OcrBox(
                text = "",
                x = it.x,
                y = it.y,
                width = it.width,
                height = it.height,
                symWidth = symWidth,
                symHeight = symHeight,
            )
        }
    }

    /** The part of [box] that the boxes in [existing] cover (0..1). */
    private fun coveredFraction(box: BubbleDetector.Box, existing: List<OcrBox>): Float {
        val area = box.width * box.height
        if (area <= 0f) return 1f
        var covered = 0f
        for (other in existing) {
            val ix = min(box.x + box.width, other.x + other.width) - max(box.x, other.x)
            val iy = min(box.y + box.height, other.y + other.height) - max(box.y, other.y)
            if (ix > 0f && iy > 0f) covered += ix * iy
        }
        return (covered / area).coerceAtMost(1f)
    }

    private suspend fun extractPaddleBoxesFromMlKitCrops(
        bitmap: Bitmap,
        mlBoxes: List<OcrBox>,
    ): List<OcrBox> {
        val semaphore = Semaphore(permits = workerPermits)
        return coroutineScope {
            mlBoxes.mapIndexed { idx, mlBox ->
                async(Dispatchers.Default) {
                    semaphore.withPermit {
                        val startX = max(0, mlBox.x.roundToInt())
                        val startY = max(0, mlBox.y.roundToInt())
                        val endX = min(bitmap.width, (mlBox.x + mlBox.width).roundToInt())
                        val endY = min(bitmap.height, (mlBox.y + mlBox.height).roundToInt())

                        val cropW = endX - startX
                        val cropH = endY - startY
                        if (cropW < 4 || cropH < 4) return@withPermit null

                        var cropped: Bitmap? = null
                        try {
                            cropped = Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
                            val localBoxes = paddleBoxes(InputImage.fromBitmap(cropped, 0))
                            idx to localBoxes.map { box ->
                                box.copy(
                                    x = startX + box.x,
                                    y = startY + box.y,
                                    angle = mlBox.angle,
                                )
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Hybrid Paddle box refinement failed" }
                            null
                        } finally {
                            if (cropped != null && cropped !== bitmap && !cropped.isRecycled) {
                                cropped.recycle()
                            }
                        }
                    }
                }
            }.awaitAll()
                .filterNotNull()
                .sortedBy { it.first }
                .flatMap { it.second }
        }
    }

    private suspend fun extractMlKitBoxesWithFilter(original: Bitmap): List<OcrBox> {
        val isLongImage = original.width > 0 &&
            (original.height.toFloat() / original.width.toFloat()) > LONG_IMAGE_ASPECT_RATIO

        if (!isLongImage) {
            return runMlKitOnBitmap(original, offsetY = 0f, isLongPage = false)
        }

        val ranges = buildVerticalTileRanges(original.height, TILE_HEIGHT, TILE_OVERLAP)
        val allBoxes = mutableListOf<OcrBox>()

        for (range in ranges) {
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
                    isLongPage = true,
                )
                allBoxes.addAll(tileBoxes)
            } finally {
                if (tileBitmap != null && tileBitmap !== original && !tileBitmap.isRecycled) {
                    tileBitmap.recycle()
                }
            }
        }

        return deduplicateTileBoxes(allBoxes)
    }

    private suspend fun runMlKitOnBitmap(
        sourceBitmap: Bitmap,
        offsetY: Float,
        isLongPage: Boolean = false,
    ): List<OcrBox> {
        // Without the filter the page goes to ML Kit as it is (and no copy of the page is made).
        val filteredBitmap = if (USE_OCR_FILTER) createOcrGrayscaleFilterBitmap(sourceBitmap) else sourceBitmap
        return try {
            val filteredImage = InputImage.fromBitmap(filteredBitmap, 0)
            mlKitBoxes(filteredImage, scaleForLongPage = isLongPage).map { box ->
                if (offsetY != 0f) box.copy(y = box.y + offsetY) else box
            }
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
        if (overlappingBlocks.isEmpty() || overlappingBlocks.size > MAX_OVERLAP_REOCR_BLOCKS) {
            return primaryText
        }

        val overlapParts = mutableListOf<String>()
        for (other in overlappingBlocks) {
            val interLeft = max(block.x, other.x)
            val interTop = max(block.y, other.y)
            val interRight = min(block.x + block.width, other.x + other.width)
            val interBottom = min(block.y + block.height, other.y + other.height)
            val interW = interRight - interLeft
            val interH = interBottom - interTop
            if (interW >= MIN_OVERLAP_REOCR_PX && interH >= MIN_OVERLAP_REOCR_PX) {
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
        val pad = 4f
        val startX = max(0, (block.x - pad).roundToInt())
        val startY = max(0, (block.y - pad).roundToInt())
        val endX = min(bitmap.width, (block.x + block.width + pad).roundToInt())
        
        val endY = min(bitmap.height, (block.y + block.height + pad).roundToInt())
        val cropW = endX - startX
        val cropH = endY - startY
        if (cropW < 4 || cropH < 4) return block.text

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
            logcat(LogPriority.ERROR, e) { "Hybrid crop recognition failed" }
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

    private suspend fun mlKitBoxes(image: InputImage, scaleForLongPage: Boolean = false): List<OcrBox> {
        val recognize = mlKit ?: return emptyList()
        val scale = if (scaleForLongPage) LONG_BOX_SCALE else 1.0f
        return recognize(image).textBlocks.mapNotNull { block ->
            val bounds = block.boundingBox ?: return@mapNotNull null
            val line = block.lines.firstOrNull()
            val symbol = line?.elements?.firstOrNull()?.symbols?.firstOrNull()?.boundingBox
            val width = bounds.width().toFloat()
            val height = bounds.height().toFloat()
            val newWidth = width * scale
            val newHeight = height * scale
            val newX = bounds.left.toFloat() - (newWidth - width) / 2f
            val newY = bounds.top.toFloat() - (newHeight - height) / 2f
            OcrBox(
                text = block.text,
                x = newX,
                y = newY,
                width = newWidth,
                height = newHeight,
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

        /**
         * true: ML Kit reads a grayscale copy of the page with more contrast (x1.35, -38).
         * false: it reads the page as it is.
         */
        private const val USE_OCR_FILTER = false

        /**
         * true: in hybrid mode a small detector of bubbles and lettering ([BubbleDetector]) looks for text that
         * ML Kit missed, and the second recognizer reads it. Needs the model file; without it nothing changes.
         */
        private const val USE_BUBBLE_DETECTOR = true

        /** Lettering the detector finds counts as already read when ML Kit's boxes cover this part of it. */
        private const val BUBBLE_COVERED_FRACTION = 0.35f

        /** Also recover lettering outside the bubbles (sound effects, captions). false: only inside bubbles. */
        private const val RECOVER_FREE_TEXT = true
        private const val MIN_BOX_PX = 6f
        private const val MIN_OVERLAP_REOCR_PX = 12f
        private const val MAX_OVERLAP_REOCR_BLOCKS = 3
        private const val LONG_IMAGE_ASPECT_RATIO = 2.5f
        private const val LONG_BOX_SCALE = 1.15f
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

    private const val MAX_ITERATIONS = 40       // بدل 8
    private const val GAP_PX = 2f               // مسافة أمان بين الفقاعات
    private const val MAX_DRIFT_FACTOR = 0.9f   // أقصى ابتعاد عن المكان الأصلي (نسبة من أكبر بُعد للصندوق)
    private const val SHRINK_STEP = 0.93f
    private const val MAX_SHRINK_STEPS = 5

    fun merge(
        blocks: List<TranslationBlock>,
        imgWidth: Float,
        imgHeight: Float,
        collisionPaddingFactor: Float = 1.3f,
        isHybrid: Boolean = false,
        expandBlocksEnabled: Boolean = true,
        resolveCollisionsEnabled: Boolean = true,
    ): MutableList<TranslationBlock> {
        if (blocks.isEmpty()) return mutableListOf()

        val filteredBlocks = blocks.mapNotNull { block ->
            val cleanedText = block.text
                .replace(urlPattern, "")
                .replace(symbolsFilterPattern, " ")
                .replace(Regex("\\s+"), " ")
                .trim()

            if (cleanedText.isBlank()) {
                null
            } else {
                block.copy(text = cleanedText)
            }
        }

        if (filteredBlocks.isEmpty()) return mutableListOf()

        val filterOptions = AiConfig.translation?.filter
        val afterFilterBlocks = if (filterOptions != null) {
            filteredBlocks.filter { block -> PageFilter.keep(block.text, filterOptions) }
        } else {
            filteredBlocks
        }

        if (afterFilterBlocks.isEmpty()) return mutableListOf()

        val isWebtoon = imgHeight > (imgWidth * 2.0f)
        var currentBlocks = afterFilterBlocks.toMutableList()
        var mergedAny: Boolean

        do {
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

        val mergedBlocks = currentBlocks.mapNotNull { block ->
            if (block.text.trim().isBlank()) null else block
        }.toMutableList()

        if (mergedBlocks.isEmpty()) return mutableListOf()

        val resultBlocks = if (expandBlocksEnabled) {
            expandBlocks(mergedBlocks, imgWidth, imgHeight, collisionPaddingFactor)
        } else {
            mergedBlocks.map { block ->
                block.copy(
                    text = block.text.replace("\n", " ").trim(),
                    translation = block.translation?.replace("\n", " ")?.trim() ?: "",
                )
            }.toMutableList()
        }

        if (resolveCollisionsEnabled) {
            resolveCollisions(resultBlocks, imgWidth, imgHeight)
        }

        return resultBlocks
    }

    internal fun expandBlocks(
        blocks: List<TranslationBlock>,
        imgWidth: Float,
        imgHeight: Float,
        collisionPaddingFactor: Float,
    ): MutableList<TranslationBlock> {
        return blocks.map { block ->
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
    }

    internal fun resolveCollisions(blocks: MutableList<TranslationBlock>, imgWidth: Float, imgHeight: Float) {
        val n = blocks.size
        if (n < 2) return

        val origX = FloatArray(n) { blocks[it].x }
        val origY = FloatArray(n) { blocks[it].y }
        val maxDrift = FloatArray(n) { max(blocks[it].width, blocks[it].height) * MAX_DRIFT_FACTOR }

        // يحرّك صندوقاً مع احترام حدود الصورة وحدّ الابتعاد، ويرجع الإزاحة الفعلية
        fun shift(idx: Int, dx: Float, dy: Float): FloatArray {
            val b = blocks[idx]
            val minX = max(0f, origX[idx] - maxDrift[idx])
            val maxX = max(minX, min(imgWidth - b.width, origX[idx] + maxDrift[idx]))
            val minY = max(0f, origY[idx] - maxDrift[idx])
            val maxY = max(minY, min(imgHeight - b.height, origY[idx] + maxDrift[idx]))
            val nx = (b.x + dx).coerceIn(minX, maxX)
            val ny = (b.y + dy).coerceIn(minY, maxY)
            blocks[idx] = b.copy(x = nx, y = ny)
            return floatArrayOf(nx - b.x, ny - b.y)
        }

        // الصندوق الأصغر والأقرب لمكانه الأصلي يتحرك أكثر
        fun mobility(idx: Int): Float {
            val b = blocks[idx]
            val area = max(1f, b.width * b.height)
            val drift = hypot(b.x - origX[idx], b.y - origY[idx])
            return (1f / area) / (1f + drift / max(1f, maxDrift[idx]))
        }

        for (iter in 0 until MAX_ITERATIONS) {
            var anyCollision = false

            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    // MTV: أقصر متجه يفصل A عن B (يدفع A بعيداً عن B)
                    val mtv = separationVector(blocks[i], blocks[j]) ?: continue
                    anyCollision = true

                    val mA = mobility(i)
                    val mB = mobility(j)
                    val shareA = (mA / (mA + mB)).coerceIn(0.15f, 0.85f)
                    val shareB = 1f - shareA

                    val appliedA = shift(i, mtv[0] * shareA, mtv[1] * shareA)
                    val appliedB = shift(j, -mtv[0] * shareB, -mtv[1] * shareB)

                    // ما لم يتحقق بسبب الحدود يُحوَّل للصندوق الآخر
                    val missX = mtv[0] - (appliedA[0] - appliedB[0])
                    val missY = mtv[1] - (appliedA[1] - appliedB[1])
                    if (abs(missX) > 0.5f || abs(missY) > 0.5f) {
                        val extraB = shift(j, -missX, -missY)
                        val stillX = missX + extraB[0]
                        val stillY = missY + extraB[1]
                        if (abs(stillX) > 0.5f || abs(stillY) > 0.5f) shift(i, stillX, stillY)
                    }
                }
            }
            if (!anyCollision) return
        }

        // آخر حل: تصغير تدريجي للأصغر (وليس مرة واحدة كبيرة)
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                var steps = 0
                while (steps < MAX_SHRINK_STEPS && isOverlapping(blocks[i], blocks[j])) {
                    val a = blocks[i]
                    val b = blocks[j]
                    val idx = if (a.width * a.height <= b.width * b.height) i else j
                    blocks[idx] = shrinkAroundCenter(blocks[idx], SHRINK_STEP, imgWidth, imgHeight)
                    steps++
                }
            }
        }
    }

    private fun shrinkAroundCenter(
        b: TranslationBlock,
        factor: Float,
        imgWidth: Float,
        imgHeight: Float,
    ): TranslationBlock {
        val newW = max(1f, b.width * factor)
        val newH = max(1f, b.height * factor)
        return b.copy(
            width = newW,
            height = newH,
            x = (b.x + (b.width - newW) / 2f).coerceIn(0f, max(0f, imgWidth - newW)),
            y = (b.y + (b.height - newH) / 2f).coerceIn(0f, max(0f, imgHeight - newH)),
        )
    }

    private fun isOverlapping(a: TranslationBlock, b: TranslationBlock): Boolean {
        if (abs(a.angle) < 1f && abs(b.angle) < 1f) {
            return a.x < b.x + b.width && a.x + a.width > b.x &&
                a.y < b.y + b.height && a.y + a.height > b.y
        }
        return separationVector(a, b) != null
    }

    /**
     * SAT على المستطيلات المدوّرة. يرجع null إن لم يوجد تصادم،
     * وإلا متجه الدفع الأدنى (MTV) الذي يُبعد A عن B، مع هامش GAP_PX.
     * يعمل صحيحاً مع الفقاعات المائلة والعمودية، بدل تقريب الفصل بمحاور X/Y فقط.
     */
    private fun separationVector(a: TranslationBlock, b: TranslationBlock): FloatArray? {
        val radA = Math.toRadians(a.angle.toDouble())
        val cosA = cos(radA).toFloat()
        val sinA = sin(radA).toFloat()
        val radB = Math.toRadians(b.angle.toDouble())
        val cosB = cos(radB).toFloat()
        val sinB = sin(radB).toFloat()

        val hwA = a.width / 2f
        val hhA = a.height / 2f
        val hwB = b.width / 2f
        val hhB = b.height / 2f

        // من B إلى A
        val dx = (a.x + hwA) - (b.x + hwB)
        val dy = (a.y + hhA) - (b.y + hhB)

        val axes = floatArrayOf(cosA, sinA, -sinA, cosA, cosB, sinB, -sinB, cosB)

        var best = Float.MAX_VALUE
        var bestX = 0f
        var bestY = 0f

        for (k in 0 until 4) {
            val ax = axes[2 * k]
            val ay = axes[2 * k + 1]
            val dist = dx * ax + dy * ay
            val rA = hwA * abs(cosA * ax + sinA * ay) + hhA * abs(-sinA * ax + cosA * ay)
            val rB = hwB * abs(cosB * ax + sinB * ay) + hhB * abs(-sinB * ax + cosB * ay)
            val overlap = rA + rB - abs(dist)
            if (overlap <= 0f) return null // محور فاصل => لا تصادم
            if (overlap < best) {
                best = overlap
                val s = if (dist >= 0f) 1f else -1f
                bestX = ax * s
                bestY = ay * s
            }
        }

        val len = best + GAP_PX
        return floatArrayOf(bestX * len, bestY * len)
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
package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.HybridTextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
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

    private val workerPermits: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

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
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null

        val paddingFactor = AiConfig.translateCollisionPadding
        val page = PageTranslation(imgWidth = bitmap.width.toFloat(), imgHeight = bitmap.height.toFloat())
        val isHybridMode = (mode == OcrMode.HYBRID)

        when (mode) {
            OcrMode.MLKIT -> {
                val boxes = extractMlKitBoxesWithFilter(bitmap)
                if (boxes.isEmpty()) return null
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
                val image = InputImage.fromBitmap(bitmap, 0)
                val boxes = paddleBoxes(image)
                if (boxes.isEmpty()) return null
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
                val mlBoxes = extractMlKitBoxesWithFilter(bitmap)
                // Lettering that the small bubble detector sees and ML Kit missed (boxes without text).
                val recoveredBoxes = recoverMissedBoxes(bitmap, mlBoxes)
                if (mlBoxes.isEmpty() && recoveredBoxes.isEmpty()) return null

                val usePaddleBox = AiConfig.translation?.hybridPaddleBox == true
                if (usePaddleBox) {
                    val paddleRefinedBoxes = extractPaddleBoxesFromMlKitCrops(
                        bitmap = bitmap,
                        mlBoxes = mlBoxes + recoveredBoxes,
                    )
                    if (paddleRefinedBoxes.isEmpty()) return null

                    page.blocks = TextBlockMerger.merge(
                        blocks = paddleRefinedBoxes.map { it.toBlock() },
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                        isHybrid = true,
                        resolveCollisionsEnabled = true,
                    )
                    return page.takeIf { it.blocks.isNotEmpty() }
                }

                // دمج الكتل الأصلية بدون توسيع قبل القص والـ OCR حتى لا يلتقط القص نصوصًا مجاورة
                // The recovered boxes are added after the merge: they have no text yet, the crop reading gives it.
                val mergedMlBlocks = TextBlockMerger.merge(
                    blocks = mlBoxes.map { it.toBlock() },
                    imgWidth = bitmap.width.toFloat(),
                    imgHeight = bitmap.height.toFloat(),
                    collisionPaddingFactor = paddingFactor,
                    isHybrid = isHybridMode,
                    expandBlocksEnabled = false,
                    resolveCollisionsEnabled = false,
                ) + recoveredBoxes.map { it.toBlock() }
                if (mergedMlBlocks.isEmpty()) return null

                val activeSession = session
                val ctx = context
                var ownedCloseable: Closeable? = null
                var fallbackRecognizer: HybridTextRecognizer? = null

                val recognizedBlocks = try {
                    val directRecognize: suspend (Bitmap) -> String = when {
                        activeSession != null -> { cropBmp: Bitmap ->
                            activeSession.recognizeHybridCropDirect(cropBmp)
                        }
                        ctx != null -> {
                            val recognizer = HybridTextRecognizer(ctx, recognizerLanguage)
                            fallbackRecognizer = recognizer
                            ownedCloseable = recognizer
                            { cropBmp: Bitmap -> recognizer.recognizeDirect(cropBmp) }
                        }
                        else -> { cropBmp: Bitmap ->
                            paddleBoxes(InputImage.fromBitmap(cropBmp, 0)).joinToString("\n") { it.text.trim() }
                        }
                    }

                    val semaphore = Semaphore(permits = workerPermits)
                    coroutineScope {
                        mergedMlBlocks.mapIndexed { idx, block ->
                            async(Dispatchers.Default) {
                                semaphore.withPermit {
                                    val overlappingBlocks = mergedMlBlocks.filterIndexed { otherIdx, other ->
                                        otherIdx != idx && blocksOverlap(block, other)
                                    }
                                    val recognizedText = recognizeBlockCropWithOverlapReOcr(
                                        bitmap = bitmap,
                                        block = block,
                                        overlappingBlocks = overlappingBlocks,
                                        recognizeCropBitmap = directRecognize,
                                    )
                                    if (recognizedText.isNotBlank()) {
                                        idx to block.copy(text = recognizedText.trim())
                                    } else {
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
                    logcat(LogPriority.ERROR, e) { "Hybrid OCR recognition failed, falling back to ML Kit blocks" }
                    mergedMlBlocks.filter { it.text.isNotBlank() }
                } finally {
                    fallbackRecognizer?.close()
                    if (fallbackRecognizer == null) {
                        ownedCloseable?.close()
                    }
                }

                if (recognizedBlocks.isNotEmpty()) {
                    val expandedBlocks = TextBlockMerger.expandBlocks(
                        blocks = recognizedBlocks,
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                    )
                    TextBlockMerger.resolveCollisions(
                        blocks = expandedBlocks,
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                    )
                    page.blocks = expandedBlocks
                }
            }
        }

        return page.takeIf { it.blocks.isNotEmpty() }
    }

    /**
     * Asks the small bubble detector for lettering and keeps what ML Kit did not already read.
     * @return boxes with no text (empty if the detector is off, has no model file, or finds nothing new)
     */
    private suspend fun recoverMissedBoxes(bitmap: Bitmap, existing: List<OcrBox>): List<OcrBox> {
        if (!USE_BUBBLE_DETECTOR) return emptyList()
        val ctx = context ?: return emptyList()
        val detected = try {
            BubbleDetector.detect(ctx, bitmap)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Bubble detector failed" }
            return emptyList()
        }
        if (detected.isEmpty()) return emptyList()

        // The size of a character is taken from what ML Kit found on this page, so the boxes fit its scale.
        val symWidth = existing.map { it.symWidth }.sorted().let { if (it.isEmpty()) DEFAULT_SYMBOL else it[it.size / 2] }
        val symHeight = existing.map { it.symHeight }.sorted().let { if (it.isEmpty()) DEFAULT_SYMBOL else it[it.size / 2] }

        val recovered = ArrayList<BubbleDetector.Box>()
        for (box in detected) {
            if (box.classId == BubbleDetector.CLASS_BUBBLE) continue // the bubble itself, not its text
            if (box.classId == BubbleDetector.CLASS_TEXT_FREE && !RECOVER_FREE_TEXT) continue
            if (box.width < MIN_BOX_PX || box.height < MIN_BOX_PX) continue
            if (coveredFraction(box, existing) >= BUBBLE_COVERED_FRACTION) continue
            if (recovered.any { BubbleDetector.iou(it, box) > 0.5f }) continue
            recovered.add(box)
        }
        logcat(LogPriority.DEBUG) {
            "[Perf] BubbleDetector: ${detected.size} boxes, ${recovered.size} not read by ML Kit"
        }
        return recovered.map {
            OcrBox(
                text = "",
                x = it.x,
                y = it.y,
                width = it.width,
                height = it.height,
                symWidth = symWidth,
                symHeight = symHeight,
            )
        }
    }

    /** The part of [box] that the boxes in [existing] cover (0..1). */
    private fun coveredFraction(box: BubbleDetector.Box, existing: List<OcrBox>): Float {
        val area = box.width * box.height
        if (area <= 0f) return 1f
        var covered = 0f
        for (other in existing) {
            val ix = min(box.x + box.width, other.x + other.width) - max(box.x, other.x)
            val iy = min(box.y + box.height, other.y + other.height) - max(box.y, other.y)
            if (ix > 0f && iy > 0f) covered += ix * iy
        }
        return (covered / area).coerceAtMost(1f)
    }

    private suspend fun extractPaddleBoxesFromMlKitCrops(
        bitmap: Bitmap,
        mlBoxes: List<OcrBox>,
    ): List<OcrBox> {
        val semaphore = Semaphore(permits = workerPermits)
        return coroutineScope {
            mlBoxes.mapIndexed { idx, mlBox ->
                async(Dispatchers.Default) {
                    semaphore.withPermit {
                        val startX = max(0, mlBox.x.roundToInt())
                        val startY = max(0, mlBox.y.roundToInt())
                        val endX = min(bitmap.width, (mlBox.x + mlBox.width).roundToInt())
                        val endY = min(bitmap.height, (mlBox.y + mlBox.height).roundToInt())

                        val cropW = endX - startX
                        val cropH = endY - startY
                        if (cropW < 4 || cropH < 4) return@withPermit null

                        var cropped: Bitmap? = null
                        try {
                            cropped = Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
                            val localBoxes = paddleBoxes(InputImage.fromBitmap(cropped, 0))
                            idx to localBoxes.map { box ->
                                box.copy(
                                    x = startX + box.x,
                                    y = startY + box.y,
                                    angle = mlBox.angle,
                                )
                            }
                        } catch (e: Exception) {
                            logcat(LogPriority.ERROR, e) { "Hybrid Paddle box refinement failed" }
                            null
                        } finally {
                            if (cropped != null && cropped !== bitmap && !cropped.isRecycled) {
                                cropped.recycle()
                            }
                        }
                    }
                }
            }.awaitAll()
                .filterNotNull()
                .sortedBy { it.first }
                .flatMap { it.second }
        }
    }

    private suspend fun extractMlKitBoxesWithFilter(original: Bitmap): List<OcrBox> {
        val isLongImage = original.width > 0 &&
            (original.height.toFloat() / original.width.toFloat()) > LONG_IMAGE_ASPECT_RATIO

        if (!isLongImage) {
            return runMlKitOnBitmap(original, offsetY = 0f, isLongPage = false)
        }

        val ranges = buildVerticalTileRanges(original.height, TILE_HEIGHT, TILE_OVERLAP)
        val allBoxes = mutableListOf<OcrBox>()

        for (range in ranges) {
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
                    isLongPage = true,
                )
                allBoxes.addAll(tileBoxes)
            } finally {
                if (tileBitmap != null && tileBitmap !== original && !tileBitmap.isRecycled) {
                    tileBitmap.recycle()
                }
            }
        }

        return deduplicateTileBoxes(allBoxes)
    }

    private suspend fun runMlKitOnBitmap(
        sourceBitmap: Bitmap,
        offsetY: Float,
        isLongPage: Boolean = false,
    ): List<OcrBox> {
        // Without the filter the page goes to ML Kit as it is (and no copy of the page is made).
        val filteredBitmap = if (USE_OCR_FILTER) createOcrGrayscaleFilterBitmap(sourceBitmap) else sourceBitmap
        return try {
            val filteredImage = InputImage.fromBitmap(filteredBitmap, 0)
            mlKitBoxes(filteredImage, scaleForLongPage = isLongPage).map { box ->
                if (offsetY != 0f) box.copy(y = box.y + offsetY) else box
            }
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
        if (overlappingBlocks.isEmpty() || overlappingBlocks.size > MAX_OVERLAP_REOCR_BLOCKS) {
            return primaryText
        }

        val overlapParts = mutableListOf<String>()
        for (other in overlappingBlocks) {
            val interLeft = max(block.x, other.x)
            val interTop = max(block.y, other.y)
            val interRight = min(block.x + block.width, 
