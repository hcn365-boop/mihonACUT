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

            val planar = run(pixels, w, h)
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

    /** Returns 3 consecutive [w]x[h] planes (R, G, B) in [0, 1]. */
    private fun run(pixels: FloatArray, w: Int, h: Int): FloatArray {
        val tensors = ArrayList<OnnxTensor>(4)
        try {
            fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
                OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).also { tensors.add(it) }

            val shape = longArrayOf(1, 1, h.toLong(), w.toLong())
            val inputs = HashMap<String, OnnxTensor>()
            inputs["gray"] = tensor(pixels, *shape)
            inputs["small"] = tensor(pixels, *shape)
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
                val expected = longArrayOf(1, 3, h.toLong(), w.toLong())
                require(output.info.shape.contentEquals(expected)) {
                    "Unexpected model output shape: ${output.info.shape.joinToString()}"
                }
                val buf = output.floatBuffer
                buf.rewind()
                val out = FloatArray(3 * w * h)
                buf.get(out, 0, out.size)
                out
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "ColorUNetColorizer: failed to run model at ${w}x$h" }
            throw e
        } finally {
            tensors.forEach { it.close() }
        }
    }

    companion object {
        /** Long side of the shrunk page. Smaller (for example 512) is faster and a little less detailed. */
        const val LONG_SIDE = 768
        private const val MULTIPLE = 32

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
