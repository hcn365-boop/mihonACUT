package eu.kanade.tachiyomi.ui.reader.colorize

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small text log for the ColorUNet colorizer, kept in a file you can open and send:
 * Android/data/<app>/files/colorunet_debug.txt
 * Never throws; starts over when it grows past 256 KB.
 */
object ColorDebugLog {

    @Volatile
    private var file: File? = null

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        file = File(dir, "colorunet_debug.txt")
        write("---- start: ${Build.MANUFACTURER} ${Build.MODEL}, android ${Build.VERSION.SDK_INT}")
    }

    fun write(line: String) {
        val f = file ?: return
        try {
            if (f.length() > 256 * 1024) f.delete()
            f.appendText("${timeFormat.format(Date())}  $line\n")
        } catch (_: Throwable) {
        }
    }
}
