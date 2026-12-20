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
    /** The smallest readable text size, as a part of the size of the characters of the original text. */
    val minSizeFraction: Float = 0.55f,
    /** How much wider than the original box a box may become (1.4 = 40% wider). */
    val maxExpandFactor: Float = 1.4f,
    val targetLanguage: TextTranslatorLanguage? = null,
) {
    /** Changes whenever the way the text is placed changes (part of the key of saved pages). */
    val signature: String
        get() = "wf${if (enabled) 1 else 0}_${percent(minSizeFraction)}_${percent(maxExpandFactor)}"

    private fun percent(value: Float) = (value * 100).roundToInt()
}

object PageTranslationRenderer {

    private const val MIN_BOX_PX = 6f
    private const val MIN_TEXT_PX = 10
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

    /** Optional small trim/padding around the fitted text box after shrinking from all 4 sides. */
    private const val BUBBLE_TRIM_PAD_X = 2f
    private const val BUBBLE_TRIM_PAD_Y = 2f

    /**
     * Minimum bubble size relative to the detected block so original lettering is never exposed.
     * Even after shrinking from all 4 sides, the bubble cannot go below these fractions.
     */
    private const val MIN_BUBBLE_WIDTH_FRACTION = 0.65f
    private const val MIN_BUBBLE_HEIGHT_FRACTION = 0.72f
    private const val MIN_BUBBLE_SYMBOL_PAD = 1.15f

    private val whitespace = Regex("\\s+")

    private class PreparedBlock(
        val centerX: Float,
        val centerY: Float,
        val angle: Float,
        val layout: StaticLayout,
        val trimmedRect: RectF,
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
            )
        }

        for (item in prepared) {
            drawTrimmedBubble(canvas, item, fillPaint)
        }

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

        val layout = fitText(block.translation, paint, width.toInt(), height.toInt(), placed.maxNoBreakSize)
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

        val textRect = if (hasVisibleLine && minLineLeft.isFinite() && maxLineRight.isFinite()) {
            val rectLeft = (-halfLayoutW + minLineLeft - BUBBLE_TRIM_PAD_X).coerceAtLeast(-halfLayoutW)
            val rectRight = (-halfLayoutW + maxLineRight + BUBBLE_TRIM_PAD_X).coerceAtMost(halfLayoutW)
            val rectTop = (-halfLayoutH - BUBBLE_TRIM_PAD_Y).coerceAtLeast(-halfLayoutH)
            val rectBottom = (halfLayoutH + BUBBLE_TRIM_PAD_Y).coerceAtMost(halfLayoutH)
            RectF(rectLeft, rectTop, max(rectLeft + MIN_BOX_PX, rectRight), max(rectTop + MIN_BOX_PX, rectBottom))
        } else {
            RectF(-halfLayoutW, -halfLayoutH, halfLayoutW, halfLayoutH)
        }

        // الحد الأدنى لحجم الفقاعة لضمان تغطية النص الأصلي حتى بعد التقليص من الجهات الأربع
        val sourceCoverageFactor = if (block.text.isNotBlank()) 1f else 0.85f
        val minCoverW = max(
            width * MIN_BUBBLE_WIDTH_FRACTION * sourceCoverageFactor,
            min(width, max(block.symWidth * scale * MIN_BUBBLE_SYMBOL_PAD, MIN_BOX_PX)),
        )
        val minCoverH = max(
            height * MIN_BUBBLE_HEIGHT_FRACTION * sourceCoverageFactor,
            min(height, max(block.symHeight * scale * MIN_BUBBLE_SYMBOL_PAD, MIN_BOX_PX)),
        )

        val currentW = textRect.width()
        val currentH = textRect.height()
        val targetW = max(currentW, min(width, minCoverW))
        val targetH = max(currentH, min(height, minCoverH))

        val trimmedRect = RectF(
            textRect.centerX() - targetW / 2f,
            textRect.centerY() - targetH / 2f,
            textRect.centerX() + targetW / 2f,
            textRect.centerY() + targetH / 2f,
        )

        return PreparedBlock(
            centerX = left + width / 2f,
            centerY = top + height / 2f,
            angle = angle,
            layout = layout,
            trimmedRect = trimmedRect,
        )
    }

    private fun drawTrimmedBubble(
        canvas: Canvas,
        item: PreparedBlock,
        fillPaint: Paint,
    ) {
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
                MIN_TEXT_PX.toFloat(),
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
                        block = source.copy(x = newLeft / scale, width = newWidth / scale)
                        rects[index] = RectF(newLeft, rects[index].top, newLeft + newWidth, rects[index].bottom)
                        textWidth = newWidth
                    }
                }
            }

            val limit = maxSizeFor(textWidth, longest).toInt()
            result.add(Placed(block, paddingX, if (limit >= MIN_TEXT_PX) limit else null))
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
        maxNoBreakSize: Int? = null,
    ): StaticLayout {
        val low = MIN_TEXT_PX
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
