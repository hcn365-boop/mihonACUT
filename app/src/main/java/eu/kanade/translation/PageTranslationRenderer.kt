package eu.kanade.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.translator.TextTranslatorLanguage
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Keeps a word of the translation from being cut across lines. In order:
 * 1. the text size is limited so the longest word fits the width of the box;
 * 2. if that makes the text smaller than the smallest readable size, the side padding of the box is removed;
 * 3. if that is not enough, the box becomes wider, within clear limits (the maximum, the edges of the page and
 *    the neighbouring boxes), and the white behind each line of the translation follows it.
 * Nothing of this is used when the translation language is written without spaces ([targetLanguage]).
 */
class WordFitOptions(
    val enabled: Boolean = true,
    /**
     * The smallest readable text size, as a part of the size of the characters of the original text
     * (0.85 = 85%). Kept between 40% and 200%.
     */
    minSizeFraction: Float = 0.85f,
    /** How much wider than the original box a box may become (2.0 = 100% wider). Kept between 0% and 150%. */
    maxExpandFactor: Float = 2.0f,
    val targetLanguage: TextTranslatorLanguage? = null,
    /** The smallest text size in pixels, whatever the size of the original text. */
    minTextPx: Int = 17,
    /**
     * How much of the unused space around the white behind the lines of the translation is cut away, from 0
     * (nothing: every line is as wide as the box of the block) to 1 (everything: the white hugs the text). It
     * counts on the left and right of every line, above the first line and below the last one. With 0.5 and
     * 10 px of unused space above the text, 5 px are cut.
     */
    bubbleTrimFraction: Float = 1f,
) {
    val minSizeFraction: Float = minSizeFraction.coerceIn(0.40f, 2.00f)
    val maxExpandFactor: Float = maxExpandFactor.coerceIn(1.0f, 2.5f)
    val minTextPx: Int = minTextPx.coerceIn(4, 100)
    val bubbleTrimFraction: Float = bubbleTrimFraction.coerceIn(0f, 1f)

    /** Changes whenever the way the text is placed changes (part of the key of saved pages). */
    val signature: String
        get() = "wf3${if (enabled) 1 else 0}_${percent(this.minSizeFraction)}_${percent(this.maxExpandFactor)}" +
            "_${this.minTextPx}_${percent(this.bubbleTrimFraction)}"

    private fun percent(value: Float) = (value * 100).roundToInt()
}

object PageTranslationRenderer {

    private const val MIN_BOX_PX = 6f
    private const val MAX_TEXT_PX = 220

    /** The part of the width of a box kept empty on each side of the text. */
    private const val TEXT_PADDING = 0.01f

    /** The part of the height of a box kept empty above and below the text. */
    private const val TEXT_PADDING_Y = 0.01f

    /** Words are measured at this text size; the width grows in proportion to the size. */
    private const val MEASURE_SIZE = 100f

    /** Measuring is not exact to the pixel, so a word may use only this part of the width. */
    private const val FIT_SAFETY = 0.98f

    /** Free pixels kept between a box that grows and the box next to it. */
    private const val NEIGHBOUR_GAP = 8f

    /** A box turned by up to this many degrees still counts as straight. */
    private const val GROW_MAX_ANGLE = 5f
    private const val BUBBLE_COLOR = Color.WHITE

    /**
     * Text written vertically (Japanese, Chinese, Korean) is cut into tall narrow boxes, and its angle is vertical.
     * A translation does not fit them: it ends up in a few narrow columns, or turned on its side. So when the
     * original language is Japanese, Chinese or Korean and the angle of a block is vertical, the box is made wider
     * (its width becomes [REFLOW_ASPECT] times its height, within the limits of the page, of the boxes next to it
     * and of the largest widening of [WordFitOptions]) and the translation is drawn upright.
     * The language of the translation does not matter. false: boxes stay as they are.
     */
    private const val REFLOW_VERTICAL_TEXT = true
    private const val REFLOW_ASPECT = 0.6f

    /** An angle counts as vertical when it is within this many degrees of 90 (or -90). */
    private const val VERTICAL_ANGLE_TOLERANCE = 30f

    /** The white behind a line of the translation: this part of the text size on its left and right (at least 2 px). */
    private const val LINE_BG_PAD_X_FRACTION = 0.12f
    private const val LINE_BG_MIN_PAD_X = 2f
    private const val LINE_BG_PAD_Y = 1f

    /** Safety margin added around raw ML Kit bounds so no glyph edge is exposed. */
    private const val MLKIT_COVER_PAD_X_FRACTION = 0.35f
    private const val MLKIT_COVER_PAD_Y_FRACTION = 0.25f

    private val whitespace = Regex("\\s+")

    private class PreparedBlock(
        val centerX: Float,
        val centerY: Float,
        val angle: Float,
        val layout: StaticLayout,
        /** The white behind each line of the translation, around the centre of the block (before rotating). */
        val lineBackgrounds: List<RectF>,
        /** The white that hides the original text, one box for each of its lines (page pixels of the output). */
        val coverRects: List<RectF>,
    )

    fun render(
        source: Bitmap,
        page: PageTranslation,
        typeface: Typeface = Typeface.DEFAULT,
        boldText: Boolean = true,
        inPlace: Boolean = false,
        wordFit: WordFitOptions = WordFitOptions(),
    ): Bitmap {
        if (page.imgWidth <= 0f || page.blocks.none { it.translation.isNotBlank() }) return source
        val stopwatch = PipelineTrace.stopwatch()
        val output = if (inPlace && source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        }
        val copyMs = stopwatch.lap()
        val canvas = Canvas(output)
        val scale = output.width / page.imgWidth

        val validBlocks = page.blocks.filter { it.translation.isNotBlank() }
        if (validBlocks.isEmpty()) return output

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = BUBBLE_COLOR
        }

        val placed = placeBlocks(validBlocks, scale, output.width.toFloat(), typeface, boldText, wordFit)
        val placeMs = stopwatch.lap()
        val prepared = placed.mapNotNull { item ->
            prepareBlock(
                placed = item,
                scale = scale,
                maxCanvasW = canvas.width.toFloat(),
                maxCanvasH = canvas.height.toFloat(),
                typeface = typeface,
                boldText = boldText,
                minTextPx = wordFit.minTextPx,
                trimFraction = wordFit.bubbleTrimFraction,
            )
        }

        val prepareMs = stopwatch.lap()

        // 1. مسح النص الأصلي سطرًا سطرًا (أسطر ML Kit) ثم خلفية بيضاء لكل سطر من النص المترجم
        for (item in prepared) {
            drawBackgrounds(canvas, item, fillPaint)
        }

        val backgroundsMs = stopwatch.lap()

        // 2. رسم النص المترجم فوق الخلفيات
        for (item in prepared) {
            drawTranslatedText(canvas, item)
        }

        PipelineTrace.event(
            "render ${output.width}x${output.height} blocks=${validBlocks.size} " +
                "copy=${copyMs}ms(inPlace=$inPlace) place=${placeMs}ms prepare=${prepareMs}ms " +
                "backgrounds=${backgroundsMs}ms text=${stopwatch.lap()}ms " +
                "originalLines=${prepared.sumOf { it.coverRects.size }} " +
                "translatedLines=${prepared.sumOf { it.lineBackgrounds.size }}",
        )
        return output
    }

    private fun prepareBlock(
        placed: Placed,
        scale: Float,
        maxCanvasW: Float,
        maxCanvasH: Float,
        typeface: Typeface,
        boldText: Boolean,
        minTextPx: Int,
        trimFraction: Float,
    ): PreparedBlock? {
        val block = placed.block
        if (maxCanvasW < MIN_BOX_PX || maxCanvasH < MIN_BOX_PX) return null

        val paddingX = block.width * scale * placed.paddingX
        val paddingY = block.height * scale * TEXT_PADDING_Y

        val left = ((block.x + block.width) * scale - paddingX).coerceAtMost(maxCanvasW)
            .let { rightCandidate ->
                val rawLeft = max(block.x * scale + paddingX, 0f)
                min(rawLeft, max(0f, rightCandidate - MIN_BOX_PX))
            }
        val top = ((block.y + block.height) * scale - paddingY).coerceAtMost(maxCanvasH)
            .let { bottomCandidate ->
                val rawTop = max(block.y * scale + paddingY, 0f)
                min(rawTop, max(0f, bottomCandidate - MIN_BOX_PX))
            }
        val right = min(max((block.x + block.width) * scale - paddingX, left + MIN_BOX_PX), maxCanvasW)
        val bottom = min(max((block.y + block.height) * scale - paddingY, top + MIN_BOX_PX), maxCanvasH)

        val width = right - left
        val height = bottom - top
        if (width < MIN_BOX_PX || height < MIN_BOX_PX) return null

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.typeface = typeface
            this.isFakeBoldText = boldText
            color = Color.BLACK
        }

        val layout = fitText(block.translation, paint, width.toInt(), height.toInt(), minTextPx, placed.maxNoBreakSize)
        // المعيار الوحيد للزاوية هو زاوية ML Kit الأصلية المسجلة على الكتلة (أو الموروثة لها)
        val angle = if (placed.upright) uprightAngle(block.angle) else block.angle

        val halfLayoutW = layout.width / 2f
        val halfLayoutH = layout.height / 2f
        val fullHalfW = max(halfLayoutW, width / 2f)
        val fullHalfH = max(halfLayoutH, height / 2f)
        val padX = max(LINE_BG_MIN_PAD_X, layout.paint.textSize * LINE_BG_PAD_X_FRACTION)
        val visibleLines = (0 until layout.lineCount).filter { lineIdx ->
            !layout.text.subSequence(layout.getLineStart(lineIdx), layout.getLineEnd(lineIdx)).isBlank()
        }
        val lineBackgrounds = ArrayList<RectF>()
        visibleLines.forEachIndexed { order, lineIdx ->
            val l = min(layout.getLineLeft(lineIdx), layout.getLineRight(lineIdx))
            val r = max(layout.getLineLeft(lineIdx), layout.getLineRight(lineIdx))
            val tightLeft = (-halfLayoutW + l - padX).coerceAtLeast(-halfLayoutW)
            val tightRight = (-halfLayoutW + r + padX).coerceAtMost(halfLayoutW)
            val tightTop = (-halfLayoutH + layout.getLineTop(lineIdx) - LINE_BG_PAD_Y).coerceAtLeast(-halfLayoutH)
            val tightBottom = (-halfLayoutH + layout.getLineBottom(lineIdx) + LINE_BG_PAD_Y).coerceAtMost(halfLayoutH)

            val bgLeft = -fullHalfW + (tightLeft + fullHalfW) * trimFraction
            val bgRight = fullHalfW - (fullHalfW - tightRight) * trimFraction
            val bgTop = if (order == 0) -fullHalfH + (tightTop + fullHalfH) * trimFraction else tightTop
            val bgBottom = if (order == visibleLines.lastIndex) {
                fullHalfH - (fullHalfH - tightBottom) * trimFraction
            } else {
                tightBottom
            }
            lineBackgrounds.add(
                RectF(bgLeft, bgTop, max(bgLeft + MIN_BOX_PX, bgRight), max(bgTop + MIN_BOX_PX, bgBottom)),
            )
        }

        val protectedBounds = BlockBoundsRegistry.get(block)
        val coverRects = if (protectedBounds == null) {
            listOf(
                RectF(
                    max(0f, block.x * scale),
                    max(0f, block.y * scale),
                    min(maxCanvasW, (block.x + block.width) * scale),
                    min(maxCanvasH, (block.y + block.height) * scale),
                ),
            )
        } else {
            val hasLines = protectedBounds.lines.isNotEmpty()
            val ownBox = protectedBounds.fromDetector && !hasLines
            val coverPadX = if (ownBox) 0f else protectedBounds.symWidth * MLKIT_COVER_PAD_X_FRACTION
            val coverPadY = if (ownBox) 0f else protectedBounds.symHeight * MLKIT_COVER_PAD_Y_FRACTION
            protectedBounds.coverRects.mapNotNull { raw ->
                val l = max(0f, (raw.left - coverPadX) * scale)
                val t = max(0f, (raw.top - coverPadY) * scale)
                val r = min(maxCanvasW, (raw.right + coverPadX) * scale)
                val b = min(maxCanvasH, (raw.bottom + coverPadY) * scale)
                if (r - l >= MIN_BOX_PX && b - t >= MIN_BOX_PX) RectF(l, t, r, b) else null
            }
        }

        return PreparedBlock(
            centerX = left + width / 2f,
            centerY = top + height / 2f,
            angle = angle,
            layout = layout,
            lineBackgrounds = lineBackgrounds,
            coverRects = coverRects,
        )
    }

    private fun drawBackgrounds(
        canvas: Canvas,
        item: PreparedBlock,
        fillPaint: Paint,
    ) {
        for (cover in item.coverRects) {
            canvas.drawRect(cover, fillPaint)
        }

        canvas.save()
        canvas.translate(item.centerX, item.centerY)
        if (item.angle != 0f) canvas.rotate(item.angle)
        for (background in item.lineBackgrounds) {
            canvas.drawRect(background, fillPaint)
        }
        canvas.restore()
    }

    private fun drawTranslatedText(
        canvas: Canvas,
        item: PreparedBlock,
    ) {
        val layout = item.layout
        canvas.save()
        canvas.translate(item.centerX, item.centerY)
        if (item.angle != 0f) canvas.rotate(item.angle)
        canvas.translate(-layout.width / 2f, -layout.height / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    private class Placed(
        val block: TranslationBlock,
        val paddingX: Float,
        val maxNoBreakSize: Int?,
        /** The block came from text written vertically: the translation is drawn upright, not turned with it. */
        val upright: Boolean = false,
    )

    private fun placeBlocks(
        blocks: List<TranslationBlock>,
        scale: Float,
        canvasWidth: Float,
        typeface: Typeface,
        boldText: Boolean,
        options: WordFitOptions,
    ): List<Placed> {
        val plain = blocks.map { Placed(it, TEXT_PADDING, null) }
        // A word cannot be cut in a language written without spaces, so the rule for words is not used there.
        val wordFit = options.enabled && options.targetLanguage?.writtenWithoutSpaces != true
        val reflow = REFLOW_VERTICAL_TEXT &&
            isVerticalSourceLanguage(AiConfig.translation?.effectiveSettings()?.from)
        if (!wordFit && !reflow) return plain

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.typeface = typeface
            isFakeBoldText = boldText
            textSize = MEASURE_SIZE
        }
        val rects = blocks
            .map { RectF(it.x * scale, it.y * scale, (it.x + it.width) * scale, (it.y + it.height) * scale) }
            .toMutableList()
        val result = ArrayList<Placed>(blocks.size)

        for ((index, source) in blocks.withIndex()) {
            var block = source
            var upright = false
            var boxWidth = source.width * scale

            // Text that was vertical: a wider box, and the translation upright (the original text is still hidden
            // by the boxes of its own lines, which this does not touch).
            if (reflow && isVerticalAngle(source.angle)) {
                upright = true
                val wanted = source.height * scale * REFLOW_ASPECT
                if (wanted > boxWidth) {
                    val widest = min(boxWidth * options.maxExpandFactor, canvasWidth)
                    val (roomLeft, roomRight) = roomAround(rects, index, canvasWidth)
                    val grow = (wanted - boxWidth).coerceIn(0f, max(0f, min(widest - boxWidth, roomLeft + roomRight)))
                    if (grow > 0f) {
                        block = growSideways(block, rects, index, boxWidth, grow, roomLeft, roomRight, scale)
                        boxWidth = block.width * scale
                    }
                }
            }

            val longest = if (wordFit) longestWordWidth(block.translation, paint) else 0f
            if (longest <= 0f) {
                result.add(Placed(block, TEXT_PADDING, null, upright))
                continue
            }
            var paddingX = TEXT_PADDING
            var textWidth = boxWidth * (1f - 2f * paddingX)
            val minSize = max(
                options.minTextPx.toFloat(),
                options.minSizeFraction * min(source.symWidth, source.symHeight) * scale,
            )

            if (maxSizeFor(textWidth, longest) < minSize) {
                paddingX = 0f
                textWidth = boxWidth

                if (maxSizeFor(textWidth, longest) < minSize && (upright || canGrow(block))) {
                    val needed = longest * minSize / MEASURE_SIZE / FIT_SAFETY
                    val widest = min(boxWidth * options.maxExpandFactor, canvasWidth)
                    val (roomLeft, roomRight) = roomAround(rects, index, canvasWidth)
                    val grow = (needed - boxWidth).coerceIn(0f, max(0f, min(widest - boxWidth, roomLeft + roomRight)))
                    if (grow > 0f) {
                        block = growSideways(block, rects, index, boxWidth, grow, roomLeft, roomRight, scale)
                        textWidth = block.width * scale
                    }
                }
            }

            val limit = maxSizeFor(textWidth, longest).toInt()
            result.add(Placed(block, paddingX, if (limit >= options.minTextPx) limit else null, upright))
        }
        return result
    }

    /**
     * Makes the box of [index] wider by [grow] pixels around its centre. The side with less free room gives what it
     * cannot to the other one. The box that is made keeps the bounds of the original text of the block.
     */
    private fun growSideways(
        block: TranslationBlock,
        rects: MutableList<RectF>,
        index: Int,
        boxWidth: Float,
        grow: Float,
        roomLeft: Float,
        roomRight: Float,
        scale: Float,
    ): TranslationBlock {
        var left = grow / 2f
        var right = grow / 2f
        if (left > roomLeft) {
            right += left - roomLeft
            left = roomLeft
        }
        if (right > roomRight) {
            left = min(roomLeft, left + right - roomRight)
            right = roomRight
        }
        val newLeft = rects[index].left - left
        val newWidth = boxWidth + left + right
        val grown = block.copy(x = newLeft / scale, width = newWidth / scale)
        BlockBoundsRegistry.transfer(block, grown)
        rects[index] = RectF(newLeft, rects[index].top, newLeft + newWidth, rects[index].bottom)
        return grown
    }

    /** The original language is one whose text can be written vertically. */
    private fun isVerticalSourceLanguage(language: TextTranslatorLanguage?): Boolean = when (language) {
        TextTranslatorLanguage.JAPANESE,
        TextTranslatorLanguage.KOREAN,
        TextTranslatorLanguage.CHINESESIM,
        TextTranslatorLanguage.CHINESETRAD,
        -> true
        else -> false
    }

    /** The angle of the block is vertical (near 90 or -90 degrees), not horizontal. */
    private fun isVerticalAngle(angle: Float): Boolean {
        val normalized = ((angle % 180f) + 180f) % 180f
        return abs(normalized - 90f) <= VERTICAL_ANGLE_TOLERANCE
    }

    /**
     * The angle of a horizontal translation for a box with the angle of its original text: text that reads downwards
     * is at 90 degrees, and only its tilt away from that (or away from 0) is kept.
     */
    private fun uprightAngle(angle: Float): Float = angle - 90f * Math.round(angle / 90f)

    private fun maxSizeFor(width: Float, longest: Float): Float =
        floor(width * FIT_SAFETY * MEASURE_SIZE / longest)

    private fun canGrow(block: TranslationBlock): Boolean =
        abs(block.angle) <= GROW_MAX_ANGLE || abs(block.angle) > 85f

    private fun roomAround(rects: List<RectF>, index: Int, canvasWidth: Float): Pair<Float, Float> {
        val box = rects[index]
        var leftLimit = 0f
        var rightLimit = canvasWidth
        for ((other, rect) in rects.withIndex()) {
            if (other == index) continue
            if (rect.bottom <= box.top || rect.top >= box.bottom) continue
            if (rect.right <= box.left + 1f) leftLimit = max(leftLimit, rect.right + NEIGHBOUR_GAP)
            if (rect.left >= box.right - 1f) rightLimit = min(rightLimit, rect.left - NEIGHBOUR_GAP)
        }
        return max(0f, box.left - leftLimit) to max(0f, rightLimit - box.right)
    }

    private fun longestWordWidth(text: String, paint: TextPaint): Float {
        var longest = 0f
        for (word in text.split(whitespace)) {
            if (word.isEmpty() || hasSpacelessScript(word)) continue
            longest = max(longest, paint.measureText(word))
        }
        return longest
    }

    private fun hasSpacelessScript(word: String): Boolean {
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.HAN,
                Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA,
                Character.UnicodeScript.HANGUL,
                Character.UnicodeScript.THAI,
                Character.UnicodeScript.LAO,
                Character.UnicodeScript.KHMER,
                Character.UnicodeScript.MYANMAR,
                -> return true
                else -> Unit
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun fitText(
        text: String,
        paint: TextPaint,
        width: Int,
        height: Int,
        minTextPx: Int,
        maxNoBreakSize: Int? = null,
    ): StaticLayout {
        val low = minTextPx
        val sizeLimit = if (maxNoBreakSize != null) min(MAX_TEXT_PX, maxNoBreakSize) else MAX_TEXT_PX
        val high = max(low, min(height, sizeLimit))
        var bestSize = low
        var bestLayout: StaticLayout? = null

        var currentLow = low
        var currentHigh = high

        while (currentLow <= currentHigh) {
            val mid = (currentLow + currentHigh) / 2
            paint.textSize = mid.toFloat()

            val formattedText = formatTextToPreventCutting(text, paint, width)
            val currentLayout = layout(formattedText, paint, width)

            val fitsWidth = (0 until currentLayout.lineCount).all { lineIdx ->
                currentLayout.getLineWidth(lineIdx) <= width.toFloat()
            }
            val fitsHeight = currentLayout.height <= height

            if (fitsHeight && fitsWidth) {
                bestSize = mid
                bestLayout = currentLayout
                currentLow = mid + 1
            } else {
                currentHigh = mid - 1
            }
        }

        if (bestLayout != null) {
            paint.textSize = bestSize.toFloat()
            return bestLayout
        }

        paint.textSize = low.toFloat()
        return layout(formatTextToPreventCutting(text, paint, width), paint, width)
    }

    private fun formatTextToPreventCutting(text: String, paint: TextPaint, maxLineWidth: Int): String {
        if (maxLineWidth <= 0) return text

        val normalized = text.replace('\n', ' ').trim()
        val words = normalized.split(whitespace).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""

        val lineBuilder = StringBuilder(normalized.length)
        val currentLine = StringBuilder()

        for (word in words) {
            val candidate = if (currentLine.isEmpty()) word else "${currentLine} $word"
            if (paint.measureText(candidate) > maxLineWidth && currentLine.isNotEmpty()) {
                lineBuilder.append(currentLine).append('\n')
                currentLine.clear()
                currentLine.append(word)
            } else {
                if (currentLine.isNotEmpty()) currentLine.append(' ')
                currentLine.append(word)
            }
        }
        if (currentLine.isNotEmpty()) {
            lineBuilder.append(currentLine)
        }

        return lineBuilder.toString()
    }

    private fun layout(text: String, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, max(width, 1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.08f)
            .setBreakStrategy(StaticLayout.BREAK_STRATEGY_BALANCED)
            .build()
}
