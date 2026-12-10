package eu.kanade.tachiyomi.ui.reader.colorize

import android.graphics.Bitmap
import java.io.Closeable

/** Which colorizer model the user picked. Saved by name in the preferences. */
enum class ColorizeModelType {
    MANGA_LIGHT,
    COLORUNET,
    ;

    companion object {
        fun fromName(name: String?): ColorizeModelType =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: MANGA_LIGHT
    }
}

/**
 * A model that predicts the colors of a page at low resolution ([predict]) and then paints them
 * on the full-size page ([render]). Both models share the same second step.
 */
interface ColorEngine : Closeable {
    fun predict(input: Bitmap): MangaColorizer.Chroma

    fun render(input: Bitmap, chroma: MangaColorizer.Chroma, intensity: Float): Bitmap

    /**
     * Colors the page at its full resolution in one pass (no small prediction, no [render]): slower and
     * heavier, but exactly what the model's own pipeline gives. Null when the model cannot do it.
     */
    fun colorizeDirect(input: Bitmap): Bitmap? = null
}
