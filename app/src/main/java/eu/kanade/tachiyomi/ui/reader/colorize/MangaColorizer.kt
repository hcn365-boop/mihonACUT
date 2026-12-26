package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.os.SystemClock
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.roundToInt
import logcat.LogPriority
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import tachiyomi.core.common.util.system.logcat

/**
 * What the smart saturation does. Every share is 0..1 (a brightness is 0..1 too). The defaults are the values the
 * filter was written with.
 */
data class SmartSaturationParams(
    /** The part of a boost above 100% that is applied (0.45 = 45% of it). */
    val boost: Float = 0.45f,
    /** How much saturation is taken away in bright areas, at full protection. */
    val highlightStrength: Float = 0.70f,
    /** Brightness where the protection of bright areas starts, and where it is full. */
    val highlightStart: Float = 0.65f,
    val highlightEnd: Float = 0.96f,
    /** How much saturation is taken away from colors that are already strong. */
    val colorfulGuard: Float = 0.45f,
    /** How much saturation is taken away in the darkest areas. */
    val shadowGuard: Float = 0.20f,
    /** The most any single color may be boosted (1.15 = 115%). */
    val maxFactor: Float = 1.15f,
    /** The share of colored pixels that may reach the maximum before the boost is lowered for the page. */
    val clipTarget: Float = 0.03f,
    /** The lowest value the page guard may bring the boost down to. */
    val guardFloor: Float = 0.55f,
) {
    /** Short text of the values, part of the name of the saved pages. */
    val signature: String
        get() = listOf(
            boost,
            highlightStrength,
            highlightStart,
            highlightEnd,
            colorfulGuard,
            shadowGuard,
            maxFactor,
            clipTarget,
            guardFloor,
        ).joinToString("-") { (it * 100).roundToInt().toString() }
}

/**
 * Runs the Manga Light V6 generator (v6_generator.onnx) on a page.
 *
 * Dynamically scales input dimensions to preserve aspect ratio within [MIN_SIDE..MAX_SIDE]
 * (aligned to multiples of [STRIDE]) when the ONNX model supports dynamic spatial shapes,
 * falling back to 512x512 if the model requires fixed spatial dimensions.
 *
 * Not thread safe: call it from one coroutine at a time.
 */

class MangaColorizer(
    modelFile: File,
    acceleration: Acceleration = Acceleration.CPU,
    threads: Int = 0,
    private val guide: SamFeatures? = null,
) : Closeable {
    /**
     * Predicted RGB at inference resolution ([width] x [height]),
     * interleaved (R,G,B per pixel), values in [0, 1].
     */
    class Chroma(
        val width: Int,
        val height: Int,
        val rgb: FloatArray,
    )

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val supportsDynamicSize: Boolean

    private val zeroSam0: FloatArray? = if (guide?.level0 == null) FloatArray(256 * 64 * 64) else null
    private val zeroSam1: FloatArray? = if (guide?.level1 == null) FloatArray(256 * 32 * 32) else null
    private val zeroWd14 = FloatArray(1024)

    // Reusable 1x3 Rec.601 luminance kernel.
    private val lumaWeights = floatArrayOf(0.299f, 0.587f, 0.114f)

    init {
        check(OpenCVLoader.initLocal()) { "OpenCV native library failed to load" }
        session = OrtSessions.create(env, modelFile.absolutePath, acceleration, threads)
        val expectedInputs = setOf(INPUT_IMAGE, INPUT_SAM0, INPUT_SAM1, INPUT_WD14)
        if (session.inputNames != expectedInputs || session.outputNames != setOf(OUTPUT_RGB)) {
            val message = "Not a Manga Light V6 generator: inputs=${session.inputNames}, outputs=${session.outputNames}"
            session.close()
            error(message)
        }
        val imageInfo = session.inputInfo[INPUT_IMAGE]?.info as? TensorInfo
        val shape = imageInfo?.shape
        // Check if H and W dimensions in [N, C, H, W] are dynamic (<= 0)
        supportsDynamicSize = shape != null && shape.size == 4 && shape[2] <= 0L && shape[3] <= 0L
        logcat(LogPriority.DEBUG) {
            "[Perf] MangaColorizer initialized: inputShape=${shape?.joinToString()}, dynamicSize=$supportsDynamicSize"
        }
    }

    private inline fun <T> measureStep(name: String, block: () -> T): T {
        val startMs = SystemClock.elapsedRealtime()
        return try {
            block()
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            logcat(LogPriority.DEBUG) { "[Perf] MangaColorizer.$name took ${elapsedMs}ms" }
        }
    }

    fun predict(input: Bitmap): Chroma = measureStep("predict(${input.width}x${input.height})") {
        Mats().use { m ->
            val rgba = m.mat()
            toMat(input, rgba)
            predictFromRgba(m, rgba)
        }
    }

    internal fun predictFromRgba(m: Mats, rgba: Mat): Chroma =
        measureStep("predictFromRgba(${rgba.cols()}x${rgba.rows()})") {
            val (inferW, inferH) = computeInferenceSize(rgba.cols(), rgba.rows(), supportsDynamicSize)
            val plane = inferW * inferH

            var gray = m.mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val preWidth = inferW * PRE_REDUCE_FACTOR
            val preHeight = inferH * PRE_REDUCE_FACTOR
            if (gray.cols() > preWidth && gray.rows() > preHeight) {
                val reduced = m.mat()
                Imgproc.resize(
                    gray, reduced, Size(preWidth.toDouble(), preHeight.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA,
                )
                m.free(gray)
                gray = reduced
            }
            val small = m.mat()
            PageResizer.resizeMatLanczos2(gray, small, inferW, inferH)
            m.free(gray)

            // Model input range is [-1, 1].
            small.convertTo(small, CvType.CV_32F, 1.0 / 127.5, -1.0)
            val modelInputBuffer = FloatArray(plane)
            small.get(0, 0, modelInputBuffer)
            m.free(small)

            val modelOutputBuffer = FloatArray(3 * plane)
            measureStep("onnx.runModel(${inferW}x${inferH})") {
                runModel(modelInputBuffer, inferW, inferH, modelOutputBuffer)
            }

            val planes = ArrayList<Mat>(3)
            for (c in 0 until 3) {
                val planeMat = m.mat(inferH, inferW, CvType.CV_32F)
                val start = c * plane
                planeMat.put(0, 0, modelOutputBuffer.copyOfRange(start, start + plane))
                planes.add(planeMat)
            }
            val merged = m.mat(inferH, inferW, CvType.CV_32FC3)
            Core.merge(planes, merged)
            planes.forEach { m.free(it) }

            // Model output range is [-1, 1]; bring it to [0, 1] and clamp.
            merged.convertTo(merged, CvType.CV_32FC3, 0.5, 0.5)
            Core.max(merged, ZERO_SCALAR_3, merged)
            Core.min(merged, ONE_SCALAR_3, merged)

            val chromaOutBuffer = FloatArray(3 * plane)
            merged.get(0, 0, chromaOutBuffer)
            Chroma(inferW, inferH, chromaOutBuffer)
        }

    /**
     * Builds the colored page while reducing low-resolution upscaled lighting blur on text and sharp lines.
     * Alpha is preserved.
     */
    fun render(
        input: Bitmap,
        chroma: Chroma,
        intensity: Float = 1f,
        smartSaturation: Float = 1f,
        smartParams: SmartSaturationParams = SmartSaturationParams(),
    ): Bitmap {
        require(intensity in 0f..1.2f) { "intensity must be within 0..1.2" }
        return measureStep("render(${input.width}x${input.height}, chroma=${chroma.width}x${chroma.height}, intensity=$intensity, smartSat=$smartSaturation)") {
            Mats().use { m ->
                val rgba = m.mat()
                toMat(input, rgba)
                renderFromRgba(m, rgba, input.width, input.height, chroma, intensity, smartSaturation, smartParams)
            }
        }
    }

    internal fun renderFromRgba(
        m: Mats,
        rgba: Mat,
        width: Int,
        height: Int,
        chroma: Chroma,
        intensity: Float = 1f,
        smartSaturation: Float = 1f,
        smartParams: SmartSaturationParams = SmartSaturationParams(),
    ): Bitmap {
        require(intensity in 0f..1.2f) { "intensity must be within 0..1.2" }
        require(chroma.width > 0 && chroma.height > 0 && chroma.rgb.size == chroma.width * chroma.height * 3) {
            "Invalid chroma dimensions ${chroma.width}x${chroma.height} for buffer size ${chroma.rgb.size}"
        }
        return measureStep("renderFromRgba(${width}x${height}, chroma=${chroma.width}x${chroma.height}, intensity=$intensity, smartSat=$smartSaturation)") {
            val fullSize = Size(width.toDouble(), height.toDouble())

            val rgb = m.mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            rgb.convertTo(rgb, CvType.CV_32FC3, 1.0 / 255.0)

            val guideY = m.mat()
            luma(m, rgb, guideY)

            val modelRgb = m.mat(chroma.height, chroma.width, CvType.CV_32FC3)
            modelRgb.put(0, 0, chroma.rgb)

            // Apply smart saturation at the small model resolution (shortSide ~ 512) before upscaling.
            if (smartSaturation != 1f) {
                applyOnePassSmartSaturation(m, modelRgb, smartSaturation, smartParams)
            }

            val modelY = m.mat()
            luma(m, modelRgb, modelY)

            val fullRgb = m.mat()
            Imgproc.resize(modelRgb, fullRgb, fullSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
            m.free(modelRgb)

            val fullY = m.mat()
            Imgproc.resize(modelY, fullY, fullSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
            m.free(modelY)

            val colorY3 = m.mat()
            Core.merge(listOf(fullY, fullY, fullY), colorY3)

            val satColor = m.mat()
            Core.subtract(fullRgb, colorY3, satColor)
            m.free(fullRgb)

            val intensityScalar = Scalar(intensity.toDouble(), intensity.toDouble(), intensity.toDouble())
            Core.multiply(satColor, intensityScalar, satColor)
            Core.add(satColor, colorY3, satColor)
            Core.max(satColor, ZERO_SCALAR_3, satColor)
            Core.min(satColor, ONE_SCALAR_3, satColor)

            // Normalize to luminance 1 so only the hue/saturation remains.
            val satY = m.mat()
            luma(m, satColor, satY)
            Core.max(satY, Y_EPS_SCALAR_1, satY)

            val satY3 = m.mat()
            Core.merge(listOf(satY, satY, satY), satY3)
            m.free(satY)

            val hue = rgb
            Core.divide(satColor, satY3, hue)
            m.free(satColor)
            m.free(satY3)

            val light = fullY
            Core.max(light, LIGHT_FLOOR_SCALAR_1, light)

            val lowGuide = m.mat()
            Imgproc.blur(guideY, lowGuide, BLUR_KERNEL_SIZE)
            Core.max(lowGuide, LIGHT_FLOOR_SCALAR_1, lowGuide)

            val detail = m.mat()
            Core.divide(guideY, lowGuide, detail)
            m.free(lowGuide)

            Core.min(detail, ONE_SCALAR_1, detail)
            Core.max(detail, ZERO_SCALAR_1, detail)

            val detailShaped = m.mat()
            Core.pow(detail, DETAIL_STRENGTH.toDouble(), detailShaped)
            m.free(detail)

            val darkMask = m.mat()
            Core.min(guideY, ONE_SCALAR_1, darkMask)
            Core.max(darkMask, ZERO_SCALAR_1, darkMask)

            Core.multiply(light, detailShaped, light)
            Core.multiply(guideY, detailShaped, detailShaped)
            m.free(guideY)

            val invMask = colorY3
            Core.multiply(darkMask, NEG_ONE_SCALAR_1, invMask)
            Core.add(invMask, ONE_SCALAR_1, invMask)

            Core.multiply(light, darkMask, light)
            m.free(darkMask)

            Core.multiply(detailShaped, invMask, detailShaped)
            m.free(invMask)

            val finalY = light
            Core.add(light, detailShaped, finalY)
            m.free(detailShaped)

            val finalY3 = m.mat()
            Core.merge(listOf(finalY, finalY, finalY), finalY3)
            m.free(finalY)

            val result = m.mat()
            Core.multiply(hue, finalY3, result)
            m.free(hue)
            m.free(finalY3)
            Core.max(result, ZERO_SCALAR_3, result)
            Core.min(result, ONE_SCALAR_3, result)

            val out8 = m.mat()
            result.convertTo(out8, CvType.CV_8UC3, 255.0)
            m.free(result)

            val out = m.mat()
            Imgproc.cvtColor(out8, out, Imgproc.COLOR_RGB2RGBA)
            m.free(out8)

            val alpha = m.mat()
            Core.extractChannel(rgba, alpha, 3)
            Core.insertChannel(alpha, out, 3)
            m.free(alpha)

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(out, bitmap)
            bitmap
        }
    }

    /**
     * Estimates a clipping guard from a small probe (skipped automatically when [rgbMat] is already <= [PROBE_MAX_SIDE]),
     * then applies bounded smart saturation in a streamed row-band pass.
     */
    private fun applyOnePassSmartSaturation(
        m: Mats,
        rgbMat: Mat,
        requestedSaturation: Float,
        p: SmartSaturationParams,
    ) {
        val rows = rgbMat.rows()
        val cols = rgbMat.cols()
        if (rows <= 0 || cols <= 0) return

        val sat = requestedSaturation.coerceIn(0f, 2f)
        val baseFactor = if (sat <= 1f) sat else 1f + (sat - 1f) * p.boost
        val pageGuard = estimateGuardFromProbe(m, rgbMat, baseFactor, p)
        val effectiveBase = (baseFactor * pageGuard).coerceIn(0f, p.maxFactor)

        val bandRows = 64
        val bandBuf = FloatArray(cols * bandRows * 3)
        val invLumaSpan = 1f / (p.highlightEnd - p.highlightStart).coerceAtLeast(MIN_LUMA_SPAN)

        var y = 0
        while (y < rows) {
            val h = minOf(bandRows, rows - y)
            val count = cols * h * 3
            val sub = rgbMat.rowRange(y, y + h)
            sub.get(0, 0, bandBuf)

            var i = 0
            while (i < count) {
                val r = bandBuf[i]
                val g = bandBuf[i + 1]
                val b = bandBuf[i + 2]

                val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
                val chroma = (maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))).coerceIn(0f, 1f)

                val lumaT = ((yLuma - p.highlightStart) * invLumaSpan).coerceIn(0f, 1f)
                val lumaGuard = 1f - p.highlightStrength * (lumaT * lumaT * (3f - 2f * lumaT))
                val chromaGuard = 1f - p.colorfulGuard * chroma
                val shadowGuard = (1f - p.shadowGuard) + p.shadowGuard * (yLuma * 5f).coerceIn(0f, 1f)

                val pixelSat = (effectiveBase * lumaGuard * chromaGuard * shadowGuard).coerceIn(0f, p.maxFactor)

                bandBuf[i] = (yLuma + (r - yLuma) * pixelSat).coerceIn(0f, 1f)
                bandBuf[i + 1] = (yLuma + (g - yLuma) * pixelSat).coerceIn(0f, 1f)
                bandBuf[i + 2] = (yLuma + (b - yLuma) * pixelSat).coerceIn(0f, 1f)
                i += 3
            }

            if (h == bandRows) {
                sub.put(0, 0, bandBuf)
            } else {
                val tail = m.mat(h, cols, CvType.CV_32FC3)
                tail.put(0, 0, bandBuf.copyOfRange(0, count))
                tail.copyTo(sub)
                m.free(tail)
            }
            y += h
        }
    }

    private fun estimateGuardFromProbe(
        m: Mats,
        rgbMat: Mat,
        baseFactor: Float,
        p: SmartSaturationParams,
    ): Float {
        val srcW = rgbMat.cols()
        val srcH = rgbMat.rows()
        val maxSide = maxOf(srcW, srcH)
        if (maxSide <= PROBE_MAX_SIDE) return 1f

        val scale = PROBE_MAX_SIDE.toDouble() / maxSide.toDouble()
        val pw = maxOf(1, (srcW * scale).roundToInt())
        val ph = maxOf(1, (srcH * scale).roundToInt())

        val probe = m.mat()
        Imgproc.resize(rgbMat, probe, Size(pw.toDouble(), ph.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

        val buf = FloatArray(pw * ph * 3)
        probe.get(0, 0, buf)
        m.free(probe)

        val invLumaSpan = 1f / (p.highlightEnd - p.highlightStart).coerceAtLeast(MIN_LUMA_SPAN)
        var coloredCount = 0
        var nearClipCount = 0
        var i = 0
        val step = 6
        while (i + 2 < buf.size) {
            val r = buf[i]
            val g = buf[i + 1]
            val b = buf[i + 2]
            val yLuma = 0.299f * r + 0.587f * g + 0.114f * b
            val chroma = (maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b))).coerceIn(0f, 1f)

            val lumaT = ((yLuma - p.highlightStart) * invLumaSpan).coerceIn(0f, 1f)
            val lumaGuard = 1f - p.highlightStrength * (lumaT * lumaT * (3f - 2f * lumaT))
            val chromaGuard = 1f - p.colorfulGuard * chroma
            val shadowGuard = (1f - p.shadowGuard) + p.shadowGuard * (yLuma * 5f).coerceIn(0f, 1f)
            val pixelSat = (baseFactor * lumaGuard * chromaGuard * shadowGuard).coerceIn(0f, p.maxFactor)

            val nr = (yLuma + (r - yLuma) * pixelSat).coerceIn(0f, 1f)
            val ng = (yLuma + (g - yLuma) * pixelSat).coerceIn(0f, 1f)
            val nb = (yLuma + (b - yLuma) * pixelSat).coerceIn(0f, 1f)

            val isNearWhite = nr >= 0.96f && ng >= 0.96f && nb >= 0.96f
            val isNearBlack = nr <= 0.10f && ng <= 0.10f && nb <= 0.10f
            if (!isNearWhite && !isNearBlack) {
                coloredCount++
                if (nr >= 0.996f || ng >= 0.996f || nb >= 0.996f) {
                    nearClipCount++
                }
            }
            i += step
        }

        if (coloredCount == 0) return 1f
        val clipRatio = nearClipCount.toFloat() / coloredCount.toFloat()
        return if (clipRatio > p.clipTarget) {
            (p.clipTarget / clipRatio).coerceIn(p.guardFloor, 1f)
        } else {
            1f
        }
    }

    override fun close() {
        session.close()
    }

    private fun runModel(image: FloatArray, inferW: Int, inferH: Int, outValues: FloatArray) {
        val plane = inferW * inferH
        val tensors = ArrayList<OnnxTensor>(4)
        try {
            fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
                OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape).also { tensors.add(it) }

            val inputs = mapOf(
                INPUT_IMAGE to tensor(image, 1, 1, inferH.toLong(), inferW.toLong()),
                INPUT_SAM0 to tensor(guide?.level0 ?: zeroSam0!!, 1, 256, 64, 64),
                INPUT_SAM1 to tensor(guide?.level1 ?: zeroSam1!!, 1, 256, 32, 32),
                INPUT_WD14 to tensor(zeroWd14, 1, 1024),
            )
            session.run(inputs).use { result ->
                val output = result[0] as OnnxTensor
                val expected = longArrayOf(1, 3, inferH.toLong(), inferW.toLong())
                if (!output.info.shape.contentEquals(expected)) {
                    logcat(LogPriority.ERROR) {
                        "MangaColorizer: unexpected output shape (got ${output.info.shape.joinToString()}, expected ${expected.joinToString()})"
                    }
                }
                require(output.info.shape.contentEquals(expected)) {
                    "Unexpected model output shape: ${output.info.shape.joinToString()}"
                }
                val buf = output.floatBuffer
                buf.rewind()
                buf.get(outValues, 0, 3 * plane)
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "MangaColorizer: failed to run model at ${inferW}x${inferH}" }
            throw e
        } finally {
            tensors.forEach { it.close() }
        }
    }

    private fun luma(m: Mats, rgb: Mat, dst: Mat) {
        val kernel = m.mat(1, 3, CvType.CV_32F)
        kernel.put(0, 0, lumaWeights)
        Core.transform(rgb, dst, kernel)
        m.free(kernel)
    }

    internal fun toMat(bitmap: Bitmap, destination: Mat) {
        val argb = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            Utils.bitmapToMat(argb, destination)
        } finally {
            if (argb !== bitmap) argb.recycle()
        }
    }

    internal class Mats : Closeable {
        private val owned = ArrayList<Mat>(32)

        fun mat(): Mat = Mat().also { owned.add(it) }

        fun mat(rows: Int, cols: Int, type: Int): Mat = Mat(rows, cols, type).also { owned.add(it) }

        fun free(mat: Mat) {
            if (owned.remove(mat)) {
                mat.release()
            }
        }

        override fun close() {
            for (i in owned.indices) {
                owned[i].release()
            }
            owned.clear()
        }
    }

    companion object {
        const val MIN_SIDE = 512
        const val MAX_SIDE = 768
        const val STRIDE = 64
        private const val PRE_REDUCE_FACTOR = 2

        private const val MIN_LUMA_SPAN = 0.01f
        private const val PROBE_MAX_SIDE = 128

        fun computeInferenceSize(srcWidth: Int, srcHeight: Int, dynamic: Boolean = true): Pair<Int, Int> {
            if (!dynamic || srcWidth <= 0 || srcHeight <= 0) {
                return MIN_SIDE to MIN_SIDE
            }
            val aspect = srcWidth.toDouble() / srcHeight.toDouble()
            var targetW: Double
            var targetH: Double

            if (aspect >= 1.0) {
                targetH = MIN_SIDE.toDouble()
                targetW = targetH * aspect
                if (targetW > MAX_SIDE) {
                    targetW = MAX_SIDE.toDouble()
                    targetH = targetW / aspect
                }
            } else {
                targetW = MIN_SIDE.toDouble()
                targetH = targetW / aspect
                if (targetH > MAX_SIDE) {
                    targetH = MAX_SIDE.toDouble()
                    targetW = targetH * aspect
                }
            }

            val snappedW = ((targetW / STRIDE).roundToInt() * STRIDE).coerceIn(MIN_SIDE, MAX_SIDE)
            val snappedH = ((targetH / STRIDE).roundToInt() * STRIDE).coerceIn(MIN_SIDE, MAX_SIDE)
            return snappedW to snappedH
        }

        private const val INPUT_IMAGE = "L_bw"
        private const val INPUT_SAM0 = "sam_level0"
        private const val INPUT_SAM1 = "sam_level1"
        private const val INPUT_WD14 = "wd14_embedding"
        private const val OUTPUT_RGB = "rgb_pred"

        private const val LIGHT_RADIUS = 16
        private const val LIGHT_FLOOR = 0.1
        private const val Y_EPS = 1e-3

        val BLUR_KERNEL_SIZE = Size(2.0 * LIGHT_RADIUS + 1.0, 2.0 * LIGHT_RADIUS + 1.0)
        val ZERO_SCALAR_1 = Scalar(0.0)
        val ONE_SCALAR_1 = Scalar(1.0)
        val NEG_ONE_SCALAR_1 = Scalar(-1.0)
        val LIGHT_FLOOR_SCALAR_1 = Scalar(LIGHT_FLOOR)
        val Y_EPS_SCALAR_1 = Scalar(Y_EPS)
        val ZERO_SCALAR_3 = Scalar(0.0, 0.0, 0.0)
        val ONE_SCALAR_3 = Scalar(1.0, 1.0, 1.0)

        /** Below 1.0 softens the original page's detail so it cannot overpower the printed color. */
        const val DETAIL_STRENGTH = 0.99
    }
}
