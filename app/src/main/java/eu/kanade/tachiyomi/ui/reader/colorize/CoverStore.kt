package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat

/**
 * The cover (colored reference page) of each manga, for the ColorUNet model.
 *
 * A cover is encoded once into 64 color tokens (64 KB) with the cover encoder; the picture itself is not kept.
 * It is set by the user ([setCover], manual) or found while reading ([maybeAuto]: a colored page taller than wide).
 * A cover set by the user is never replaced by an automatic one.
 */
object CoverStore {

    enum class State { NONE, AUTO, MANUAL }

    private const val DIR = "colorizer/covers"
    private const val ENCODER_FILE = "colorunet_ref_encoder.onnx"
    private const val REF_COLORIZER_FILE = "colorunet_ref_colorizer.onnx"
    private const val NULL_TOKENS_FILE = "colorunet_null_tokens.bin"
    const val NULL_TOKENS_BYTES = 64L * 256 * 4
    private const val REF_SIDE = 256
    private const val FLAG_MANUAL = 1
    private const val HEADER_BYTES = 2 * 4

    /** Changes whenever a cover is set or removed; part of the "already prefetched" signature. */
    @Volatile
    var version: Long = 0L
        private set

    /** Bytes of the page the reader is showing now, set by the reader; used by "use current page as cover". */
    @Volatile
    var currentPageBytes: (() -> ByteArray?)? = null

    private val autoMutex = Mutex()
    private val memory = ConcurrentHashMap<Long, Pair<Long, CoverTokens>>()

    fun encoderFile(context: Context): File = File(File(context.filesDir, "colorizer"), ENCODER_FILE)

    fun refColorizerFile(context: Context): File = File(File(context.filesDir, "colorizer"), REF_COLORIZER_FILE)

    fun nullTokensFile(context: Context): File = File(File(context.filesDir, "colorizer"), NULL_TOKENS_FILE)

    @Volatile
    private var nullTokensCache: Pair<Long, CoverTokens>? = null

    /**
     * The model's "no cover" tokens with brake 1: this is how the cover colorizer must run when a manga has no cover
     * (it turns on the model's purple/cool-tint fix). Null when the file is missing.
     */
    private fun nullTokens(context: Context): CoverTokens? {
        val f = nullTokensFile(context)
        if (f.length() != NULL_TOKENS_BYTES) return null
        val stamp = f.lastModified()
        nullTokensCache?.let { if (it.first == stamp) return it.second }
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        val tokens = FloatArray(CoverTokens.TOKEN_COUNT * CoverTokens.TOKEN_DIM)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(tokens)
        return CoverTokens(tokens, 1f).also { nullTokensCache = stamp to it }
    }

    /** Both files needed for covers are installed. */
    fun filesReady(context: Context): Boolean =
        encoderFile(context).length() > 0 && refColorizerFile(context).length() > 0

    private fun file(context: Context, mangaId: Long) = File(File(context.filesDir, DIR), "$mangaId.cover")

    fun state(context: Context, mangaId: Long): State {
        if (mangaId < 0) return State.NONE
        val f = file(context, mangaId)
        if (!f.isFile || f.length() <= HEADER_BYTES) return State.NONE
        val flags = runCatching { f.inputStream().use { s -> ByteArray(4).also { s.read(it) } } }.getOrNull()
            ?: return State.NONE
        val value = ByteBuffer.wrap(flags).order(ByteOrder.LITTLE_ENDIAN).int
        return if (value and FLAG_MANUAL != 0) State.MANUAL else State.AUTO
    }

    /** The cover to colorize with, or null when this manga has none or the cover files are not installed. */
    fun active(context: Context, mangaId: Long): CoverTokens? {
        if (refColorizerFile(context).length() == 0L) return null
        if (mangaId >= 0 && AiConfig.colorizeUseCover) {
            load(context, mangaId)?.let { cover ->
                // brake 0 switches the blue/purple fix off; optionally keep it on whatever the cover says
                return if (AiConfig.colorizeForceFix && cover.brake < 1f) CoverTokens(cover.tokens, 1f) else cover
            }
        }
        return nullTokens(context)
    }

    /** Short text for cache names: changes when the cover changes. Empty when no cover is in use. */
    fun stamp(context: Context, mangaId: Long): String {
        if (refColorizerFile(context).length() == 0L) return "_nc"
        if (mangaId >= 0 && AiConfig.colorizeUseCover) {
            val f = file(context, mangaId)
            if (f.isFile) return "_cv${f.lastModified()}"
        }
        return if (nullTokensFile(context).length() == NULL_TOKENS_BYTES) "_nt" else "_nc"
    }

    private fun load(context: Context, mangaId: Long): CoverTokens? {
        val f = file(context, mangaId)
        if (!f.isFile) return null
        val stamp = f.lastModified()
        memory[mangaId]?.let { if (it.first == stamp) return it.second }
        val expected = HEADER_BYTES + CoverTokens.TOKEN_COUNT * CoverTokens.TOKEN_DIM * 4
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        if (bytes.size != expected) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int // flags
        val brake = buffer.float
        val tokens = FloatArray(CoverTokens.TOKEN_COUNT * CoverTokens.TOKEN_DIM)
        buffer.asFloatBuffer().get(tokens)
        val cover = CoverTokens(tokens, brake)
        memory[mangaId] = stamp to cover
        return cover
    }

    fun remove(context: Context, mangaId: Long) {
        file(context, mangaId).delete()
        memory.remove(mangaId)
        version++
    }

    /**
     * Encodes [pageBytes] and keeps it as the cover of [mangaId].
     * @throws IOException when the cover files are not installed or the picture cannot be read
     */
    suspend fun setCover(context: Context, mangaId: Long, pageBytes: ByteArray, manual: Boolean) {
        if (mangaId < 0) throw IOException("No manga is open")
        if (!filesReady(context)) throw IOException("The cover files are not installed")
        withIOContext {
            val bitmap = BitmapFactory.decodeByteArray(pageBytes, 0, pageBytes.size)
                ?: throw IOException("Cannot read this page")
            try {
                save(context, mangaId, encode(context, bitmap), manual)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /**
     * While reading: a colored page taller than wide becomes the cover when the manga has none yet.
     * Called with pages that are not black and white; never throws.
     */
    suspend fun maybeAuto(context: Context, mangaId: Long, page: Bitmap) {
        if (mangaId < 0 || page.height <= page.width) return
        if (AiConfig.colorizeModelType != ColorizeModelType.COLORUNET || !AiConfig.colorizeAutoCover) return
        if (!AiConfig.colorizeUseCover) return
        if (!filesReady(context) || state(context, mangaId) != State.NONE) return
        autoMutex.withLock {
            if (state(context, mangaId) != State.NONE) return
            try {
                save(context, mangaId, encode(context, page), manual = false)
                logcat(LogPriority.DEBUG) { "[Cover] automatic cover set for manga $mangaId" }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logcat(LogPriority.ERROR, e) { "[Cover] automatic cover failed" }
            }
        }
    }

    private fun save(context: Context, mangaId: Long, cover: CoverTokens, manual: Boolean) {
        val f = file(context, mangaId)
        f.parentFile?.mkdirs()
        val buffer = ByteBuffer.allocate(HEADER_BYTES + cover.tokens.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(if (manual) FLAG_MANUAL else 0)
        buffer.putFloat(cover.brake)
        buffer.asFloatBuffer().put(cover.tokens)
        val temp = File(f.parentFile, "${f.name}.${System.nanoTime()}.tmp")
        temp.writeBytes(buffer.array())
        if (!temp.renameTo(f)) {
            temp.copyTo(f, overwrite = true)
            temp.delete()
        }
        memory.remove(mangaId)
        version++
    }

    /** The cover, stretched to a square (as the model expects), through the cover encoder. */
    private fun encode(context: Context, bitmap: Bitmap): CoverTokens {
        check(OpenCVLoader.initLocal()) { "OpenCV native library failed to load" }
        val planar = MangaColorizer.Mats().use { m ->
            val rgba = m.mat()
            ChromaRenderer.toMat(bitmap, rgba)
            val rgb = m.mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            val small = m.mat()
            Imgproc.resize(rgb, small, Size(REF_SIDE.toDouble(), REF_SIDE.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            small.convertTo(small, CvType.CV_32FC3, 1.0 / 255.0)
            val interleaved = FloatArray(REF_SIDE * REF_SIDE * 3)
            small.get(0, 0, interleaved)
            val plane = REF_SIDE * REF_SIDE
            val out = FloatArray(3 * plane)
            for (i in 0 until plane) {
                out[i] = interleaved[3 * i]
                out[plane + i] = interleaved[3 * i + 1]
                out[2 * plane + i] = interleaved[3 * i + 2]
            }
            out
        }
        val env = OrtEnvironment.getEnvironment()
        return OrtSessions.create(env, encoderFile(context).absolutePath, Acceleration.CPU, AiConfig.aiThreads).use { session ->
            OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(planar),
                longArrayOf(1, 3, REF_SIDE.toLong(), REF_SIDE.toLong()),
            ).use { input ->
                session.run(mapOf("ref" to input)).use { result ->
                    val tokensTensor = result.get("tokens").get() as OnnxTensor
                    val brakeTensor = result.get("brake").get() as OnnxTensor
                    val tokens = FloatArray(CoverTokens.TOKEN_COUNT * CoverTokens.TOKEN_DIM)
                    tokensTensor.floatBuffer.also { it.rewind() }.get(tokens)
                    val brake = brakeTensor.floatBuffer.also { it.rewind() }.get(0)
                    CoverTokens(tokens, brake.coerceIn(0f, 1f))
                }
            }
        }
    }

    /** Opens the file only to check that it is the cover encoder; throws if it is not. */
    fun validateEncoder(file: File) {
        val env = OrtEnvironment.getEnvironment()
        OrtSessions.create(env, file.absolutePath, Acceleration.CPU, 0).use { session ->
            check(session.inputNames == setOf("ref") && session.outputNames == setOf("tokens", "brake")) {
                "Not a cover encoder: inputs=${session.inputNames}, outputs=${session.outputNames}"
            }
        }
    }
}
