package eu.kanade.tachiyomi.ui.reader.colorize

import android.graphics.Bitmap
import android.os.SystemClock
import logcat.LogPriority
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import tachiyomi.core.common.util.system.logcat

/**
 * Paints a low-resolution color prediction ([MangaColorizer.Chroma]) on the full-size page.
 * Shared by every colorizer model: the model only decides the colors, this keeps the page's own lines.
 */
internal object ChromaRenderer {

    private val lumaWeights = floatArrayOf(0.299f, 0.587f, 0.114f)

    private inline fun <T> measureStep(name: String, block: () -> T): T {
        val startMs = SystemClock.elapsedRealtime()
        return try {
            block()
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            logcat(LogPriority.DEBUG) { "[Perf] ChromaRenderer.$name took ${elapsedMs}ms" }
        }
    }

    /**
     * Builds the colored page while reducing low-resolution upscaled lighting blur on text and sharp lines.
     * Alpha is preserved.
     */
    fun render(input: Bitmap, chroma: MangaColorizer.Chroma, intensity: Float = 1f): Bitmap {
        require(intensity in 0f..1.2f) { "intensity must be within 0..1.2" }
        return measureStep("render(${input.width}x${input.height}, chroma=${chroma.width}x${chroma.height}, intensity=$intensity)") {
            MangaColorizer.Mats().use { m ->
                val rgba = m.mat()
                toMat(input, rgba)
                renderFromRgba(m, rgba, input.width, input.height, chroma, intensity)
            }
        }
    }

    internal fun renderFromRgba(
        m: MangaColorizer.Mats,
        rgba: Mat,
        width: Int,
        height: Int,
        chroma: MangaColorizer.Chroma,
        intensity: Float = 1f,
    ): Bitmap {
        require(intensity in 0f..1.2f) { "intensity must be within 0..1.2" }
        require(chroma.width > 0 && chroma.height > 0 && chroma.rgb.size == chroma.width * chroma.height * 3) {
            "Invalid chroma dimensions ${chroma.width}x${chroma.height} for buffer size ${chroma.rgb.size}"
        }
        return measureStep("renderFromRgba(${width}x${height}, chroma=${chroma.width}x${chroma.height}, intensity=$intensity)") {
            val fullSize = Size(width.toDouble(), height.toDouble())

            // Original luminance (Rec.601), full size, computed directly from RGBA without extra RGB8 copy.
            val rgb = m.mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            rgb.convertTo(rgb, CvType.CV_32FC3, 1.0 / 255.0)

            val guideY = m.mat()
            luma(m, rgb, guideY)

            // Model color and luminance at dynamic model resolution (rows = height, cols = width).
            val modelRgb = m.mat(chroma.height, chroma.width, CvType.CV_32FC3)
            modelRgb.put(0, 0, chroma.rgb)
            val modelY = m.mat()
            luma(m, modelRgb, modelY)

            // Upscale model color and luminance directly to page size.
            val fullRgb = m.mat()
            Imgproc.resize(modelRgb, fullRgb, fullSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
            m.free(modelRgb)

            val fullY = m.mat()
            Imgproc.resize(modelY, fullY, fullSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
            m.free(modelY)

            // Saturation: scale chroma around upscaled model luminance, before normalizing.
            val colorY3 = m.mat()
            Core.merge(listOf(fullY, fullY, fullY), colorY3)

            val satColor = m.mat()
            Core.subtract(fullRgb, colorY3, satColor)
            m.free(fullRgb)

            val intensityScalar = Scalar(intensity.toDouble(), intensity.toDouble(), intensity.toDouble())
            Core.multiply(satColor, intensityScalar, satColor)
            Core.add(satColor, colorY3, satColor)
            Core.max(satColor, MangaColorizer.ZERO_SCALAR_3, satColor)
            Core.min(satColor, MangaColorizer.ONE_SCALAR_3, satColor)

            // Normalize to luminance 1 so only the hue/saturation remains.
            val satY = m.mat()
            luma(m, satColor, satY)
            Core.max(satY, MangaColorizer.Y_EPS_SCALAR_1, satY)

            val satY3 = m.mat()
            Core.merge(listOf(satY, satY, satY), satY3)
            m.free(satY)

            val hue = rgb // Reuse `rgb` Mat for normalized hue.
            Core.divide(satColor, satY3, hue)
            m.free(satColor)
            m.free(satY3)

            // 2. Model lighting (upscaled from model inference resolution).
            val light = fullY // Reuse `fullY` Mat for model lighting.
            Core.max(light, MangaColorizer.LIGHT_FLOOR_SCALAR_1, light)

            // 3. Detail ratio from original luminance vs local blur.
            val lowGuide = m.mat()
            Imgproc.blur(guideY, lowGuide, MangaColorizer.BLUR_KERNEL_SIZE)
            Core.max(lowGuide, MangaColorizer.LIGHT_FLOOR_SCALAR_1, lowGuide)

            val detail = m.mat()
            Core.divide(guideY, lowGuide, detail)
            m.free(lowGuide)

            Core.min(detail, MangaColorizer.ONE_SCALAR_1, detail)
            Core.max(detail, MangaColorizer.ZERO_SCALAR_1, detail)

            val detailShaped = m.mat()
            Core.pow(detail, MangaColorizer.DETAIL_STRENGTH.toDouble(), detailShaped)
            m.free(detail)

            // 4. Weight model lighting by original luminance guideY so dark text/strokes
            //    are not blurred by low-res upscaled `light`.
            val darkMask = m.mat()
            Core.min(guideY, MangaColorizer.ONE_SCALAR_1, darkMask)
            Core.max(darkMask, MangaColorizer.ZERO_SCALAR_1, darkMask)

            // lightWithDetail = light * detailShaped (reusing `light` buffer)
            Core.multiply(light, detailShaped, light)

            // sharpGuideWithDetail = guideY * detailShaped (reusing `detailShaped` buffer)
            Core.multiply(guideY, detailShaped, detailShaped)
            m.free(guideY)

            // invMask = 1.0 - darkMask (reusing `colorY3` buffer)
            val invMask = colorY3
            Core.multiply(darkMask, MangaColorizer.NEG_ONE_SCALAR_1, invMask)
            Core.add(invMask, MangaColorizer.ONE_SCALAR_1, invMask)

            // partLight = light * darkMask (reusing `light` buffer)
            Core.multiply(light, darkMask, light)
            m.free(darkMask)

            // partSharp = sharpGuideWithDetail * invMask (reusing `detailShaped` buffer)
            Core.multiply(detailShaped, invMask, detailShaped)
            m.free(invMask)

            // finalY = partLight + partSharp (reusing `light` buffer)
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
            Core.max(result, MangaColorizer.ZERO_SCALAR_3, result)
            Core.min(result, MangaColorizer.ONE_SCALAR_3, result)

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

    /** Rec.601 luminance: 0.299R + 0.587G + 0.114B. Input CV_32FC3, output CV_32FC1. */
    private fun luma(m: MangaColorizer.Mats, rgb: Mat, dst: Mat) {
        val kernel = m.mat(1, 3, CvType.CV_32F)
        kernel.put(0, 0, lumaWeights)
        Core.transform(rgb, dst, kernel)
        m.free(kernel)
    }

    fun toMat(bitmap: Bitmap, destination: Mat) {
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
}
