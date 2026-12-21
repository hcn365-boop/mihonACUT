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
 *    the neighbouring boxes), and the white area that hides the original text grows with it.
 * Nothing of this is used when the translation language is written without spaces ([targetLanguage]).
 */
class WordFitOptions(
    val enabled: Boolean = true,
    /**
     * The smallest readable text size, as a part of the size of the characters of the original text
     * (0.85 = 85%). Kept between 40% and 200%.
     */
    minSizeFraction: Float = 0.85f,
    /** How much wider than the original box a box may become (1.6 = 60% wider). Kept between 0% and 150%. */
    maxExpandFactor: Float = 1.6f,
    val targetLanguage: TextTranslatorLanguage? = null,
    /** The smallest text size in pixels, whatever the size of the original text. */
    minTextPx: Int = 18,
    /**
     * How much of the unused part of the bubble is cut away on each of the four sides, from 0 (nothing: the
     * whole box of the block stays white) to 1 (everything: the white hugs the text). With 0.5 and 10 px of
     * unused space above the text, 5 px are cut.
     */
    bubbleTrimFraction: Float = 0.5f,
) {
    val minSizeFraction: Float = minSizeFraction.coerceIn(0.40f, 2.00f)
    val maxExpandFactor: Float = maxExpandFactor.coerceIn(1.0f, 2.5f)
    val minTextPx: Int = minTextPx.coerceIn(4, 100)
    val bubbleTrimFraction: Float = bubbleTrimFraction.coerceIn(0f, 1f)

    /** Changes whenever the way the text is placed changes (part of the key of saved pages). */
    val signature: String
        get() = "wf${if (enabled) 1 else 0}_${percent(this.minSizeFraction)}_${percent(this.maxExpandFactor)}" +
            "_${this.minTextPx}_${percent(this.bubbleTrimFraction)}"

    private fun percent(value: Float) = (value * 100).roundToInt()
}

object PageTranslationRenderer {

    private const val MIN_BOX_PX = 6f
    private const val MAX_TEXT_PX = 220

    /** The part of the width of a box kept empty on each side of the text. */
    private const val TEXT_PADDING = 0.03f

    /** Words are measured at this text size; the width grows in proportion to the size. */
    private const val MEASURE_SIZE = 100f

    /** Measuring is not exact to the pixel, so a word may use only this part of the width. */
    private const val FIT_SAFETY = 0.98f

    /** Free pixels kept between a box that grows and the box next to it. */
    private const val NEIGHBOUR_GAP = 8f

    /** A box turned by up to this many degrees still counts as straight. */
    private const val GROW_MAX_ANGLE = 5f
    private const val BUBBLE_COLOR = Color.WHITE

    /** Blocks whose box is tilted more than this are treated as vertical and drawn straight. */
    private const val VERTICAL_ANGLE = 85f

    /** Small trim/padding around the fitted text box after shrinking from all 4 sides. */
    private const val BUBBLE_TRIM_PAD_X = 2f
    private const val BUBBLE_TRIM_PAD_Y = 2f

    /** Safety margin added around raw ML Kit bounds so no glyph edge is exposed. */
    private const val MLKIT_COVER_PAD_X_FRACTION = 0.35f
    private const val MLKIT_COVER_PAD_Y_FRACTION = 0.25f

    /**
     * When a detector region covers the block, keep at least this fraction of its height/width
     * while still allowing trimming of unused margins.
     */
    private const val DETECTOR_MIN_COVER_FRACTION = 0.85f

    private val whitespace = Regex("\\s+")

    private class PreparedBlock(
        val centerX: Float,
        val centerY: Float,
        val angle: Float,
        val layout: StaticLayout,
        val trimmedRect: RectF,
        val protectedRectWorld: RectF?,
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
        val output = if (inPlace && source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true) ?: return source
        }
        val canvas = Canvas(output)
        val scale = output.width / page.imgWidth

        val validBlocks = page.blocks.filter { it.translation.isNotBlank() }
        if (validBlocks.isEmpty()) return output

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = BUBBLE_COLOR
        }

        val placed = placeBlocks(validBlocks, scale, output.width.toFloat(), typeface, boldText, wordFit)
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

        // 1. رسم الصندوق الأبيض المتّحد مع حدود ML Kit / BubbleDetector لحماية الجهات الأربع
        for (item in prepared) {
            drawTrimmedBubble(canvas, item, fillPaint)
        }

        // 2. رسم النص المترجم فوق الفقاعة
        for (item in prepared) {
            drawTranslatedText(canvas, item)
        }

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
        val paddingY = block.height * scale * 0.03f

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
        val angle = if (abs(block.angle) <= VERTICAL_ANGLE) block.angle else 0f

        var minLineLeft = Float.POSITIVE_INFINITY
        var maxLineRight = Float.NEGATIVE_INFINITY
        var hasVisibleLine = false

        for (lineIdx in 0 until layout.lineCount) {
            val start = layout.getLineStart(lineIdx)
            val end = layout.getLineEnd(lineIdx)
            if (layout.text.subSequence(start, end).isBlank()) continue
            hasVisibleLine = true
            val l = layout.getLineLeft(lineIdx)
            val r = layout.getLineRight(lineIdx)
            minLineLeft = min(minLineLeft, min(l, r))
            maxLineRight = max(maxLineRight, max(l, r))
        }

        val halfLayoutW = layout.width / 2f
        val halfLayoutH = layout.height / 2f

        // أضيق صندوق حول النص المترجم: كل الجزء الزائد مقصوص من الجهات الأربع
        val tightRect = if (hasVisibleLine && minLineLeft.isFinite() && maxLineRight.isFinite()) {
            val rectLeft = (-halfLayoutW + minLineLeft - BUBBLE_TRIM_PAD_X).coerceAtLeast(-halfLayoutW)
            val rectRight = (-halfLayoutW + maxLineRight + BUBBLE_TRIM_PAD_X).coerceAtMost(halfLayoutW)
            val rectTop = (-halfLayoutH - BUBBLE_TRIM_PAD_Y).coerceAtLeast(-halfLayoutH)
            val rectBottom = (halfLayoutH + BUBBLE_TRIM_PAD_Y).coerceAtMost(halfLayoutH)
            RectF(rectLeft, rectTop, max(rectLeft + MIN_BOX_PX, rectRight), max(rectTop + MIN_BOX_PX, rectBottom))
        } else {
            RectF(-halfLayoutW, -halfLayoutH, halfLayoutW, halfLayoutH)
        }
        // الفقاعة كاملة (صندوق الكتلة) قبل القص؛ ما بينها وبين صندوق النص هو الجزء الزائد
        val trimmedRect = partlyTrimmed(
            tight = tightRect,
            fullHalfW = max(halfLayoutW, width / 2f),
            fullHalfH = max(halfLayoutH, height / 2f),
            trimFraction = trimFraction,
        )

        val protectedBounds = BlockBoundsRegistry.get(block)
        val protectedWorldRect = protectedBounds?.let { bounds ->
            val raw = bounds.rect
            val padX = if (bounds.fromDetector) {
                raw.width() * (1f - DETECTOR_MIN_COVER_FRACTION) * -0.5f
            } else {
                bounds.symWidth * MLKIT_COVER_PAD_X_FRACTION
            }
            val padY = if (bounds.fromDetector) {
                raw.height() * (1f - DETECTOR_MIN_COVER_FRACTION) * -0.5f
            } else {
                bounds.symHeight * MLKIT_COVER_PAD_Y_FRACTION
            }

            val l = max(0f, (raw.left - padX) * scale)
            val t = max(0f, (raw.top - padY) * scale)
            val r = min(maxCanvasW, (raw.right + padX) * scale)
            val b = min(maxCanvasH, (raw.bottom + padY) * scale)

            if (r - l >= MIN_BOX_PX && b - t >= MIN_BOX_PX) {
                RectF(l, t, r, b)
            } else {
                null
            }
        }

        return PreparedBlock(
            centerX = left + width / 2f,
            centerY = top + height / 2f,
            angle = angle,
            layout = layout,
            trimmedRect = trimmedRect,
            protectedRectWorld = protectedWorldRect,
        )
    }

    /**
     * Cuts [trimFraction] of the unused space between the whole bubble (half sizes [fullHalfW] and [fullHalfH]
     * around the centre) and the [tight] box of the text, on each of the four sides separately.
     * 1 gives [tight], 0 gives the whole bubble.
     */
    private fun partlyTrimmed(tight: RectF, fullHalfW: Float, fullHalfH: Float, trimFraction: Float): RectF {
        val left = -fullHalfW + (tight.left + fullHalfW) * trimFraction
        val top = -fullHalfH + (tight.top + fullHalfH) * trimFraction
        val right = fullHalfW - (fullHalfW - tight.right) * trimFraction
        val bottom = fullHalfH - (fullHalfH - tight.bottom) * trimFraction
        return RectF(left, top, max(left + MIN_BOX_PX, right), max(top + MIN_BOX_PX, bottom))
    }

    private fun drawTrimmedBubble(
        canvas: Canvas,
        item: PreparedBlock,
        fillPaint: Paint,
    ) {
        // 1. غطاء الحد الأدنى المعتمد على ML Kit / BubbleDetector لضمان عدم كشف الحروف الأصلية
        item.protectedRectWorld?.let { rawCover ->
            canvas.drawRect(rawCover, fillPaint)
        }

        // 2. الصندوق المُقلّص حول النص المترجم (يغطي أي توسّع للنص خارج الحدود الأصلية)
        canvas.save()
        canvas.translate(item.centerX, item.centerY)
        if (item.angle != 0f) canvas.rotate(item.angle)
        canvas.drawRect(item.trimmedRect, fillPaint)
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
        if (!options.enabled || options.targetLanguage?.writtenWithoutSpaces == true) return plain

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
            val longest = longestWordWidth(source.translation, paint)
            if (longest <= 0f) {
                result.add(plain[index])
                continue
            }
            var block = source
            var paddingX = TEXT_PADDING
            val boxWidth = source.width * scale
            var textWidth = boxWidth * (1f - 2f * paddingX)
            val minSize = max(
                options.minTextPx.toFloat(),
                options.minSizeFraction * min(source.symWidth, source.symHeight) * scale,
            )

            if (maxSizeFor(textWidth, longest) < minSize) {
                paddingX = 0f
                textWidth = boxWidth

                if (maxSizeFor(textWidth, longest) < minSize && canGrow(source)) {
                    val needed = longest * minSize / MEASURE_SIZE / FIT_SAFETY
                    val widest = min(boxWidth * options.maxExpandFactor, canvasWidth)
                    val (roomLeft, roomRight) = roomAround(rects, index, canvasWidth)
                    val grow = (needed - boxWidth).coerceIn(0f, max(0f, min(widest - boxWidth, roomLeft + roomRight)))
                    if (grow > 0f) {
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
                        val grown = source.copy(x = newLeft / scale, width = newWidth / scale)
                        BlockBoundsRegistry.transfer(source, grown)
                        block = grown
                        rects[index] = RectF(newLeft, rects[index].top, newLeft + newWidth, rects[index].bottom)
                        textWidth = newWidth
                    }
                }
            }

            val limit = maxSizeFor(textWidth, longest).toInt()
            result.add(Placed(block, paddingX, if (limit >= options.minTextPx) limit else null))
        }
        return result
    }

    private fun maxSizeFor(width: Float, longest: Float): Float =
        floor(width * FIT_SAFETY * MEASURE_SIZE / longest)

    private fun canGrow(block: TranslationBlock): Boolean =
        abs(block.angle) <= GROW_MAX_ANGLE || abs(block.angle) > VERTICAL_ANGLE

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
