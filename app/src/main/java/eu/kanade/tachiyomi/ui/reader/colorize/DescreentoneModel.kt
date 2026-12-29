package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Removes the screentone (the dot pattern) of a manga page with the model "1x Bendel Halftone" (ONNX).
 * The model keeps the size of the page: input and output are float32 [1, 3, height, width] with values 0..1.
 *
 * The page is read in square tiles of [process]'s `tileSize`. Every tile is taken with a margin of real pixels
 * around it (the overlap); the model sees the margin, but only the middle of its answer is kept, so the edges
 * of the tiles do not show. Where the page ends the edge pixels are repeated. Every tile has the same size,
 * which also suits the accelerators that need fixed shapes. A tile that is all white (or all black) comes out
 * of the model unchanged and is not run.
 *
 * Alpha is not given to the model: it is kept from the page and put back on the result.
 * The model file is in the assets, in [ASSET_DIR]. Not thread safe: use it from one coroutine at a time.
 */
class DescreentoneModel(
    context: Context,
    acceleration: Acceleration = Acceleration.CPU,
    threads: Int = 0,
) : Closeable {

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inputName: String

    init {
        val bytes = context.assets.open("$ASSET_DIR/$FILE_NAME").use { it.readBytes() }
        val createdSession = createSessionWithFallback(env, bytes, acceleration, threads)
        session = createdSession
        inputName = try {
            inspect(session)
        } catch (e: Throwable) {
            session.close()
            throw e
        }
    }

    /**
     * @param tileSize the side of a tile, in pixels
     * @param overlap the margin of real pixels around each tile, in pixels
     * @return a new bitmap of the same size; [input] is not changed or recycled
     */
    fun process(input: Bitmap, tileSize: Int, overlap: Int, cancelCheck: () -> Unit = {}): Bitmap {
        val source = if (input.config == Bitmap.Config.ARGB_8888) input else input.copy(Bitmap.Config.ARGB_8888, false)
        try {
            return run(source, tileSize, overlap, cancelCheck)
        } finally {
            if (source !== input) source.recycle()
        }
    }

    private fun run(source: Bitmap, tileSize: Int, overlap: Int, cancelCheck: () -> Unit): Bitmap {
        val width = source.width
        val height = source.height
        val tile = tileSize.coerceIn(MIN_TILE, MAX_TILE)
        val pad = overlap.coerceIn(0, (tile - MIN_CORE) / 2)
        val core = tile - 2 * pad
        val plane = tile * tile

        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            // Reused for every tile.
            val region = IntArray(plane)
            val planes = FloatArray(3 * plane)
            val result = IntArray(core * core)
            var checkedShape = false

            var y = 0
            while (y < height) {
                val h = min(core, height - y)
                var x = 0
                while (x < width) {
                    val w = min(core, width - x)
                    cancelCheck()

                    // The pixels of the page that the tile covers (the rest of the tile repeats the edge).
                    val regionX = max(0, x - pad)
                    val regionY = max(0, y - pad)
                    val regionWidth = min(width, x - pad + tile) - regionX
                    val regionHeight = min(height, y - pad + tile) - regionY
                    source.getPixels(region, 0, regionWidth, regionX, regionY, regionWidth, regionHeight)

                    // RGB without alpha, as float32 in 0..1, laid out as planes (CHW): all red, all green, all blue.
                    var lowest = 255
                    var highest = 0
                    for (ty in 0 until tile) {
                        val sourceY = (y - pad + ty).coerceIn(0, height - 1) - regionY
                        val rowStart = sourceY * regionWidth
                        val planeRow = ty * tile
                        for (tx in 0 until tile) {
                            val sourceX = (x - pad + tx).coerceIn(0, width - 1) - regionX
                            val pixel = region[rowStart + sourceX]
                            val r = (pixel shr 16) and 0xFF
                            val g = (pixel shr 8) and 0xFF
                            val b = pixel and 0xFF
                            planes[planeRow + tx] = r * INV_255
                            planes[plane + planeRow + tx] = g * INV_255
                            planes[2 * plane + planeRow + tx] = b * INV_255
                            lowest = min(lowest, min(r, min(g, b)))
                            highest = max(highest, max(r, max(g, b)))
                        }
                    }

                    if (highest - lowest <= FLAT_RANGE && (lowest >= FLAT_WHITE_MIN || highest <= FLAT_BLACK_MAX)) {
                        // A flat white or black tile: nothing to remove, the page is copied.
                        for (j in 0 until h) {
                            val from = (y + j - regionY) * regionWidth + (x - regionX)
                            System.arraycopy(region, from, result, j * w, w)
                        }
                    } else {
                        runTile(
                            planes, tile, pad,
                            region, regionX, regionY, regionWidth,
                            x, y, w, h,
                            result, checkedShape,
                        )
                        checkedShape = true
                    }
                    output.setPixels(result, 0, w, x, y, w, h)
                    x += w
                }
                y += h
            }
            return output
        } catch (e: Throwable) {
            output.recycle()
            throw e
        }
    }

    /**
     * Runs the model on one tile and writes the middle of its answer (w by h pixels) to [result], with the alpha
     * of the page. [region] holds the pixels of the page, [regionX] [regionY] [regionWidth] say where.
     */
    private fun runTile(
        planes: FloatArray,
        tile: Int,
        pad: Int,
        region: IntArray,
        regionX: Int,
        regionY: Int,
        regionWidth: Int,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        result: IntArray,
        shapeChecked: Boolean,
    ) {
        val shape = longArrayOf(1, 3, tile.toLong(), tile.toLong())
        val plane = tile * tile
        OnnxTensor.createTensor(env, FloatBuffer.wrap(planes), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { outputs ->
                val answer = outputs[0] as OnnxTensor
                if (!shapeChecked) {
                    check(answer.info.shape.contentEquals(shape)) {
                        "The model is not 1x: it gave ${answer.info.shape.joinToString()} for ${shape.joinToString()}"
                    }
                }
                // The buffer belongs to the tensor: it is read here, before the tensor is closed.
                val values = answer.floatBuffer
                for (j in 0 until h) {
                    val answerRow = (pad + j) * tile + pad
                    val regionRow = (y + j - regionY) * regionWidth + (x - regionX)
                    for (i in 0 until w) {
                        val index = answerRow + i
                        val r = toByte(values.get(index))
                        val g = toByte(values.get(plane + index))
                        val b = toByte(values.get(2 * plane + index))
                        val alpha = (region[regionRow + i] ushr 24) and 0xFF
                        result[j * w + i] = (alpha shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }
    }

    private fun toByte(value: Float): Int = (value * 255f + 0.5f).toInt().coerceIn(0, 255)

    /** Checks the model contract: one image input and one image output, 3 channels, NCHW. */
    private fun inspect(session: OrtSession): String {
        check(session.numInputs == 1L && session.numOutputs == 1L) {
            "Expected a model with one image input and one image output"
        }
        val name = session.inputNames.first()
        val shape = (session.inputInfo.getValue(name).info as? TensorInfo)?.shape
            ?: error("The model input is not a tensor")
        check(shape.size == 4 && shape[1] == 3L) { "Expected a 3-channel NCHW image input" }
        return name
    }

    override fun close() {
        session.close()
    }

    companion object {
        /** The folder of the assets that holds the model, and its file. */
        const val ASSET_DIR = "descreentone"
        const val FILE_NAME = "1x_Bendel_Halftone.onnx"

        const val MIN_TILE = 64
        const val MAX_TILE = 1024

        /** The part of a tile that is kept must stay at least this wide. */
        private const val MIN_CORE = 32
        private const val INV_255 = 1f / 255f

        // A tile is flat when its colors differ by at most 3/255 and it is nearly white or nearly black.
        private const val FLAT_RANGE = 3
        private const val FLAT_WHITE_MIN = 235
        private const val FLAT_BLACK_MAX = 20

        private fun createSessionWithFallback(
            env: OrtEnvironment,
            bytes: ByteArray,
            acceleration: Acceleration,
            threads: Int,
        ): OrtSession {
            if (acceleration == Acceleration.CPU) {
                return OrtSessions.createFromBytes(env, bytes, FILE_NAME, Acceleration.CPU, threads)
            }
            return try {
                OrtSessions.createFromBytes(env, bytes, FILE_NAME, acceleration, threads)
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) {
                    "[Perf] DescreentoneModel: $acceleration failed for $FILE_NAME, falling back to CPU (FP32)"
                }
                OrtSessions.createFromBytes(env, bytes, FILE_NAME, Acceleration.CPU, threads)
            }
        }

        /** Whether the model file was put in the assets of this build. */
        fun isAvailable(context: Context): Boolean = try {
            context.assets.list(ASSET_DIR)?.contains(FILE_NAME) == true
        } catch (_: Throwable) {
            false
        }
    }
}
