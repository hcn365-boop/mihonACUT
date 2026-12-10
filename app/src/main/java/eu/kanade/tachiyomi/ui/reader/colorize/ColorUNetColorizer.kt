package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.roundToInt
import logcat.LogPriority
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import tachiyomi.core.common.util.system.logcat

/** Color tokens of a cover (reference page) and the "brake" strength the cover encoder gave it. */
class CoverTokens(val tokens: FloatArray, val brake: Float) {
    init {
        require(tokens.size == TOKEN_COUNT * TOKEN_DIM) { "Bad token count ${tokens.size}" }
    }

    companion object {
        const val TOKEN_COUNT = 64
        const val TOKEN_DIM = 256
    }
}

/**
 * Runs PianoNic/ColorUNet-Manga-61M on a page.
 *
 * Two ways to use it:
 * - [predict] (fast): the page is shrunk to about [LONG_SIDE] px on its long side (sides are multiples of 32) and that
 *   small grayscale page is given to the model both as `gray` and as `small`, so the answer comes back at the small
 *   size. Painting it on the real page is done by [ChromaRenderer], like for the other model.
 * - [colorizeDirect] (slow, exact): the whole page is `gray`, the shrunk page is `small`, and the model returns the
 *   full-size color page, as in the model's own Python / web pipeline.
 *
 * Two kinds of model file work here: the plain colorizer (inputs gray, small) and the cover colorizer
 * (inputs gray, small, tokens, brake), which needs [cover] to be set before running.
 *
 * Not thread safe: call it from one coroutine at a time.
 */
class ColorUNetColorizer(
    modelFile: File,
    acceleration: Acceleration = Acceleration.CPU,
    threads: Int = 0,
) : ColorEngine {

    /** Cover to use; only read by the cover colorizer. */
    @Volatile
    var cover: CoverTokens? = null

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val usesCover: Boolean

    init {
        check(OpenCVLoader.initLocal()) { "OpenCV native library failed to load" }
        session = OrtSessions.create(env, modelFile.absolutePath, acceleration, threads)
        val kind = kindOf(session.inputNames, session.outputNames)
        if (kind == null) {
            val message = "Not a ColorUNet colorizer: inputs=${session.inputNames}, outputs=${session.outputNames}"
            session.close()
            error(message)
        }
        usesCover = kind
    }

    override fun predict(input: Bitmap): MangaColorizer.Chroma {
        val startMs = SystemClock.elapsedRealtime()
        return MangaColorizer.Mats().use { m ->
            val rgba = m.mat()
            ChromaRenderer.toMat(input, rgba)
            val (w, h) = inferenceSize(rgba.cols(), rgba.rows())

            val gray = m.mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val small = m.mat()
            Imgproc.resize(gray, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            m.free(gray)
            small.convertTo(small, CvType.CV_32F, 1.0 / 255.0)
            val pixels = FloatArray(w * h)
            small.get(0, 0, pixels)
            m.free(small)

            val buffer = FloatBuffer.wrap(pixels)
            val planar = run(buffer, w, h, buffer, w, h) { out ->
                FloatArray(3 * w * h).also { out.get(it) }
            }
            val plane = w * h
            val rgb = FloatArray(3 * plane)
            for (i in 0 until plane) {
                rgb[3 * i] = planar[i].coerceIn(0f, 1f)
                rgb[3 * i + 1] = planar[plane + i].coerceIn(0f, 1f)
                rgb[3 * i + 2] = planar[2 * plane + i].coerceIn(0f, 1f)
            }
            logcat(LogPriority.DEBUG) {
                "[Perf] ColorUNetColorizer.predict(${w}x$h, cover=$usesCover) took ${SystemClock.elapsedRealtime() - startMs}ms"
            }
            MangaColorizer.Chroma(w, h, rgb)
        }
    }

    override fun render(input: Bitmap, chroma: MangaColorizer.Chroma, intensity: Float): Bitmap =
        ChromaRenderer.render(input, chroma, intensity)

    /**
     * Full-resolution mode: the model gets the whole page as `gray` and the shrunk page as `small`, and returns the
     * merged color page at full size. Null when the page is too big for it.
     */
    override fun colorizeDirect(input: Bitmap): Bitmap? {
        val startMs = SystemClock.elapsedRealtime()
        val width = input.width
        val height = input.height
        if (width.toLong() * height > DIRECT_MAX_PIXELS) return null
        return MangaColorizer.Mats().use { m ->
            val rgba = m.mat()
            ChromaRenderer.toMat(input, rgba)
            val gray8 = m.mat()
            Imgproc.cvtColor(rgba, gray8, Imgproc.COLOR_RGBA2GRAY)

            val (w, h) = inferenceSize(width, height)
            val small = m.mat()
            Imgproc.resize(gray8, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            small.convertTo(small, CvType.CV_32F, 1.0 / 255.0)
            val smallPixels = FloatArray(w * h)
            small.get(0, 0, smallPixels)
            m.free(small)

            gray8.convertTo(gray8, CvType.CV_32F, 1.0 / 255.0)
            // Big buffers live in native memory (not the Java heap, which is limited to a few hundred MB).
            val grayBuffer = matToNativeBuffer(gray8)
            m.free(gray8)

            val plane = width * height
            val merged = m.mat()
            run(grayBuffer, width, height, FloatBuffer.wrap(smallPixels), w, h) { out ->
                val planes = ArrayList<Mat>(3)
                for (c in 0 until 3) {
                    val planeMat = m.mat(height, width, CvType.CV_32F)
                    copyPlane(out, c * plane, planeMat, width, height)
                    planes.add(planeMat)
                }
                Core.merge(planes, merged)
                planes.forEach { m.free(it) }
            }
            val out8 = m.mat()
            merged.convertTo(out8, CvType.CV_8UC3, 255.0)
            m.free(merged)
            val out = m.mat()
            Imgproc.cvtColor(out8, out, Imgproc.COLOR_RGB2RGBA)
            m.free(out8)
            val alpha = m.mat()
            Core.extractChannel(rgba, alpha, 3)
            Core.insertChannel(alpha, out, 3)
            m.free(alpha)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(out, bitmap)
            logcat(LogPriority.DEBUG) {
                "[Perf] ColorUNetColorizer.direct(${width}x$height, small=${w}x$h) took ${SystemClock.elapsedRealtime() - startMs}ms"
            }
            bitmap
        }
    }

    override fun close() {
        session.close()
    }

    /** Copies a CV_32F Mat into a native FloatBuffer, a few rows at a time (no big Java array). */
    private fun matToNativeBuffer(mat: Mat): FloatBuffer {
        val rows = mat.rows()
        val cols = mat.cols()
        val buffer = ByteBuffer.allocateDirect(rows * cols * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val chunkRows = max(1, CHUNK_FLOATS / cols)
        var row = 0
        while (row < rows) {
            val n = minOf(chunkRows, rows - row)
            val part = mat.rowRange(row, row + n)
            val chunk = FloatArray(n * cols)
            part.get(0, 0, chunk)
            part.release()
            buffer.put(chunk)
            row += n
        }
        buffer.rewind()
        return buffer
    }

    /** Copies one plane of the model output ([offset] floats in) into a CV_32F Mat, a few rows at a time. */
    private fun copyPlane(out: FloatBuffer, offset: Int, dst: Mat, width: Int, height: Int) {
        val chunkRows = max(1, CHUNK_FLOATS / width)
        var row = 0
        while (row < height) {
            val n = minOf(chunkRows, height - row)
            val chunk = FloatArray(n * width)
            out.position(offset + row * width)
            out.get(chunk)
            dst.put(row, 0, chunk)
            row += n
        }
    }

    /**
     * Runs the model. [consume] reads the output (3 planes R, G, B of [gw]x[gh] in [0, 1]) while it is still valid;
     * the buffer is positioned at its start.
     */
    private fun <T> run(
        gray: FloatBuffer,
        gw: Int,
        gh: Int,
        small: FloatBuffer,
        sw: Int,
        sh: Int,
        consume: (FloatBuffer) -> T,
    ): T {
        val tensors = ArrayList<OnnxTensor>(4)
        try {
            fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
                OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).also { tensors.add(it) }

            fun tensor(data: FloatBuffer, vararg shape: Long): OnnxTensor {
                data.rewind()
                return OnnxTensor.createTensor(env, data, shape).also { tensors.add(it) }
            }

            val inputs = HashMap<String, OnnxTensor>()
            inputs["gray"] = tensor(gray, 1, 1, gh.toLong(), gw.toLong())
            inputs["small"] = tensor(small, 1, 1, sh.toLong(), sw.toLong())
            if (usesCover) {
                val c = checkNotNull(cover) { "This model needs a cover" }
                logcat(LogPriority.DEBUG) { "[ColorUNet] cover model: brake=${c.brake}, tokensSum=${c.tokens.sum()}" }
                inputs["tokens"] = tensor(
                    c.tokens,
                    1,
                    CoverTokens.TOKEN_COUNT.toLong(),
                    CoverTokens.TOKEN_DIM.toLong(),
                )
                inputs["brake"] = tensor(floatArrayOf(c.brake), 1)
            } else {
                logcat(LogPriority.DEBUG) { "[ColorUNet] plain model (no cover input)" }
            }
            val c = cover
            ColorDebugLog.write(
                "run: model inputs=${session.inputNames.sorted()} usesCover=$usesCover gray=${gw}x$gh small=${sw}x$sh " +
                    "brake=${c?.brake} tokensSum=${c?.tokens?.sum()} tokens[0..3]=${c?.tokens?.take(4)}",
            )
            return session.run(inputs).use { result ->
                val output = result[0] as OnnxTensor
                val expected = longArrayOf(1, 3, gh.toLong(), gw.toLong())
                require(output.info.shape.contentEquals(expected)) {
                    "Unexpected model output shape: ${output.info.shape.joinToString()}"
                }
                val buf = output.floatBuffer
                buf.rewind()
                logOutputStats(buf, gw * gh)
                buf.rewind()
                consume(buf)
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "ColorUNetColorizer: failed to run model at ${gw}x$gh" }
            throw e
        } finally {
            tensors.forEach { it.close() }
        }
    }

    /** Writes the average color of the model output (a blue cast shows as blue clearly above red). */
    private fun logOutputStats(buf: FloatBuffer, plane: Int) {
        try {
            var r = 0.0
            var g = 0.0
            var b = 0.0
            var n = 0
            var i = 0
            while (i < plane) {
                r += buf.get(i)
                g += buf.get(plane + i)
                b += buf.get(2 * plane + i)
                n++
                i += 97
            }
            if (n > 0) {
                ColorDebugLog.write(
                    "output mean RGB = %.3f %.3f %.3f  (blue minus red = %.3f)".format(r / n, g / n, b / n, (b - r) / n),
                )
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        /** Long side of the shrunk page. Smaller (for example 512) is faster and a little less detailed. */
        const val LONG_SIDE = 768
        private const val MULTIPLE = 32

        /** Bigger pages are not colored in one full-resolution pass (memory); they use the small prediction. */
        const val DIRECT_MAX_PIXELS = 12_000_000L
        private const val CHUNK_FLOATS = 1 shl 18

        fun inferenceSize(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
            val scale = LONG_SIDE.toDouble() / max(srcWidth, srcHeight).coerceAtLeast(1)
            fun snap(side: Int) = ((side * scale / MULTIPLE).roundToInt() * MULTIPLE).coerceAtLeast(MULTIPLE)
            return snap(srcWidth) to snap(srcHeight)
        }

        /** false: plain colorizer, true: cover colorizer, null: not a ColorUNet colorizer. */
        private fun kindOf(inputs: Set<String>, outputs: Set<String>): Boolean? = when {
            outputs != setOf("rgb") -> null
            inputs == setOf("gray", "small") -> false
            inputs == setOf("gray", "small", "tokens", "brake") -> true
            else -> null
        }

        /** Opens the file only to check that it is the right kind of model; throws if it is not. */
        fun validate(file: File, expectCover: Boolean) {
            val env = OrtEnvironment.getEnvironment()
            OrtSessions.create(env, file.absolutePath, Acceleration.CPU, 0).use { session ->
                val kind = kindOf(session.inputNames, session.outputNames)
                    ?: error("Not a ColorUNet colorizer: inputs=${session.inputNames}, outputs=${session.outputNames}")
                check(kind == expectCover) {
                    if (expectCover) "This is the colorizer without cover input" else "This is the colorizer with cover input"
                }
            }
        }
    }
}
