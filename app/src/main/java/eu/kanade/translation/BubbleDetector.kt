package eu.kanade.translation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import eu.kanade.tachiyomi.ui.reader.colorize.Acceleration
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.tachiyomi.ui.reader.colorize.OrtSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Finds speech bubbles and the lettering on a comic page with a very small detector (YOLOX-tiny, int8, 5.6 MB:
 * https://huggingface.co/drmzero/ascon-bubble). It is used next to ML Kit, which sometimes misses text that
 * is perfectly clear: whatever lettering this finds and ML Kit did not is read by the second recognizer.
 *
 * The model file is not part of the code. Put `ascon-bubble-tiny-int8.onnx` in one of these places:
 * - `app/src/main/assets/bubble/` (it goes inside the app), or
 * - `<app files>/bubble/` (a file that can be replaced without a new build).
 * Without the file this object does nothing and the page is read as before.
 *
 * Input: float32 [1, 3, 448, 448], BGR, values 0..255, a piece of the page resized to fit and padded at the
 * right and bottom. Output: [1, 4116, 8] rows of centre x, centre y, width, height (input pixels), objectness
 * and the scores of 3 classes. The score of a box is objectness times its best class score.
 */
object BubbleDetector {

    const val CLASS_BUBBLE = 0
    const val CLASS_TEXT_BUBBLE = 1
    const val CLASS_TEXT_FREE = 2

    /** A box in the pixels of the page. */
    class Box(
        val classId: Int,
        val score: Float,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
    )

    private const val MODEL_NAME = "ascon-bubble-tiny-int8.onnx"
    private const val MODEL_ASSET = "bubble/$MODEL_NAME"
    private const val MODEL_DIR = "bubble"

    private const val INPUT_SIZE = 448
    private const val CLASSES = 3
    private const val ROW_SIZE = 5 + CLASSES
    private const val PAD_VALUE = 114f

    /** Boxes below this score are dropped (the model card measures at 0.4). */
    private const val MIN_SCORE = 0.45f
    private const val NMS_IOU = 0.5f

    /** Neighbouring pieces of a page share this part of their side, so a bubble cut by one is whole in the other. */
    private const val PIECE_OVERLAP = 0.5f
    private const val MAX_PIECES = 6

    /** Longer pages (webtoon strips) are left to the tiled reading of ML Kit. */
    private const val MAX_ASPECT = 3f

    private val lock = Any()
    private var environment: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "images"
    private var unavailable = false

    /** @return the boxes found on the page, or an empty list if the model file is missing or fails */
    suspend fun detect(context: Context, bitmap: Bitmap): List<Box> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@withContext emptyList()
        val opened = PipelineTrace.step("detector.open", { if (it == null) "unavailable" else "ready" }) {
            openSession(context)
        } ?: return@withContext emptyList()
        val (env, activeSession, name) = opened

        val width = bitmap.width
        val height = bitmap.height
        val side = min(width, height)
        val longSide = max(width, height)
        if (side < 64 || longSide.toFloat() / side > MAX_ASPECT) return@withContext emptyList()

        val offsets = pieceOffsets(side, longSide)
        if (offsets.size > MAX_PIECES) return@withContext emptyList()

        val startMs = SystemClock.elapsedRealtime()
        val all = ArrayList<Box>()
        // milliseconds spent on the preparation of the pieces, on the model, and on reading its output
        val times = LongArray(3)
        for (offset in offsets) {
            val left = if (height >= width) 0 else offset
            val top = if (height >= width) offset else 0
            all.addAll(detectPiece(env, activeSession, name, bitmap, left, top, side, times))
        }
        val result = PipelineTrace.step("detector.nms", { "${all.size} -> ${it.size} boxes" }) {
            nonMaxSuppression(all)
        }
        PipelineTrace.note(
            "detector.pieces",
            "page=${width}x$height pieces=${offsets.size} preprocess=${times[0]}ms " +
                "inference=${times[1]}ms decode=${times[2]}ms",
            times[0] + times[1] + times[2],
        )
        logcat(LogPriority.DEBUG) {
            "[Perf] BubbleDetector: ${offsets.size} pieces, ${result.size} boxes, " +
                "took ${SystemClock.elapsedRealtime() - startMs}ms"
        }
        result
    }

    private fun pieceOffsets(side: Int, longSide: Int): List<Int> {
        val step = max(1, (side * (1f - PIECE_OVERLAP)).toInt())
        val offsets = ArrayList<Int>()
        var offset = 0
        while (true) {
            if (offset + side >= longSide) {
                offsets.add(longSide - side)
                break
            }
            offsets.add(offset)
            offset += step
        }
        return offsets
    }

    private fun detectPiece(
        env: OrtEnvironment,
        activeSession: OrtSession,
        inputName: String,
        bitmap: Bitmap,
        left: Int,
        top: Int,
        side: Int,
        times: LongArray,
    ): List<Box> {
        var piece: Bitmap? = null
        var scaled: Bitmap? = null
        val stopwatch = PipelineTrace.stopwatch()
        try {
            piece = Bitmap.createBitmap(bitmap, left, top, side, side)
            // The piece is a square, so it fills the whole input and nothing is padded.
            scaled = if (side == INPUT_SIZE) piece else Bitmap.createScaledBitmap(piece, INPUT_SIZE, INPUT_SIZE, true)
            val scale = INPUT_SIZE.toFloat() / side

            val plane = INPUT_SIZE * INPUT_SIZE
            val pixels = IntArray(plane)
            scaled.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
            val data = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val pixel = pixels[i]
                data[i] = (pixel and 0xFF).toFloat() // blue
                data[plane + i] = ((pixel shr 8) and 0xFF).toFloat() // green
                data[2 * plane + i] = ((pixel shr 16) and 0xFF).toFloat() // red
            }

            times[0] += stopwatch.lap()
            val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
            val values = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).use { input ->
                activeSession.run(mapOf(inputName to input)).use { result ->
                    val output = (result[0] as OnnxTensor).floatBuffer
                    FloatArray(output.remaining()).also { output.get(it) }
                }
            }
            times[1] += stopwatch.lap()
            val boxes = decode(values, scale, left, top, bitmap.width, bitmap.height)
            times[2] += stopwatch.lap()
            return boxes
        } finally {
            if (scaled != null && scaled !== piece && !scaled.isRecycled) scaled.recycle()
            if (piece != null && piece !== bitmap && !piece.isRecycled) piece.recycle()
        }
    }

    /** Turns the rows of the model output into boxes in page pixels (before the overlaps are removed). */
    private fun decode(values: FloatArray, scale: Float, left: Int, top: Int, pageW: Int, pageH: Int): List<Box> {
        val rows = values.size / ROW_SIZE
        val boxes = ArrayList<Box>()
        for (row in 0 until rows) {
            val base = row * ROW_SIZE
            val objectness = values[base + 4]
            if (objectness < MIN_SCORE) continue

            var bestClass = 0
            var bestScore = values[base + 5]
            for (c in 1 until CLASSES) {
                val score = values[base + 5 + c]
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }
            val score = objectness * bestScore
            if (score < MIN_SCORE) continue

            val cx = values[base]
            val cy = values[base + 1]
            val w = values[base + 2]
            val h = values[base + 3]
            val x1 = ((cx - w / 2f) / scale + left).coerceIn(0f, pageW.toFloat())
            val y1 = ((cy - h / 2f) / scale + top).coerceIn(0f, pageH.toFloat())
            val x2 = ((cx + w / 2f) / scale + left).coerceIn(0f, pageW.toFloat())
            val y2 = ((cy + h / 2f) / scale + top).coerceIn(0f, pageH.toFloat())
            if (x2 - x1 < 2f || y2 - y1 < 2f) continue
            boxes.add(Box(bestClass, score, x1, y1, x2 - x1, y2 - y1))
        }
        return boxes
    }

    /** Keeps the best box of every group of overlapping boxes of the same class. */
    private fun nonMaxSuppression(boxes: List<Box>): List<Box> {
        val kept = ArrayList<Box>()
        for (box in boxes.sortedByDescending { it.score }) {
            if (kept.none { it.classId == box.classId && iou(it, box) > NMS_IOU }) kept.add(box)
        }
        return kept
    }

    fun iou(a: Box, b: Box): Float {
        val ix = min(a.x + a.width, b.x + b.width) - max(a.x, b.x)
        val iy = min(a.y + a.height, b.y + b.height) - max(a.y, b.y)
        if (ix <= 0f || iy <= 0f) return 0f
        val inter = ix * iy
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0f) 0f else inter / union
    }

    private data class Opened(val env: OrtEnvironment, val session: OrtSession, val inputName: String)

    private fun openSession(context: Context): Opened? {
        return synchronized(lock) { openOrCreate(context) }
    }

    private fun openOrCreate(context: Context): Opened? {
        val existing = session
        val env = environment
        if (existing != null && env != null) return Opened(env, existing, inputName)
        if (unavailable) return null

        val bytes = loadModelBytes(context.applicationContext)
        if (bytes == null) {
            unavailable = true
            logcat(LogPriority.DEBUG) { "[Perf] BubbleDetector: model file not found, detector off" }
            return null
        }
        try {
            val newEnv = OrtEnvironment.getEnvironment()
            val newSession = OrtSessions.createFromBytes(
                newEnv,
                bytes,
                MODEL_NAME,
                Acceleration.CPU,
                AiConfig.aiThreads,
            )
            environment = newEnv
            session = newSession
            inputName = newSession.inputNames.firstOrNull() ?: "images"
            return Opened(newEnv, newSession, inputName)
        } catch (e: Throwable) {
            unavailable = true
            logcat(LogPriority.ERROR, e) { "BubbleDetector: the model could not be loaded" }
            return null
        }
    }

    private fun loadModelBytes(context: Context): ByteArray? {
        val file = File(File(context.filesDir, MODEL_DIR), MODEL_NAME)
        if (file.isFile && file.length() > 0L) return runCatching { file.readBytes() }.getOrNull()
        return runCatching { context.assets.open(MODEL_ASSET).use { it.readBytes() } }.getOrNull()
    }

    /** Frees the model (it is loaded again when the next page needs it). */
    fun release() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            unavailable = false
        }
    }
}
