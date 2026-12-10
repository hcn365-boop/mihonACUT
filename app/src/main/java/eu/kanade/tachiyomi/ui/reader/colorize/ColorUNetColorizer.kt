package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.os.SystemClock
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.roundToInt
import logcat.LogPriority
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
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
 * The page is shrunk to about [LONG_SIDE] px on its long side (sides are multiples of 32) and that small
 * grayscale page is given to the model both as `gray` and as `small`, so the answer comes back at the small size.
 * Painting it on the real page is done by [ChromaRenderer], like for the other model.
 *
 * Two kinds of model file work here: the plain colorizer (inputs gray, small) and the cover colorizer
 * (inputs gray, small, tokens, brake), which needs [cover] to be set before [predict].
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

            val planar = run(pixels, w, h, pixels, w, h)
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

    override fun close() {
        session.close()
    }

    /**
     * Full-resolution mode: the model gets the whole page as `gray` and the shrunk page as `small`, and returns the
     * merged color page at full size (the same as the model's own Python/web pipeline).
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
            val grayPixels = FloatArray(width * height)
            gray8.get(0, 0, grayPixels)
            m.free(gray8)

            val planar = run(grayPixels, width, height, smallPixels, w, h)
            val plane = width * height
            val planes = ArrayList<org.opencv.core.Mat>(3)
            for (c in 0 until 3) {
                val planeMat = m.mat(height, width, CvType.CV_32F)
                planeMat.put(0, 0, planar.copyOfRange(c * plane, (c + 1) * plane))
                planes.add(planeMat)
            }
            val merged = m.mat()
            org.opencv.core.Core.merge(planes, merged)
            planes.forEach { m.free(it) }
            val out8 = m.mat()
            merged.convertTo(out8, CvType.CV_8UC3, 255.0)
            m.free(merged)
            val out = m.mat()
            Imgproc.cvtColor(out8, out, Imgproc.COLOR_RGB2RGBA)
            m.free(out8)
            val alpha = m.mat()
            org.opencv.core.Core.extractChannel(rgba, alpha, 3)
            org.opencv.core.Core.insertChannel(alpha, out, 3)
            m.free(alpha)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            org.opencv.android.Utils.matToBitmap(out, bitmap)
            logcat(LogPriority.DEBUG) {
                "[Perf] ColorUNetColorizer.direct(${width}x$height, small=${w}x$h) took ${SystemClock.elapsedRealtime() - startMs}ms"
            }
            bitmap
        }
    }

    /** Returns 3 consecutive [gw]x[gh] planes (R, G, B) in [0, 1]. */
    private fun run(gray: FloatArray, gw: Int, gh: Int, small: FloatArray, sw: Int, sh: Int): FloatArray {
        val tensors = ArrayList<OnnxTensor>(4)
        try {
            fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
                OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).also { tensors.add(it) }

            val inputs = HashMap<String, OnnxTensor>()
            inputs["gray"] = tensor(gray, 1, 1, gh.toLong(), gw.toLong())
            inputs["small"] = tensor(small, 1, 1, sh.toLong(), sw.toLong())
            if (usesCover) {
                val c = checkNotNull(cover) { "This model needs a cover" }
                inputs["tokens"] = tensor(
                    c.tokens,
                    1,
                    CoverTokens.TOKEN_COUNT.toLong(),
                    CoverTokens.TOKEN_DIM.toLong(),
                )
                inputs["brake"] = tensor(floatArrayOf(c.brake), 1)
            }
            return session.run(inputs).use { result ->
                val output = result[0] as OnnxTensor
                val expected = longArrayOf(1, 3, gh.toLong(), gw.toLong())
                require(output.info.shape.contentEquals(expected)) {
                    "Unexpected model output shape: ${output.info.shape.joinToString()}"
                }
                val buf = output.floatBuffer
                buf.rewind()
                val out = FloatArray(3 * gw * gh)
                buf.get(out, 0, out.size)
                out
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "ColorUNetColorizer: failed to run model at ${gw}x$gh" }
            throw e
        } finally {
            tensors.forEach { it.close() }
        }
    }

    companion object {
        /** Long side of the shrunk page. Smaller (for example 512) is faster and a little less detailed. */
        const val LONG_SIDE = 768
        private const val MULTIPLE = 32

        /** Bigger pages are not colored in one full-resolution pass (memory); they use the small prediction. */
        const val DIRECT_MAX_PIXELS = 16_000_000L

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
