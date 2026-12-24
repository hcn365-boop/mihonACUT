package eu.kanade.translation.recognizer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.mlkit.vision.common.InputImage
import eu.kanade.translation.PaddleSupport
import eu.kanade.translation.PipelineTrace
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

data class PaddleTextBlock(
    val text: String,
    val confidence: Float = 1f,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

data class TextBox(
    val minX: Int,
    val minY: Int,
    val maxX: Int,
    val maxY: Int,
)

class PaddleTextRecognizer(
    private val context: Context,
    override val language: TextRecognizerLanguage,
    private val forceHorizontal: Boolean = false,
) : TextRecognizer {

    private var ortEnvironment: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private val dictionary = mutableListOf<String>()

    private val usesWordSpaces: Boolean
        get() = language != TextRecognizerLanguage.JAPANESE &&
            language != TextRecognizerLanguage.CHINESE

    init {
        try {
            ortEnvironment = OrtEnvironment.getEnvironment()

            val detModel = context.assets.open("paddleocr/det_model.onnx").readBytes()
            val detOptions = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            detSession = ortEnvironment?.createSession(detModel, detOptions)

            val own = PaddleSupport.ownFiles(context, language)
            val recModelPath = own?.first ?: "paddleocr/rec_en_model.onnx"
            val dictPath = own?.second ?: "paddleocr/en_dict.txt"

            val recModel = context.assets.open(recModelPath).readBytes()
            val recOptions = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
            }
            recSession = ortEnvironment?.createSession(recModel, recOptions)

            BufferedReader(InputStreamReader(context.assets.open(dictPath))).use { reader ->
                dictionary.add("blank")
                reader.forEachLine { line -> dictionary.add(line) }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "PaddleOCR initialization failed for ${language.name}: ${e.message}" }
        }
    }

    override fun recognize(image: InputImage): String {
        return process(image).joinToString("\n") { it.text }
    }

    fun process(image: InputImage): List<PaddleTextBlock> {
        if (detSession == null || recSession == null || dictionary.isEmpty()) return emptyList()
        val bitmap = image.bitmapInternal ?: return emptyList()
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()

        val stopwatch = PipelineTrace.stopwatch()
        val detInput = IntArray(2)
        val boxes = detectTextBoxes(bitmap, detInput)
        val detMs = stopwatch.lap()
        if (boxes.isEmpty()) {
            PipelineTrace.event(
                "paddle crop ${bitmap.width}x${bitmap.height} det=${detMs}ms " +
                    "(input ${detInput[0]}x${detInput[1]}) lines=0",
            )
            return emptyList()
        }

        var prepMs = 0L
        var recMs = 0L
        val resultBlocks = mutableListOf<PaddleTextBlock>()

        for (box in boxes) {
            val cropW = box.maxX - box.minX
            val cropH = box.maxY - box.minY
            if (cropW < 12 || cropH < 12) continue

            var crop: Bitmap? = null
            try {
                val padX = (cropW * 0.04f).toInt()
                val padY = (cropH * 0.04f).toInt()

                val startX = max(0, box.minX - padX)
                val startY = max(0, box.minY - padY)
                val endX = min(bitmap.width, box.maxX + padX)
                val endY = min(bitmap.height, box.maxY + padY)

                val newCropW = endX - startX
                val newCropH = endY - startY
                if (newCropW < 4 || newCropH < 4) continue

                crop = Bitmap.createBitmap(bitmap, startX, startY, newCropW, newCropH)

                val deskewedCrop = applyBasicDeskewIfNecessary(crop)
                val preprocessedCrop = preprocessForRecognition(deskewedCrop)
                prepMs += stopwatch.lap()

                val (text, confidence) = recognizeCrop(preprocessedCrop)
                recMs += stopwatch.lap()

                if (deskewedCrop !== crop && !deskewedCrop.isRecycled) deskewedCrop.recycle()
                if (preprocessedCrop !== deskewedCrop && preprocessedCrop !== crop && !preprocessedCrop.isRecycled) {
                    preprocessedCrop.recycle()
                }

                if (isValidText(text, confidence)) {
                    resultBlocks.add(
                        PaddleTextBlock(
                            text = text.trim(),
                            confidence = confidence,
                            x = startX.toFloat(),
                            y = startY.toFloat(),
                            width = newCropW.toFloat(),
                            height = newCropH.toFloat(),
                        ),
                    )
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR) { "PaddleOCR crop recognition failed: ${e.message}" }
            } finally {
                if (crop != null && !crop.isRecycled) {
                    crop.recycle()
                }
            }
        }

        PipelineTrace.event(
            "paddle crop ${bitmap.width}x${bitmap.height} det=${detMs}ms (input ${detInput[0]}x${detInput[1]}) " +
                "lines=${boxes.size} prepare=${prepMs}ms recognize=${recMs}ms",
        )
        return mergeBlocksIntelligently(resultBlocks)
    }

    /** [inputSize] receives the width and height the page was scaled to for the detection model. */
    private fun detectTextBoxes(bitmap: Bitmap, inputSize: IntArray): List<TextBox> {
        var resized: Bitmap? = null
        var tensor: OnnxTensor? = null
        var result: OrtSession.Result? = null

        return try {
            val maxEdge = max(bitmap.width, bitmap.height)
            val limit = when {
                maxEdge > 2000 -> 1536f
                maxEdge > 1200 -> 1280f
                else -> 960f
            }

            // With the setting on, a small image is not blown up more than LIMITED_DET_UPSCALE times for the detection.
            val limitUpscale = AiConfig.translation?.paddleLimitUpscale == true
            val upscaleCap = if (limitUpscale) LIMITED_DET_UPSCALE else Float.MAX_VALUE
            val scale = min(min(limit / bitmap.width, limit / bitmap.height), upscaleCap)
            var targetW = (bitmap.width * scale).toInt()
            var targetH = (bitmap.height * scale).toInt()

            targetW = max(32, (targetW + 31) / 32 * 32)
            targetH = max(32, (targetH + 31) / 32 * 32)
            inputSize[0] = targetW
            inputSize[1] = targetH

            resized = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            val buffer = bitmapToFloatBuffer(resized)

            tensor = OnnxTensor.createTensor(ortEnvironment, buffer, longArrayOf(1, 3, targetH.toLong(), targetW.toLong()))
            val inputName = detSession?.inputNames?.firstOrNull() ?: "x"
            result = detSession?.run(mapOf(inputName to tensor))

            val outputValue = result?.get(0) ?: return emptyList()
            val outputTensor = outputValue as? OnnxTensor ?: return emptyList()

            val shape = outputTensor.info.shape
            if (shape.size < 4) return emptyList()

            val mapH = shape[2].toInt()
            val mapW = shape[3].toInt()
            if (mapW <= 0 || mapH <= 0) return emptyList()

            val values = FloatArray(mapH * mapW)
            outputTensor.floatBuffer.get(values)

            val scaleX = bitmap.width.toFloat() / targetW
            val scaleY = bitmap.height.toFloat() / targetH

            extractAndUnclipBoxesSafe(values, mapW, mapH, threshold = 0.4f, minArea = 30, scaleX, scaleY, bitmap.width, bitmap.height)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "PaddleOCR detection failed: ${e.message}" }
            emptyList()
        } finally {
            if (resized != null && !resized.isRecycled) resized.recycle()
            tensor?.close()
            result?.close()
        }
    }

    private fun extractAndUnclipBoxesSafe(
        map: FloatArray,
        w: Int,
        h: Int,
        threshold: Float,
        minArea: Int,
        scaleX: Float,
        scaleY: Float,
        maxWidth: Int,
        maxHeight: Int,
    ): List<TextBox> {
        val visited = BooleanArray(w * h)
        // Each cell is queued at most once in the whole map, so one array serves every region.
        val queue = IntArray(w * h)
        val rawBoxes = mutableListOf<TextBox>()
        val unclipRatio = 1.3f

        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if (visited[idx] || map[idx] < threshold) continue

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var area = 0

                var head = 0
                var tail = 0
                queue[tail++] = idx
                visited[idx] = true

                while (head < tail) {
                    val current = queue[head++]
                    val cx = current % w
                    val cy = current / w
                    area++

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (i in NEIGHBOR_DX.indices) {
                        val nx = cx + NEIGHBOR_DX[i]
                        val ny = cy + NEIGHBOR_DY[i]
                        if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue
                        val nIdx = ny * w + nx
                        if (!visited[nIdx] && map[nIdx] >= threshold) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }

                if (area >= minArea) {
                    val bw = maxX - minX
                    val bh = maxY - minY
                    if (bw < 3 && bh < 3) continue

                    val perimeter = 2 * (bw + bh)
                    val distance = if (perimeter > 0) (area * unclipRatio) / perimeter else 0f

                    val finalMinX = max(0, ((minX - distance) * scaleX).toInt())
                    val finalMinY = max(0, ((minY - distance) * scaleY).toInt())
                    val finalMaxX = min(maxWidth, ((maxX + distance) * scaleX).toInt())
                    val finalMaxY = min(maxHeight, ((maxY + distance) * scaleY).toInt())

                    val finalW = finalMaxX - finalMinX
                    val finalH = finalMaxY - finalMinY
                    if (finalW >= 5 && finalH >= 5) {
                        rawBoxes.add(TextBox(finalMinX, finalMinY, finalMaxX, finalMaxY))
                    }
                }
            }
        }

        return mergeOverlappingBoxes(rawBoxes)
    }

    private fun mergeOverlappingBoxes(boxes: List<TextBox>): List<TextBox> {
        if (boxes.size <= 1) return boxes

        val sorted = boxes.sortedBy { it.minY * 100000 + it.minX }
        val merged = mutableListOf<TextBox>()
        val used = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (used[i]) continue
            var cur = sorted[i]
            for (j in i + 1 until sorted.size) {
                if (used[j]) continue
                val other = sorted[j]

                val iou = computeIoU(cur, other)
                if (iou > 0.5f) {
                    cur = TextBox(
                        min(cur.minX, other.minX),
                        min(cur.minY, other.minY),
                        max(cur.maxX, other.maxX),
                        max(cur.maxY, other.maxY),
                    )
                    used[j] = true
                }
            }
            merged.add(cur)
        }

        return merged
    }

    private fun computeIoU(a: TextBox, b: TextBox): Float {
        val interMinX = max(a.minX, b.minX)
        val interMinY = max(a.minY, b.minY)
        val interMaxX = min(a.maxX, b.maxX)
        val interMaxY = min(a.maxY, b.maxY)

        val interW = max(0, interMaxX - interMinX)
        val interH = max(0, interMaxY - interMinY)
        val interArea = interW * interH

        if (interArea == 0) return 0f

        val aArea = (a.maxX - a.minX) * (a.maxY - a.minY)
        val bArea = (b.maxX - b.minX) * (b.maxY - b.minY)
        val unionArea = aArea + bArea - interArea

        return if (unionArea <= 0) 0f else interArea.toFloat() / unionArea
    }

    private fun preprocessForRecognition(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled || bitmap.width < 10 || bitmap.height < 10) return bitmap
        // A setting: without it the crop is read as it is, with no extra contrast or sharpening.
        if (AiConfig.translation?.paddleSharpen == false) return bitmap

        return try {
            val result = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(result)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            val contrastScale = 1.15f
            val contrastTranslate = 5f
            val colorMatrix = ColorMatrix(
                floatArrayOf(
                    contrastScale, 0f, 0f, 0f, contrastTranslate,
                    0f, contrastScale, 0f, 0f, contrastTranslate,
                    0f, 0f, contrastScale, 0f, contrastTranslate,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            paint.colorFilter = ColorMatrixColorFilter(colorMatrix)
            canvas.drawBitmap(bitmap, 0f, 0f, paint)

            val sharpened = applySharpen(result, strength = 0.25f)

            if (!result.isRecycled) result.recycle()
            sharpened
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun applySharpen(bitmap: Bitmap, strength: Float): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val output = IntArray(w * h)
        val s = strength.coerceIn(0f, 1f)

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val idx = y * w + x

                val center = pixels[idx]
                val top = pixels[(y - 1) * w + x]
                val bottom = pixels[(y + 1) * w + x]
                val left = pixels[y * w + (x - 1)]
                val right = pixels[y * w + (x + 1)]

                val rSharp = (5 * Color.red(center) - Color.red(top) - Color.red(bottom) - Color.red(left) - Color.red(right))
                val gSharp = (5 * Color.green(center) - Color.green(top) - Color.green(bottom) - Color.green(left) - Color.green(right))
                val bSharp = (5 * Color.blue(center) - Color.blue(top) - Color.blue(bottom) - Color.blue(left) - Color.blue(right))

                val rFinal = (Color.red(center) * (1 - s) + rSharp.coerceIn(0, 255) * s).toInt().coerceIn(0, 255)
                val gFinal = (Color.green(center) * (1 - s) + gSharp.coerceIn(0, 255) * s).toInt().coerceIn(0, 255)
                val bFinal = (Color.blue(center) * (1 - s) + bSharp.coerceIn(0, 255) * s).toInt().coerceIn(0, 255)

                output[idx] = Color.rgb(rFinal, gFinal, bFinal)
            }
        }

        for (x in 0 until w) {
            output[x] = pixels[x]
            output[(h - 1) * w + x] = pixels[(h - 1) * w + x]
        }
        for (y in 0 until h) {
            output[y * w] = pixels[y * w]
            output[y * w + (w - 1)] = pixels[y * w + (w - 1)]
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(output, 0, w, 0, 0, w, h)
        return result
    }

    private fun applyBasicDeskewIfNecessary(bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled) return bitmap
        if (bitmap.height > bitmap.width * 1.5) return bitmap
        if (bitmap.width < 30 || bitmap.height < 10) return bitmap

        return try {
            val angle = estimateSkewAngle(bitmap)
            if (abs(angle) < 0.5f || abs(angle) > 15f) return bitmap

            val matrix = Matrix()
            matrix.postRotate(-angle, bitmap.width / 2f, bitmap.height / 2f)
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun estimateSkewAngle(bitmap: Bitmap): Float {
        val w = bitmap.width
        val h = bitmap.height
        val scale = if (w > 300) 300f / w else 1f
        val sw = max(1, (w * scale).toInt())
        val sh = max(1, (h * scale).toInt())

        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, false)
        val gray = IntArray(sw * sh)
        small.getPixels(gray, 0, sw, 0, 0, sw, sh)
        if (!small.isRecycled) small.recycle()

        val grayF = FloatArray(sw * sh) { i ->
            val c = gray[i]
            (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
        }

        var bestAngle = 0f
        var bestScore = -1f

        // Every 2.5 degrees first, then every 0.5 degree around the best one: the same 0.5 degree precision
        // over -10..10 with 17 tries instead of 41.
        for (step in -4..4) {
            val angle = step * 2.5f
            val score = computeProjectionScore(grayF, sw, sh, angle)
            if (score > bestScore) {
                bestScore = score
                bestAngle = angle
            }
        }
        val coarseBest = bestAngle
        for (step in -4..4) {
            if (step == 0) continue
            val angle = coarseBest + step * 0.5f
            if (abs(angle) > 10f) continue
            val score = computeProjectionScore(grayF, sw, sh, angle)
            if (score > bestScore) {
                bestScore = score
                bestAngle = angle
            }
        }
        return bestAngle
    }

    private fun computeProjectionScore(gray: FloatArray, w: Int, h: Int, angleDeg: Float): Float {
        val rad = Math.toRadians(angleDeg.toDouble()).toFloat()
        val cosA = kotlin.math.cos(rad.toDouble()).toFloat()
        val sinA = kotlin.math.sin(rad.toDouble()).toFloat()
        val cx = w / 2f
        val cy = h / 2f

        val projection = FloatArray(h)
        for (y in 0 until h) {
            var rowSum = 0f
            for (x in 0 until w) {
                val rx = (x - cx) * cosA - (y - cy) * sinA + cx
                val ry = (x - cx) * sinA + (y - cy) * cosA + cy
                val ix = rx.toInt()
                val iy = ry.toInt()
                if (ix < 0 || ix >= w || iy < 0 || iy >= h) {
                    rowSum += 1f
                } else {
                    rowSum += gray[iy * w + ix]
                }
            }
            projection[y] = rowSum
        }

        val mean = projection.average().toFloat()
        var variance = 0f
        for (v in projection) variance += (v - mean) * (v - mean)
        return variance
    }

    private fun recognizeCrop(processedBitmap: Bitmap): Pair<String, Float> {
        if (processedBitmap.isRecycled || dictionary.isEmpty()) return Pair("", 0f)

        val targetHeight = 48
        val aspectRatio = processedBitmap.width.toFloat() / processedBitmap.height.toFloat()
        val targetWidth = min(320, max(48, (targetHeight * aspectRatio).toInt()))

        var resizedBitmap: Bitmap? = null
        var inputTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null

        return try {
            resizedBitmap = Bitmap.createScaledBitmap(processedBitmap, targetWidth, targetHeight, true)
            val floatBuffer = bitmapToFloatBuffer(resizedBitmap)
            val shape = longArrayOf(1, 3, targetHeight.toLong(), targetWidth.toLong())

            inputTensor = OnnxTensor.createTensor(ortEnvironment, floatBuffer, shape)
            val inputName = recSession?.inputNames?.firstOrNull() ?: "x"
            result = recSession?.run(mapOf(inputName to inputTensor))

            val outputValue = result?.get(0) ?: return Pair("", 0f)
            val outputTensor = outputValue as? OnnxTensor ?: return Pair("", 0f)

            val shapeRec = outputTensor.info.shape
            if (shapeRec.size < 3) return Pair("", 0f)

            val timeSteps = shapeRec[1].toInt()
            val classes = shapeRec[2].toInt()
            if (timeSteps <= 0 || classes <= 0) return Pair("", 0f)

            val values = FloatArray(timeSteps * classes)
            outputTensor.floatBuffer.get(values)

            decodeGreedy(values, timeSteps, classes)
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "PaddleOCR recognition failed: ${e.message}" }
            Pair("", 0f)
        } finally {
            if (resizedBitmap != null && !resizedBitmap.isRecycled) resizedBitmap.recycle()
            inputTensor?.close()
            result?.close()
        }
    }

    /** [values] holds [timeSteps] rows of [classes] scores each (the dictionary can have thousands of classes). */
    private fun decodeGreedy(values: FloatArray, timeSteps: Int, classes: Int): Pair<String, Float> {
        val extractedText = StringBuilder()
        var lastIndex = 0
        var confidenceSum = 0f
        var validCharCount = 0

        for (t in 0 until timeSteps) {
            val base = t * classes
            var maxProb = 0f
            var maxIdx = 0
            for (i in 0 until classes) {
                val score = values[base + i]
                if (score > maxProb) {
                    maxProb = score
                    maxIdx = i
                }
            }

            if (maxIdx != 0 && maxIdx != lastIndex && maxIdx < dictionary.size) {
                extractedText.append(dictionary[maxIdx])
                confidenceSum += maxProb
                validCharCount++
            }
            lastIndex = maxIdx
        }

        val finalConf = if (validCharCount == 0) 0f else (confidenceSum / validCharCount)
        return Pair(extractedText.toString().trim(), finalConf)
    }

    private fun mergeBlocksIntelligently(blocks: List<PaddleTextBlock>): List<PaddleTextBlock> {
        if (blocks.isEmpty()) return emptyList()

        return if (forceHorizontal || usesWordSpaces) {
            mergeHorizontalText(blocks)
        } else {
            mergeVerticalText(blocks)
        }
    }

    private fun mergeHorizontalText(blocks: List<PaddleTextBlock>): List<PaddleTextBlock> {
        val sortedBlocks = blocks.sortedBy { it.y }
        val lines = mutableListOf<MutableList<PaddleTextBlock>>()

        for (block in sortedBlocks) {
            var placed = false
            for (line in lines) {
                val leader = line.first()
                val currentLineCenter = line.map { it.y + it.height / 2f }.average().toFloat()
                val blockCenter = block.y + block.height / 2f
                val allowedOverlap = min(leader.height, block.height) * 0.35f

                if (abs(blockCenter - currentLineCenter) < allowedOverlap) {
                    line.add(block)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lines.add(mutableListOf(block))
            }
        }

        val result = mutableListOf<PaddleTextBlock>()
        for (line in lines) {
            line.sortBy { it.x }
            var current = line.first()

            for (i in 1 until line.size) {
                val next = line[i]
                val horizontalGap = next.x - (current.x + current.width)
                val estimatedCharWidth = if (current.text.isNotEmpty()) {
                    current.width / current.text.length
                } else {
                    current.height * 0.5f
                }

                val spaceThreshold = estimatedCharWidth * 1.6f

                if (horizontalGap <= spaceThreshold && horizontalGap >= -estimatedCharWidth) {
                    current = mergeTwoBlocks(current, next, " ")
                } else {
                    result.add(current)
                    current = next
                }
            }
            result.add(current)
        }

        return result
    }

    private fun mergeVerticalText(blocks: List<PaddleTextBlock>): List<PaddleTextBlock> {
        val sortedBlocks = blocks.sortedBy { it.x }
        val columns = mutableListOf<MutableList<PaddleTextBlock>>()

        for (block in sortedBlocks) {
            var placed = false
            for (col in columns) {
                val currentColCenter = col.map { it.x + it.width / 2f }.average().toFloat()
                val blockCenter = block.x + block.width / 2f
                val allowedOverlap = min(col.first().width, block.width) * 0.40f

                if (abs(blockCenter - currentColCenter) < allowedOverlap) {
                    col.add(block)
                    placed = true
                    break
                }
            }
            if (!placed) {
                columns.add(mutableListOf(block))
            }
        }

        val result = mutableListOf<PaddleTextBlock>()
        for (col in columns) {
            col.sortBy { it.y }
            var current = col.first()

            for (i in 1 until col.size) {
                val next = col[i]
                val verticalGap = next.y - (current.y + current.height)
                val estimatedCharHeight = if (current.text.isNotEmpty()) {
                    current.height / current.text.length
                } else {
                    current.width * 0.8f
                }

                val verticalThreshold = estimatedCharHeight * 1.5f

                if (verticalGap <= verticalThreshold && verticalGap >= -estimatedCharHeight) {
                    current = mergeTwoBlocks(current, next, "")
                } else {
                    result.add(current)
                    current = next
                }
            }
            result.add(current)
        }

        return result
    }

    private fun mergeTwoBlocks(a: PaddleTextBlock, b: PaddleTextBlock, separator: String): PaddleTextBlock {
        val newX = min(a.x, b.x)
        val newY = min(a.y, b.y)
        val newMaxX = max(a.x + a.width, b.x + b.width)
        val newMaxY = max(a.y + a.height, b.y + b.height)

        val combinedText = "${a.text}$separator${b.text}"
        val totalLen = a.text.length + b.text.length
        val avgConf = if (totalLen > 0) {
            (a.confidence * a.text.length + b.confidence * b.text.length) / totalLen
        } else {
            1f
        }

        return PaddleTextBlock(combinedText, avgConf, newX, newY, newMaxX - newX, newMaxY - newY)
    }

    private fun isValidText(text: String, confidence: Float): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || confidence < 0.35f) return false
        if (trimmed.length == 1 && !trimmed[0].isLetterOrDigit() && confidence < 0.55f) return false
        return true
    }

    private fun bitmapToFloatBuffer(bitmap: Bitmap): FloatBuffer {
        val width = bitmap.width
        val height = bitmap.height
        val area = width * height

        val floatBuffer = ByteBuffer.allocateDirect(4 * 3 * area).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val pixels = IntArray(area)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        for (i in pixels.indices) {
            val color = pixels[i]
            floatBuffer.put(i, (Color.red(color) / 255f - 0.5f) / 0.5f)
            floatBuffer.put(i + area, (Color.green(color) / 255f - 0.5f) / 0.5f)
            floatBuffer.put(i + 2 * area, (Color.blue(color) / 255f - 0.5f) / 0.5f)
        }

        floatBuffer.rewind()
        return floatBuffer
    }

    override fun close() {
        try {
            detSession?.close()
            recSession?.close()
            ortEnvironment?.close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR) { "PaddleOCR close failed: ${e.message}" }
        } finally {
            detSession = null
            recSession = null
            ortEnvironment = null
            dictionary.clear()
        }
    }

    companion object {
        /** The most a small image is enlarged for the detection when the setting to limit it is on. */
        private const val LIMITED_DET_UPSCALE = 2f

        private val NEIGHBOR_DX = intArrayOf(-1, 1, 0, 0, -1, 1, -1, 1)
        private val NEIGHBOR_DY = intArrayOf(0, 0, -1, 1, -1, -1, 1, 1)
    }
}
