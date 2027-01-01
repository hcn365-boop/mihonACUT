package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.HybridTextRecognizer
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.cancellation.CancellationException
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
    val isDetectorRegion: Boolean = false,
    /** The boxes of the text lines that ML Kit found in this box (page pixels); empty when not known. */
    val lines: List<RectF> = emptyList(),
) {
    internal fun shifted(dx: Float, dy: Float): OcrBox = copy(
        x = x + dx,
        y = y + dy,
        lines = lines.map { RectF(it).apply { offset(dx, dy) } },
    )

    internal fun copy(
        text: String = this.text,
        x: Float = this.x,
        y: Float = this.y,
        width: Float = this.width,
        height: Float = this.height,
        symWidth: Float = this.symWidth,
        symHeight: Float = this.symHeight,
        angle: Float = this.angle,
        isDetectorRegion: Boolean = this.isDetectorRegion,
        lines: List<RectF> = this.lines,
    ) = OcrBox(
        text = text,
        x = x,
        y = y,
        width = width,
        height = height,
        symWidth = symWidth,
        symHeight = symHeight,
        angle = angle,
        isDetectorRegion = isDetectorRegion,
        lines = lines,
    )
}

/**
 * Stores the raw geometry produced by ML Kit or BubbleDetector before any merging,
 * expansion, or collision shifting so the renderer can enforce a reliable minimum cover.
 */
data class ProtectedBounds(
    val rect: RectF,
    val fromDetector: Boolean,
    val symWidth: Float,
    val symHeight: Float,
    val angle: Float,
    /** The boxes of the text lines of the original text; empty when only the whole box is known. */
    val lines: List<RectF> = emptyList(),
) {
    /** The rectangles that hide the original text: its lines, or the whole box when no lines are known. */
    val coverRects: List<RectF>
        get() = if (lines.isEmpty()) listOf(rect) else lines
}

object BlockBoundsRegistry {
    /**
     * A block is looked up by what it is on the page (its original text and its box), not by the block object.
     * The translation is written into the block after the OCR, and that changes what the block equals and
     * hashes to, so a lookup by the block itself finds nothing when the page is drawn.
     */
    private data class Key(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val angle: Float,
    )

    private fun TranslationBlock.key() = Key(text, x, y, width, height, angle)

    private const val MAX_ENTRIES = 4096

    private val boundsMap: MutableMap<Key, ProtectedBounds> = Collections.synchronizedMap(
        object : LinkedHashMap<Key, ProtectedBounds>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ProtectedBounds>?): Boolean =
                size > MAX_ENTRIES
        },
    )

    fun record(block: TranslationBlock, bounds: ProtectedBounds) {
        boundsMap[block.key()] = bounds
    }

    fun get(block: TranslationBlock): ProtectedBounds? = boundsMap[block.key()]

    fun transfer(from: TranslationBlock, to: TranslationBlock, mergedBounds: ProtectedBounds? = null) {
        val effective = mergedBounds ?: boundsMap[from.key()] ?: return
        boundsMap[to.key()] = effective
    }
}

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
        val filterOptions = AiConfig.translation?.filter
        val page = PageTranslation(imgWidth = bitmap.width.toFloat(), imgHeight = bitmap.height.toFloat())
        val isHybridMode = (mode == OcrMode.HYBRID)
        PipelineTrace.note(
            "ocr.input",
            "${bitmap.width}x${bitmap.height} mode=${mode.name} workers=$workerPermits",
        )

        when (mode) {
            OcrMode.MLKIT -> {
                val boxes = tracedFullPage(bitmap)
                if (boxes.isEmpty()) return null
                page.blocks = PipelineTrace.step("ocr.merge", { "blocks=${it.size}" }) {
                    TextBlockMerger.merge(
                        blocks = boxes.map { it.toBlock() },
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                        isHybrid = false,
                        resolveCollisionsEnabled = true,
                    )
                }
                PipelineTrace.step("ocr.attachLines") { attachOriginalLines(page.blocks, boxes) }
            }
            OcrMode.PADDLE -> {
                val image = InputImage.fromBitmap(bitmap, 0)
                val boxes = PipelineTrace.step("ocr.paddle.fullpage", { "boxes=${it.size}" }) { paddleBoxes(image) }
                if (boxes.isEmpty()) return null
                page.blocks = PipelineTrace.step("ocr.merge", { "blocks=${it.size}" }) {
                    TextBlockMerger.merge(
                        blocks = boxes.map { it.toBlock() },
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                        isHybrid = false,
                        resolveCollisionsEnabled = true,
                    )
                }
            }
            OcrMode.HYBRID -> {
                val bubbleFirst = AiConfig.translation?.bubbleFirst == true
                val (mlBoxes, regions) = PipelineTrace.step(
                    "ocr.locate",
                    { "mlkitBoxes=${it.first.size} regions=${it.second.size} bubbleFirst=$bubbleFirst" },
                ) {
                    coroutineScope {
                        val detector = async {
                            PipelineTrace.step("ocr.detector", { "regions=${it.size}" }) {
                                detectTextRegions(bitmap).orEmpty()
                            }
                        }
                        if (bubbleFirst) {
                            val found = detector.await()
                            val fullPage = if (found.isEmpty()) tracedFullPage(bitmap) else emptyList()
                            fullPage to found
                        } else {
                            val fullPage = async { tracedFullPage(bitmap) }
                            fullPage.await() to detector.await()
                        }
                    }
                }
                val cleanedMlBoxes = PipelineTrace.step("ocr.filterBoxes", { "kept=${it.size} of ${mlBoxes.size}" }) {
                    TextBlockMerger.filterBoxes(mlBoxes, filterOptions)
                }

                val missed = PipelineTrace.step(
                    "ocr.recover",
                    { "cropBoxes=${it.mlKitBoxes.size} detectorOnly=${it.detectorBoxes.size}" },
                ) {
                    recoverMissedBoxes(bitmap, cleanedMlBoxes, regions, filterOptions)
                }
                if (cleanedMlBoxes.isEmpty() && missed.mlKitBoxes.isEmpty() && missed.detectorBoxes.isEmpty()) {
                    return null
                }

                val fullCover = AiConfig.translation?.bubbleFullCoverFraction ?: DEFAULT_FULL_COVER_FRACTION
                val snapped = PipelineTrace.step("ocr.snap", { "replaced=${it.detectorBoxes.size}" }) {
                    snapToDetectorBoxes(cleanedMlBoxes + missed.mlKitBoxes, regions, fullCover)
                }
                val mlBoxesForMerge = snapped.mlKitBoxes
                val detectorBoxes = missed.detectorBoxes + snapped.detectorBoxes

                // the lines of ML Kit, for the renderer to whiten the original text line by line
                val mlKitSource = cleanedMlBoxes + missed.mlKitBoxes

                val usePaddleBox = AiConfig.translation?.hybridPaddleBox == true
                if (usePaddleBox) {
                    val refinedMl: List<OcrBox> = if (mlBoxesForMerge.isEmpty()) {
                        emptyList()
                    } else {
                        PipelineTrace.step("ocr.paddlebox.ml", { "boxes=${it.size}" }) {
                            extractPaddleBoxesFromMlKitCrops(bitmap = bitmap, mlBoxes = mlBoxesForMerge)
                        }
                    }
                    val refinedDetector: List<OcrBox> = if (detectorBoxes.isEmpty()) {
                        emptyList()
                    } else {
                        PipelineTrace.step("ocr.paddlebox.detector", { "boxes=${it.size}" }) {
                            extractPaddleBoxesFromMlKitCrops(bitmap = bitmap, mlBoxes = detectorBoxes)
                        }
                    }
                    if (refinedMl.isEmpty() && refinedDetector.isEmpty()) return null

                    val mergedPaddleBlocks = ArrayList<TranslationBlock>()
                    if (refinedMl.isNotEmpty()) {
                        mergedPaddleBlocks += TextBlockMerger.merge(
                            blocks = refinedMl.map { it.toBlock() },
                            imgWidth = bitmap.width.toFloat(),
                            imgHeight = bitmap.height.toFloat(),
                            collisionPaddingFactor = paddingFactor,
                            isHybrid = true,
                            resolveCollisionsEnabled = false,
                            detectorRegions = regions,
                        )
                    }
                    if (refinedDetector.isNotEmpty()) {
                        mergedPaddleBlocks += TextBlockMerger.merge(
                            blocks = refinedDetector.map { it.toBlock() },
                            imgWidth = bitmap.width.toFloat(),
                            imgHeight = bitmap.height.toFloat(),
                            collisionPaddingFactor = 1f,
                            isHybrid = true,
                            resolveCollisionsEnabled = false,
                            detectorRegions = regions,
                        )
                    }
                    PipelineTrace.step("ocr.finish", { "blocks=${page.blocks.size}" }) {
                        TextBlockMerger.resolveCollisions(
                            blocks = mergedPaddleBlocks,
                            imgWidth = bitmap.width.toFloat(),
                            imgHeight = bitmap.height.toFloat(),
                        )
                        page.blocks = TextBlockMerger.filterBlocks(mergedPaddleBlocks, filterOptions).toMutableList()
                    }
                    PipelineTrace.step("ocr.attachLines") { attachOriginalLines(page.blocks, mlKitSource) }
                    return page.takeIf { it.blocks.isNotEmpty() }
                }

                val mergedMlBlocks = PipelineTrace.step(
                    "ocr.merge",
                    { "boxes=${mlBoxesForMerge.size} -> blocks=${it.size}" },
                ) {
                    TextBlockMerger.merge(
                        blocks = mlBoxesForMerge.map { it.toBlock() },
                        imgWidth = bitmap.width.toFloat(),
                        imgHeight = bitmap.height.toFloat(),
                        collisionPaddingFactor = paddingFactor,
                        isHybrid = isHybridMode,
                        expandBlocksEnabled = false,
                        resolveCollisionsEnabled = false,
                        detectorRegions = regions,
                    )
                }
                val detectorBlocks = detectorBoxes.map { it.toBlock() }
                if (mergedMlBlocks.isEmpty() && detectorBlocks.isEmpty()) return null

                page.blocks = PipelineTrace.step(
                    "ocr.recognize+clean",
                    { "in=${mergedMlBlocks.size + detectorBlocks.size} out=${it.size}" },
                ) {
                    recognizeAndClean(bitmap, mergedMlBlocks, detectorBlocks, paddingFactor, filterOptions)
                }
                PipelineTrace.step("ocr.attachLines") { attachOriginalLines(page.blocks, mlKitSource) }
            }
        }

        return page.takeIf { it.blocks.isNotEmpty() }
    }

    /**
     * Gives each final block the ML Kit lines that lie inside its original box, only by place (nothing of the
     * merge is touched). The renderer whitens these lines one by one instead of the whole box. A line that lies
     * in several boxes goes to the smallest one; a block that gets no line keeps its whole box.
     */
    private fun attachOriginalLines(blocks: List<TranslationBlock>, boxes: List<OcrBox>) {
        val lines = boxes.flatMap { it.lines }.distinct()
        if (lines.isEmpty()) return
        val owners = blocks.mapNotNull { block -> BlockBoundsRegistry.get(block)?.let { block to it } }
        if (owners.isEmpty()) return

        val perBlock = HashMap<TranslationBlock, MutableList<RectF>>()
        for (line in lines) {
            val owner = owners
                .filter { (_, bounds) -> bounds.rect.contains(line.centerX(), line.centerY()) }
                .minByOrNull { (_, bounds) -> bounds.rect.width() * bounds.rect.height() }
                ?: continue
            perBlock.getOrPut(owner.first) { ArrayList() }.add(line)
        }
        for ((block, blockLines) in perBlock) {
            val bounds = BlockBoundsRegistry.get(block) ?: continue
            BlockBoundsRegistry.record(block, bounds.copy(lines = blockLines))
        }
    }

    private suspend fun tracedFullPage(bitmap: Bitmap): List<OcrBox> =
        PipelineTrace.step("ocr.mlkit.fullpage", { "boxes=${it.size}" }) { extractMlKitBoxesWithFilter(bitmap) }

    private class MissedBoxes(val mlKitBoxes: List<OcrBox>, val detectorBoxes: List<OcrBox>)
    private class SnapResult(val mlKitBoxes: List<OcrBox>, val detectorBoxes: List<OcrBox>)

    private suspend fun detectTextRegions(bitmap: Bitmap): List<BubbleDetector.Box>? {
        val config = AiConfig.translation ?: return null
        if (!config.bubbleDetector) return null
        val ctx = context ?: return null
        val detected = try {
            BubbleDetector.detect(ctx, bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Bubble detector failed" }
            return emptyList()
        }

        val candidates = detected
            .filter { it.classId != BubbleDetector.CLASS_BUBBLE }
            .filter { it.classId != BubbleDetector.CLASS_TEXT_FREE || config.bubbleFreeText }
            .filter { it.width >= MIN_BOX_PX && it.height >= MIN_BOX_PX }
            .sortedByDescending { it.score }

        val kept = ArrayList<BubbleDetector.Box>()
        for (box in candidates) {
            val duplicate = kept.any {
                BubbleDetector.iou(it, box) > 0.5f || insideFraction(box, it) >= REGION_DUPLICATE_INSIDE
            }
            if (!duplicate) kept.add(box)
        }
        logcat(LogPriority.DEBUG) { "[Perf] BubbleFirst: ${detected.size} boxes, ${kept.size} text regions" }
        return kept.sortedBy { it.y + it.height / 2f }
    }

    private fun insideFraction(box: BubbleDetector.Box, container: BubbleDetector.Box): Float {
        val area = box.width * box.height
        if (area <= 0f) return 0f
        val ix = min(box.x + box.width, container.x + container.width) - max(box.x, container.x)
        val iy = min(box.y + box.height, container.y + container.height) - max(box.y, container.y)
        return if (ix > 0f && iy > 0f) ix * iy / area else 0f
    }

    private suspend fun recognizeAndClean(
        bitmap: Bitmap,
        expandable: List<TranslationBlock>,
        fixed: List<TranslationBlock>,
        paddingFactor: Float,
        filterOptions: PageFilterOptions?,
    ): MutableList<TranslationBlock> {
        val geometry = expandable + fixed
        val readTimes = ConcurrentLinkedQueue<Long>()
        val recognized: List<Pair<Int, TranslationBlock>> = try {
            withDirectRecognizer { recognize ->
                val semaphore = Semaphore(permits = workerPermits)
                coroutineScope {
                    geometry.mapIndexed { idx, block ->
                        async(Dispatchers.Default) {
                            semaphore.withPermit {
                                val overlapping = geometry.filterIndexed { otherIdx, other ->
                                    otherIdx != idx && blocksOverlap(block, other)
                                }
                                val read = PipelineTrace.timed {
                                    recognizeBlockCropWithOverlapReOcr(
                                        bitmap = bitmap,
                                        block = block,
                                        overlappingBlocks = overlapping,
                                        recognizeCropBitmap = recognize,
                                    )
                                }
                                readTimes.add(read.ms)
                                TextBlockMerger.cleanAndFilterText(read.value, filterOptions)?.let { cleaned ->
                                    val updated = block.copy(text = cleaned)
                                    BlockBoundsRegistry.transfer(block, updated)
                                    idx to updated
                                }
                            }
                        }
                    }.awaitAll().filterNotNull()
                }
            }.also {
                PipelineTrace.note(
                    "ocr.paddle.reads",
                    "${PipelineTrace.summary(readTimes.toList())} permits=$workerPermits kept=${it.size}",
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Hybrid OCR recognition failed, falling back to the text of the blocks" }
            geometry.mapIndexedNotNull { idx, block ->
                TextBlockMerger.filterBlocks(listOf(block), filterOptions).firstOrNull()?.let { idx to it }
            }
        }
        if (recognized.isEmpty()) return mutableListOf()

        return PipelineTrace.step("ocr.expand+resolve+filter", { "blocks=${it.size}" }) {
            val imgW = bitmap.width.toFloat()
            val imgH = bitmap.height.toFloat()
            val sorted = recognized.sortedBy { it.first }
            val expanded = TextBlockMerger.expandBlocks(
                blocks = sorted.filter { it.first < expandable.size }.map { it.second },
                imgWidth = imgW,
                imgHeight = imgH,
                collisionPaddingFactor = paddingFactor,
            )
            val kept = TextBlockMerger.expandBlocks(
                blocks = sorted.filter { it.first >= expandable.size }.map { it.second },
                imgWidth = imgW,
                imgHeight = imgH,
                collisionPaddingFactor = 1f,
            )
            val all = (expanded + kept).toMutableList()
            TextBlockMerger.resolveCollisions(blocks = all, imgWidth = imgW, imgHeight = imgH)
            TextBlockMerger.filterBlocks(all, filterOptions).toMutableList()
        }
    }

    private suspend fun mlKitOnRegion(
        bitmap: Bitmap,
        region: BubbleDetector.Box,
        filterOptions: PageFilterOptions?,
    ): List<OcrBox> {
        if (mlKit == null) return emptyList()
        val startX = max(0, (region.x - REGION_PAD_PX).roundToInt())
        val startY = max(0, (region.y - REGION_PAD_PX).roundToInt())
        val endX = min(bitmap.width, (region.x + region.width + REGION_PAD_PX).roundToInt())
        val endY = min(bitmap.height, (region.y + region.height + REGION_PAD_PX).roundToInt())
        val cropW = endX - startX
        val cropH = endY - startY
        if (cropW < ML_KIT_MIN_SIDE || cropH < ML_KIT_MIN_SIDE) return emptyList()

        var crop: Bitmap? = null
        return try {
            crop = Bitmap.createBitmap(bitmap, startX, startY, cropW, cropH)
            val boxes = runMlKitOnBitmap(crop, offsetY = 0f, isLongPage = false)
                .map { it.shifted(startX.toFloat(), startY.toFloat()) }
            val inside = boxes.filter {
                val cx = it.x + it.width / 2f
                val cy = it.y + it.height / 2f
                cx >= region.x && cx <= region.x + region.width && cy >= region.y && cy <= region.y + region.height
            }
            TextBlockMerger.filterBoxes(inside, filterOptions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "ML Kit failed on a bubble crop" }
            emptyList()
        } finally {
            if (crop != null && crop !== bitmap && !crop.isRecycled) crop.recycle()
        }
    }

    private suspend fun <T> withDirectRecognizer(block: suspend (suspend (Bitmap) -> String) -> T): T {
        val activeSession = session
        val ctx = context
        return when {
            activeSession != null -> block { crop -> activeSession.recognizeHybridCropDirect(crop) }
            ctx != null -> HybridTextRecognizer(ctx, recognizerLanguage).use { recognizer ->
                block { crop -> recognizer.recognizeDirect(crop) }
            }
            else -> block { crop ->
                paddleBoxes(InputImage.fromBitmap(crop, 0)).joinToString("\n") { it.text.trim() }
            }
        }
    }

    private suspend fun recoverMissedBoxes(
        bitmap: Bitmap,
        existing: List<OcrBox>,
        regions: List<BubbleDetector.Box>,
        filterOptions: PageFilterOptions?,
    ): MissedBoxes {
        val none = MissedBoxes(emptyList(), emptyList())
        val config = AiConfig.translation ?: return none
        if (regions.isEmpty()) return none

        val missed = regions.filter { box ->
            !hasTextInside(box, existing) &&
                !touchesMultipleBoxes(box, existing) &&
                coveredFraction(box, existing) < config.bubbleCoveredFraction
        }
        if (missed.isEmpty()) return none

        val semaphore = Semaphore(permits = workerPermits)
        val cropTimes = ConcurrentLinkedQueue<Long>()
        val reads = coroutineScope {
            missed.map { region ->
                async(Dispatchers.Default) {
                    semaphore.withPermit {
                        val read = PipelineTrace.timed { mlKitOnRegion(bitmap, region, filterOptions) }
                        cropTimes.add(read.ms)
                        region to read.value
                    }
                }
            }.awaitAll()
        }
        PipelineTrace.note(
            "ocr.mlkit.crops",
            "${PipelineTrace.summary(cropTimes.toList())} permits=$workerPermits of ${regions.size} regions",
        )

        val cropBoxes = deduplicateTileBoxes(reads.flatMap { it.second })
        val angleSources = existing + cropBoxes
        val symWidth = medianOrDefault(angleSources.map { it.symWidth })
        val symHeight = medianOrDefault(angleSources.map { it.symHeight })
        val detectorBoxes = reads.filter { it.second.isEmpty() }.map { (region, _) ->
            OcrBox(
                text = "",
                x = region.x,
                y = region.y,
                width = region.width,
                height = region.height,
                symWidth = symWidth,
                symHeight = symHeight,
                angle = findMlKitAngleForRegion(region, angleSources),
                isDetectorRegion = true,
            )
        }
        logcat(LogPriority.DEBUG) {
            "[Perf] BubbleFirst: ${regions.size} regions, ${missed.size} not read by the full page ML Kit, " +
                "${cropBoxes.size} boxes from crops, ${detectorBoxes.size} detector-only"
        }
        return MissedBoxes(cropBoxes, detectorBoxes)
    }

    private fun findMlKitAngleForRegion(
        region: BubbleDetector.Box,
        mlBoxes: List<OcrBox>,
    ): Float {
        if (mlBoxes.isEmpty()) return 0f

        val intersecting = mlBoxes.filter { intersectsRegion(region, it) }
        if (intersecting.isNotEmpty()) {
            return intersecting.maxByOrNull { boxInsideRegionFraction(it, region) }?.angle ?: 0f
        }

        val regCenterX = region.x + region.width / 2f
        val regCenterY = region.y + region.height / 2f
        return mlBoxes.minByOrNull { box ->
            val cx = box.x + box.width / 2f
            val cy = box.y + box.height / 2f
            val dx = cx - regCenterX
            val dy = cy - regCenterY
            dx * dx + dy * dy
        }?.angle ?: 0f
    }

    private fun snapToDetectorBoxes(
        mlBoxes: List<OcrBox>,
        regions: List<BubbleDetector.Box>,
        fullCover: Float,
    ): SnapResult {
        if (mlBoxes.isEmpty() || regions.isEmpty()) return SnapResult(mlBoxes, emptyList())

        val taken = HashSet<OcrBox>()
        val replacements = ArrayList<OcrBox>()
        for (region in regions) {
            val touching = mlBoxes.filter { intersectsRegion(region, it) }
            if (touching.size != 1) continue
            val only = touching[0]
            if (only in taken) continue
            if (boxInsideRegionFraction(only, region) < fullCover) continue
            taken.add(only)
            replacements.add(
                OcrBox(
                    text = only.text,
                    x = region.x,
                    y = region.y,
                    width = region.width,
                    height = region.height,
                    symWidth = only.symWidth,
                    symHeight = only.symHeight,
                    angle = only.angle,
                    isDetectorRegion = true,
                ),
            )
        }
        logcat(LogPriority.DEBUG) { "[Perf] BubbleFirst: ${replacements.size} ML Kit boxes replaced by detector boxes" }
        return SnapResult(mlBoxes.filter { it !in taken }, replacements)
    }

    private fun intersectsRegion(region: BubbleDetector.Box, box: OcrBox): Boolean =
        box.x < region.x + region.width && box.x + box.width > region.x &&
            box.y < region.y + region.height && box.y + box.height > region.y

    private fun boxInsideRegionFraction(box: OcrBox, region: BubbleDetector.Box): Float {
        val area = box.width * box.height
        if (area <= 0f) return 0f
        val ix = min(box.x + box.width, region.x + region.width) - max(box.x, region.x)
        val iy = min(box.y + box.height, region.y + region.height) - max(box.y, region.y)
        return if (ix > 0f && iy > 0f) ix * iy / area else 0f
    }

    private fun hasTextInside(box: BubbleDetector.Box, boxes: List<OcrBox>): Boolean {
        for (other in boxes) {
            val area = other.width * other.height
            if (area <= 0f) continue
            val ix = min(box.x + box.width, other.x + other.width) - max(box.x, other.x)
            val iy = min(box.y + box.height, other.y + other.height) - max(box.y, other.y)
            if (ix > 0f && iy > 0f && ix * iy / area >= TEXT_INSIDE_FRACTION) return true
        }
        return false
    }

    private fun touchesMultipleBoxes(
        box: BubbleDetector.Box,
        boxes: List<OcrBox>,
        paddingPx: Float = 0f,
    ): Boolean {
        val bx1 = box.x - paddingPx
        val by1 = box.y - paddingPx
        val bx2 = box.x + box.width + paddingPx
        val by2 = box.y + box.height + paddingPx

        var count = 0
        for (other in boxes) {
            val overlaps = bx1 < other.x + other.width &&
                bx2 > other.x &&
                by1 < other.y + other.height &&
                by2 > other.y
            if (overlaps) {
                count++
                if (count > 1) return true
            }
        }
        return false
    }

    private fun medianOrDefault(values: List<Float>): Float =
        if (values.isEmpty()) DEFAULT_SYMBOL else values.sorted()[values.size / 2]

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
                                    isDetectorRegion = mlBox.isDetectorRegion,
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
            return runMlKitOnBitmap(original, offsetY = 0f, isLongPage = false, traceName = "ocr.mlkit.call")
        }

        val ranges = buildVerticalTileRanges(original.height, TILE_HEIGHT, TILE_OVERLAP)
        val allBoxes = mutableListOf<OcrBox>()
        PipelineTrace.note("ocr.mlkit.tiles", "long page: ${ranges.size} tiles of up to $TILE_HEIGHT px")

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
                    traceName = "ocr.mlkit.tile@$top",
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
        traceName: String? = null,
    ): List<OcrBox> {
        val useFilter = AiConfig.translation?.ocrFilter == true
        val stopwatch = PipelineTrace.stopwatch()
        val filteredBitmap = if (useFilter) createOcrGrayscaleFilterBitmap(sourceBitmap) else sourceBitmap
        val filterMs = stopwatch.lap()
        return try {
            val filteredImage = InputImage.fromBitmap(filteredBitmap, 0)
            val boxes = mlKitBoxes(filteredImage, scaleForLongPage = isLongPage).map { box ->
                if (offsetY != 0f) box.shifted(0f, offsetY) else box
            }
            if (traceName != null) {
                PipelineTrace.note(
                    traceName,
                    "${sourceBitmap.width}x${sourceBitmap.height} grayscaleFilter=$useFilter(${filterMs}ms) " +
                        "mlkit=${stopwatch.lap()}ms boxes=${boxes.size}",
                )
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
            // each line is scaled around its own centre, so it stays where it is
            val lineRects = block.lines.mapNotNull { textLine ->
                val box = textLine.boundingBox ?: return@mapNotNull null
                val halfW = box.width() * scale / 2f
                val halfH = box.height() * scale / 2f
                val cx = box.exactCenterX()
                val cy = box.exactCenterY()
                RectF(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            }
            OcrBox(
                text = block.text,
                x = newX,
                y = newY,
                width = newWidth,
                height = newHeight,
                symWidth = symbol?.width()?.toFloat() ?: DEFAULT_SYMBOL,
                symHeight = symbol?.height()?.toFloat() ?: DEFAULT_SYMBOL,
                angle = line?.angle ?: 0f,
                isDetectorRegion = false,
                lines = lineRects,
            )
        }
    }

    private suspend fun paddleBoxes(image: InputImage): List<OcrBox> {
        val recognize = paddle ?: return emptyList()
        return recognize(image).filter { it.text.isNotBlank() }
    }

    private fun OcrBox.toBlock(): TranslationBlock {
        val w = max(width, MIN_BOX_PX)
        val h = max(height, MIN_BOX_PX)
        val sw = max(symWidth, DEFAULT_SYMBOL * 0.6f)
        val sh = max(symHeight, DEFAULT_SYMBOL * 0.6f)
        val block = TranslationBlock(
            text = text,
            width = w,
            height = h,
            symWidth = sw,
            symHeight = sh,
            angle = angle,
            x = x,
            y = y,
        )
        BlockBoundsRegistry.record(
            block,
            ProtectedBounds(
                rect = RectF(x, y, x + w, y + h),
                fromDetector = isDetectorRegion,
                symWidth = sw,
                symHeight = sh,
                angle = angle,
            ),
        )
        return block
    }

    companion object {
        const val DEFAULT_SYMBOL = 15f

        private const val MIN_BOX_PX = 6f
        private const val TEXT_INSIDE_FRACTION = 0.5f
        private const val REGION_PAD_PX = 8f
        private const val ML_KIT_MIN_SIDE = 32
        private const val REGION_DUPLICATE_INSIDE = 0.8f
        private const val DEFAULT_FULL_COVER_FRACTION = 0.7f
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

class MergeOptions(
    val gapScale: Float = 1f,
    val alignScale: Float = 1f,
    val angleTolerance: Float = DEFAULT_ANGLE,
    /** Gap allowed between boxes side by side (horizontal merge) in horizontal text, as a multiple of the usual. */
    val horizontalInHorizontal: Float = 1f,
    /** Gap allowed between boxes above each other (vertical merge) in horizontal text. */
    val verticalInHorizontal: Float = 1f,
    /** Gap allowed between boxes above each other (vertical merge) in vertical text. */
    val verticalInVertical: Float = 1f,
    /** Gap allowed between boxes side by side (horizontal merge) in vertical text. */
    val horizontalInVertical: Float = 1f,
) {
    private val axisScalesDefault: Boolean
        get() = horizontalInHorizontal == 1f && verticalInHorizontal == 1f &&
            verticalInVertical == 1f && horizontalInVertical == 1f

    val isDefault: Boolean
        get() = gapScale == 1f && alignScale == 1f && angleTolerance == DEFAULT_ANGLE && axisScalesDefault

    val signature: String
        get() = if (isDefault) {
            ""
        } else {
            val axes = if (axisScalesDefault) {
                ""
            } else {
                "_${percent(horizontalInHorizontal)}_${percent(verticalInHorizontal)}" +
                    "_${percent(verticalInVertical)}_${percent(horizontalInVertical)}"
            }
            "mg${percent(gapScale)}_${percent(alignScale)}_${angleTolerance.roundToInt()}$axes"
        }

    private fun percent(value: Float) = (value * 100).roundToInt()

    companion object {
        const val DEFAULT_ANGLE = 15f
    }
}

internal object TextBlockMerger {
    private val urlPattern = Regex("(?i)(https?://\\S+|www\\.\\S+|\\S+\\.(com|net|org|io|me|cc|tv|info))")
    private val symbolsFilterPattern = Regex("""[_~•°^@#$&|\-]""")

    private const val MAX_ITERATIONS = 40
    private const val GAP_PX = 2f
    private const val MAX_DRIFT_FACTOR = 0.9f
    private const val SHRINK_STEP = 0.93f
    private const val MAX_SHRINK_STEPS = 5

    internal fun cleanAndFilterText(rawText: String, filterOptions: PageFilterOptions?): String? {
        val cleanedText = rawText
            .replace(urlPattern, "")
            .replace(symbolsFilterPattern, " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleanedText.isBlank()) return null
        if (filterOptions != null && !PageFilter.keep(cleanedText, filterOptions)) return null
        return cleanedText
    }

    internal fun filterBlocks(
        blocks: List<TranslationBlock>,
        filterOptions: PageFilterOptions?,
    ): List<TranslationBlock> = blocks.mapNotNull { block ->
        val cleaned = cleanAndFilterText(block.text, filterOptions) ?: return@mapNotNull null
        val updated = block.copy(text = cleaned)
        BlockBoundsRegistry.transfer(block, updated)
        updated
    }

    internal fun filterBoxes(
        boxes: List<OcrBox>,
        filterOptions: PageFilterOptions?,
    ): List<OcrBox> = boxes.mapNotNull { box ->
        val cleaned = cleanAndFilterText(box.text, filterOptions) ?: return@mapNotNull null
        box.copy(text = cleaned)
    }

    fun merge(
        blocks: List<TranslationBlock>,
        imgWidth: Float,
        imgHeight: Float,
        collisionPaddingFactor: Float = 1.3f,
        isHybrid: Boolean = false,
        expandBlocksEnabled: Boolean = true,
        resolveCollisionsEnabled: Boolean = true,
        detectorRegions: List<BubbleDetector.Box> = emptyList(),
    ): MutableList<TranslationBlock> {
        if (blocks.isEmpty()) return mutableListOf()

        val filterOptions = AiConfig.translation?.filter
        val mergeOptions = AiConfig.translation?.merge ?: MergeOptions()
        val afterFilterBlocks = filterBlocks(blocks, filterOptions)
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
                    if (
                        canMergeByDetectorRegion(currentMerged, currentBlocks[j], detectorRegions) &&
                        shouldMergeTextBlock(currentMerged, currentBlocks[j], isHybrid, mergeOptions)
                    ) {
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
                val updated = block.copy(
                    text = block.text.replace("\n", " ").trim(),
                    translation = block.translation?.replace("\n", " ")?.trim() ?: "",
                )
                BlockBoundsRegistry.transfer(block, updated)
                updated
            }.toMutableList()
        }

        if (resolveCollisionsEnabled) {
            resolveCollisions(resultBlocks, imgWidth, imgHeight)
        }

        return resultBlocks
    }

    private fun findRegionIndexForPoint(
        px: Float,
        py: Float,
        regions: List<BubbleDetector.Box>,
    ): Int? {
        if (regions.isEmpty()) return null
        for (i in regions.indices) {
            val r = regions[i]
            if (px >= r.x && px <= r.x + r.width && py >= r.y && py <= r.y + r.height) {
                return i
            }
        }
        return null
    }

    private fun findRegionIndexForCenter(
        block: TranslationBlock,
        regions: List<BubbleDetector.Box>,
    ): Int? = findRegionIndexForPoint(
        px = block.x + block.width / 2f,
        py = block.y + block.height / 2f,
        regions = regions,
    )

    private fun canMergeByDetectorRegion(
        r1: TranslationBlock,
        r2: TranslationBlock,
        regions: List<BubbleDetector.Box>,
    ): Boolean {
        if (regions.isEmpty()) return true
        val reg1 = findRegionIndexForCenter(r1, regions)
        val reg2 = findRegionIndexForCenter(r2, regions)
        if (reg1 == null && reg2 == null) return true
        if (reg1 == null || reg1 != reg2) return false
        val midX = ((r1.x + r1.width / 2f) + (r2.x + r2.width / 2f)) / 2f
        val midY = ((r1.y + r1.height / 2f) + (r2.y + r2.height / 2f)) / 2f
        return findRegionIndexForPoint(midX, midY, regions) == reg1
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

            val updated = block.copy(
                text = cleanedText,
                translation = cleanedTranslation,
                width = newWidth.coerceAtMost(imgWidth),
                height = newHeight.coerceAtMost(imgHeight),
                x = newX.coerceIn(0f, imgWidth - newWidth.coerceAtMost(imgWidth)),
                y = newY.coerceIn(0f, imgHeight - newHeight.coerceAtMost(imgHeight)),
            )
            BlockBoundsRegistry.transfer(block, updated)
            updated
        }.toMutableList()
    }

    internal fun resolveCollisions(blocks: MutableList<TranslationBlock>, imgWidth: Float, imgHeight: Float) {
        val n = blocks.size
        if (n < 2) return

        val origX = FloatArray(n) { blocks[it].x }
        val origY = FloatArray(n) { blocks[it].y }
        val maxDrift = FloatArray(n) { max(blocks[it].width, blocks[it].height) * MAX_DRIFT_FACTOR }

        fun shift(idx: Int, dx: Float, dy: Float): FloatArray {
            val b = blocks[idx]
            val minX = max(0f, origX[idx] - maxDrift[idx])
            val maxX = max(minX, min(imgWidth - b.width, origX[idx] + maxDrift[idx]))
            val minY = max(0f, origY[idx] - maxDrift[idx])
            val maxY = max(minY, min(imgHeight - b.height, origY[idx] + maxDrift[idx]))
            val nx = (b.x + dx).coerceIn(minX, maxX)
            val ny = (b.y + dy).coerceIn(minY, maxY)
            val updated = b.copy(x = nx, y = ny)
            BlockBoundsRegistry.transfer(b, updated)
            blocks[idx] = updated
            return floatArrayOf(nx - b.x, ny - b.y)
        }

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
                    val mtv = separationVector(blocks[i], blocks[j]) ?: continue
                    anyCollision = true

                    val mA = mobility(i)
                    val mB = mobility(j)
                    val shareA = (mA / (mA + mB)).coerceIn(0.15f, 0.85f)
                    val shareB = 1f - shareA

                    val appliedA = shift(i, mtv[0] * shareA, mtv[1] * shareA)
                    val appliedB = shift(j, -mtv[0] * shareB, -mtv[1] * shareB)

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

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                var steps = 0
                while (steps < MAX_SHRINK_STEPS && isOverlapping(blocks[i], blocks[j])) {
                    val a = blocks[i]
                    val b = blocks[j]
                    val idx = if (a.width * a.height <= b.width * b.height) i else j
                    val shrunk = shrinkAroundCenter(blocks[idx], SHRINK_STEP, imgWidth, imgHeight)
                    BlockBoundsRegistry.transfer(blocks[idx], shrunk)
                    blocks[idx] = shrunk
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
        val newW = max(PageTextExtractor.DEFAULT_SYMBOL, b.width * factor)
        val newH = max(PageTextExtractor.DEFAULT_SYMBOL, b.height * factor)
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
            if (overlap <= 0f) return null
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

    private fun required(base: Float, tolerance: Float): Float = (base / tolerance).coerceIn(0.05f, 1f)

    private fun shouldMergeTextBlock(
        r1: TranslationBlock,
        r2: TranslationBlock,
        isHybrid: Boolean,
        options: MergeOptions,
    ): Boolean {
        val angleDiff = abs(r1.angle - r2.angle)
        val angleSimilar = angleDiff < options.angleTolerance || abs(angleDiff - 180) < options.angleTolerance
        if (!angleSimilar) return false

        val alignment = options.alignScale
        val isVertical = abs(r1.angle) in 70.0..110.0
        val r1Right = r1.x + r1.width
        val r1Bottom = r1.y + r1.height
        val r2Right = r2.x + r2.width
        val r2Bottom = r2.y + r2.height

        val sH = max(r1.symHeight, max(r2.symHeight, 12f))
        val sW = max(r1.symWidth, max(r2.symWidth, 12f))

        val gapMultiplier = 1.2f * options.gapScale
        // Each direction of each kind of text has its own setting, on top of the general one.
        val gapXScale = if (isVertical) options.horizontalInVertical else options.horizontalInHorizontal
        val gapYScale = if (isVertical) options.verticalInVertical else options.verticalInHorizontal
        val maxAllowedGapX = sW * gapMultiplier * gapXScale
        val maxAllowedGapY = (if (isHybrid) sH * 2.0f * options.gapScale else sH * gapMultiplier) * gapYScale

        val yOverlap = max(0f, min(r1Bottom, r2Bottom) - max(r1.y, r2.y))
        val xOverlap = max(0f, min(r1Right, r2Right) - max(r1.x, r2.x))

        val minHeight = min(r1.height, r2.height)
        val isFullVerticalCover = yOverlap >= (minHeight * required(0.75f, alignment))

        val minWidth = min(r1.width, r2.width)
        val isFullHorizontalCover = xOverlap >= (minWidth * required(0.95f, alignment))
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
            val alignedVertically = yOverlap > (sH * 0.15f / alignment)
            val closeHorizontally = sideGap < maxAllowedGapX
            return isOriginsClose || isSideBySide || (closeHorizontally && alignedVertically)
        } else {
            val vGap = max(0f, if (r1.y < r2.y) r2.y - r1Bottom else r1.y - r2Bottom)
            if (vGap > maxAllowedGapY) return false
            if (isFullHorizontalCover && vGap <= maxAllowedGapY) return true

            val sideGap = if (r1.x < r2.x) r2.x - r1Right else r1.x - r2Right
            if (sideGap > maxAllowedGapX) return false

            val hasHighSideOverlap = xOverlap > (minWidth * required(0.70f, alignment))
            val centerR1X = r1.x + r1.width / 2f
            val centerR2X = r2.x + r2.width / 2f
            val centerTolerance = (0.35f * alignment).coerceAtMost(1f)
            val centersAligned = abs(centerR1X - centerR2X) < max(r1.width, r2.width) * centerTolerance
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

        val boundsA = BlockBoundsRegistry.get(a)
        val boundsB = BlockBoundsRegistry.get(b)
        val mergedAngle = when {
            boundsA != null && !boundsA.fromDetector -> boundsA.angle
            boundsB != null && !boundsB.fromDetector -> boundsB.angle
            a.text.length >= b.text.length -> a.angle
            else -> b.angle
        }

        val merged = TranslationBlock(
            text = joinedText,
            translation = joinedTranslation,
            width = maxX - minX,
            height = maxY - minY,
            x = minX,
            y = minY,
            angle = mergedAngle,
            symWidth = (a.symWidth * a.text.length + b.symWidth * b.text.length) / totalLen,
            symHeight = (a.symHeight * a.text.length + b.symHeight * b.text.length) / totalLen,
        )

        val unionRect = when {
            boundsA != null && boundsB != null -> RectF(boundsA.rect).apply { union(boundsB.rect) }
            boundsA != null -> RectF(boundsA.rect)
            boundsB != null -> RectF(boundsB.rect)
            else -> RectF(minX, minY, maxX, maxY)
        }
        BlockBoundsRegistry.record(
            merged,
            ProtectedBounds(
                rect = unionRect,
                fromDetector = (boundsA?.fromDetector == true) || (boundsB?.fromDetector == true),
                symWidth = merged.symWidth,
                symHeight = merged.symHeight,
                angle = merged.angle,
            ),
        )
        return merged
    }
}
