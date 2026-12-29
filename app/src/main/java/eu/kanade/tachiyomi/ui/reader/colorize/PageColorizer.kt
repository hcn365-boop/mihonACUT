package eu.kanade.tachiyomi.ui.reader.colorize

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PorterDuff
import android.os.Build
import android.os.SystemClock
import eu.kanade.translation.ChapterTranslationFile
import eu.kanade.translation.MangaTranslationContext
import eu.kanade.translation.PageTranslationRenderer
import eu.kanade.translation.PageTranslationService
import eu.kanade.translation.PipelineTrace
import eu.kanade.translation.TranslationStore
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.translator.TranslatorSettings
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat

/**
 * Pipeline order:
 * 1. Upscale/shrink (uncolored) -> 2. OCR & Translate (parallel, does not block colorization) -> 3. Colorize,
 * then draw translated text once colorization finishes (awaiting translation only if still running).
 */
object PageColorizer {

    sealed interface DisplayResult {
        class DirectBitmap(val bitmap: Bitmap) : DisplayResult
        class Source(val source: BufferedSource) : DisplayResult
    }

    private const val MODEL_DIR = "colorizer"
    private const val COLORIZER_FILE = "v6_generator.onnx"
    private const val UPSCALER_FILE = "anime4k_acnet.onnx"
    private const val CHROMA_CACHE_DIR = "colorizer_cache"
    private const val PAGE_CACHE_DIR = "ai_pages"

    private const val CHROMA_HEADER_BYTES = 2 * Int.SIZE_BYTES
    private const val MAX_CHROMA_CACHE_BYTES = 256L * 1024 * 1024
    private const val JPEG_QUALITY = 95


        /**
     * When the setting "read the text from the original image" is on, pages whose short side is at least this
     * many pixels are read right away from the original, while the image steps run. Smaller pages wait for the
     * enlarged image, which reads better. With the setting off, the text is always read from the image the
     * image steps made (enlarged / colorized).
     */

    private const val EARLY_OCR_MIN_SHORT_SIDE = 900

    /** What the screentone step needs per pixel of the page: the page, its answer and the work buffers. */
    private const val DESCREEN_BYTES_PER_PIXEL = 8L

    private const val DEFAULT_COLORIZE_FILTER_RED = 255
    private const val DEFAULT_COLORIZE_FILTER_GREEN = 255
    private const val DEFAULT_COLORIZE_FILTER_BLUE = 255

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val upscaleMutex = Mutex()
    private val colorizeMutex = Mutex()
    private val prefetchChromaMutex = Mutex()

    private val prefetchInFlight = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private class EngineManager<T : Closeable>(private val maxEntries: Int = 2) {
        private val sessions = object : LinkedHashMap<String, T>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>): Boolean {
                if (size > maxEntries) {
                    try {
                        eldest.value.close()
                    } catch (_: Throwable) {}
                    return true
                }
                return false
            }
        }

        fun getOrPut(key: String, factory: () -> T): T {
            synchronized(sessions) {
                sessions[key]?.let { return it }
                val instance = factory()
                sessions[key] = instance
                while (sessions.size > maxEntries) {
                    val iterator = sessions.entries.iterator()
                    if (iterator.hasNext()) {
                        val entry = iterator.next()
                        try {
                            entry.value.close()
                        } catch (_: Throwable) {}
                        iterator.remove()
                    }
                }
                return instance
            }
        }

        fun reset() {
            synchronized(sessions) {
                sessions.values.forEach {
                    try {
                        it.close()
                    } catch (_: Throwable) {}
                }
                sessions.clear()
            }
        }
    }

    private val colorizerManager = EngineManager<MangaColorizer>(maxEntries = 1)
    private val upscalerManager = EngineManager<PageUpscaler>(maxEntries = 1)
    private val acnetManager = EngineManager<Anime4kUpscaler>(maxEntries = 1)
    private val descreenManager = EngineManager<DescreentoneModel>(maxEntries = 1)

    fun modelFile(context: Context): File = File(File(context.filesDir, MODEL_DIR), COLORIZER_FILE)

    fun upscalerModelFile(context: Context): File = File(File(context.filesDir, MODEL_DIR), UPSCALER_FILE)

    private fun samActive(context: Context): Boolean = AiConfig.colorizeUseSam

    fun isModelInstalled(context: Context): Boolean = modelFile(context).length() > 0

    private fun acnetReady(context: Context): Boolean {
        if (upscalerModelFile(context).length() > 0L) return true
        val cached = File(context.cacheDir, UPSCALER_FILE)
        if (cached.exists() && cached.length() > 0L) return true
        return try {
            context.assets.open("anime4k/$UPSCALER_FILE").use { true }
        } catch (_: Throwable) {
            false
        }
    }

    fun releaseEngines() {
        logcat(LogPriority.DEBUG) { "[Perf] Releasing AI engines" }
        colorizerManager.reset()
        upscalerManager.reset()
        acnetManager.reset()
        descreenManager.reset()
    }

    suspend fun colorize(context: Context, source: BufferedSource, intensity: Float): BufferedSource =
        process(context, source)

    suspend fun process(context: Context, source: BufferedSource): BufferedSource {
        return try {
            run(context.applicationContext, source, display = true)?.source ?: source
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            source
        }
    }

    suspend fun processForDisplay(
        context: Context,
        source: BufferedSource,
        allowDirectBitmap: Boolean = true,
    ): DisplayResult {
        return try {
            val outcome = run(context.applicationContext, source, display = true)
            val result = outcome?.displayResult
            if (outcome != null && result is DisplayResult.DirectBitmap && !allowDirectBitmap) {
                val encoded = outcome.source
                if (!result.bitmap.isRecycled) result.bitmap.recycle()
                DisplayResult.Source(encoded ?: source)
            } else {
                result ?: DisplayResult.Source(source)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            DisplayResult.Source(source)
        }
    }

    suspend fun processToBytes(context: Context, source: BufferedSource): ByteArray? {
        val result = run(context.applicationContext, source, display = true) ?: return null
        return result.source?.readByteArray()
    }

    suspend fun processImagesToBytes(context: Context, source: BufferedSource): ByteArray? {
        val result = run(context.applicationContext, source, display = false, translate = false) ?: return null
        return result.source?.readByteArray()
    }

    fun contentHash(bytes: ByteArray): String = hash(bytes)

    suspend fun prefetch(context: Context, source: BufferedSource, full: Boolean, translate: Boolean = false) {
        try {
            val app = context.applicationContext
            logcat(LogPriority.DEBUG) { "[Perf] START -> prefetch(full=$full, translate=$translate)" }
            val startMs = SystemClock.elapsedRealtime()
            if (full) run(app, source, display = false, translate = translate) else warmChroma(app, source)
            logcat(LogPriority.DEBUG) { "[Perf] END   -> prefetch(full=$full) took ${SystemClock.elapsedRealtime() - startMs}ms" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
        }
    }

    private inline fun <T> logStep(name: String, block: () -> T): T {
        val startMs = SystemClock.elapsedRealtime()
        logcat(LogPriority.DEBUG) { "[Perf] START -> $name" }
        return try {
            block()
        } finally {
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            logcat(LogPriority.DEBUG) { "[Perf] END   -> $name (${elapsedMs}ms)" }
            PipelineTrace.event("colorize $name ${elapsedMs}ms")
        }
    }

    private class RunOutcome(
        val displayResult: DisplayResult?,
        val retainedBitmap: Bitmap? = null,
    ) {
        val source: BufferedSource?
            get() = when (val r = displayResult) {
                is DisplayResult.Source -> r.source
                is DisplayResult.DirectBitmap -> Buffer().write(encode(r.bitmap, r.bitmap.hasAlpha()))
                null -> null
            }
    }

    private suspend fun run(
        context: Context,
        source: BufferedSource,
        display: Boolean,
        translate: Boolean = true,
    ): RunOutcome? = coroutineScope {
        val totalStartMs = SystemClock.elapsedRealtime()
        logcat(LogPriority.DEBUG) { "[Perf] START -> PageColorizer.run(display=$display, translate=$translate)" }

        var flightKey: String? = null
        var flight: CompletableDeferred<Unit>? = null

        try {
            if (display && !AiConfig.isPost && AiConfig.usePostProcessed() && PostProcessStore.maybeHasResults) {
                val original = logStep("postProcess.readBytes") { source.peek().readByteArray() }
                val originalHash = logStep("postProcess.hash") { hash(original) }
                PostProcessStore.lookup(context, originalHash)?.let { found ->
                    logcat(LogPriority.DEBUG) { "[Perf] CACHE HIT -> PostProcessStore(hash=$originalHash)" }
                    val composed = logStep("postProcess.compose(hash=$originalHash)") {
                        PostRead.compose(context, originalHash, original, found)
                    }
                    return@coroutineScope RunOutcome(composed)
                }
            }

            val colorModel = modelFile(context)
            val intensity = AiConfig.colorizeIntensity
            val wantColor = AiConfig.colorizeEnabled && intensity > 0f && colorModel.length() > 0
            val wantUpscale = AiConfig.upscaleEnabled && upscaleReady(context)
            val wantFinal = AiConfig.upscaleFinalPassEnabled && acnetReady(context)
            val translation = if (translate) AiConfig.translation else null
            val wantShrink = AiConfig.normalizeSide > 0
            val wantDescreen = descreenReady(context)
            if (!wantColor && !wantUpscale && !wantShrink && !wantFinal && !wantDescreen && translation == null) {
                logcat(LogPriority.DEBUG) { "[Perf] SKIP -> No AI/translation operations enabled" }
                return@coroutineScope null
            }
            if (ImageUtil.isAnimatedAndSupported(source)) {
                logcat(LogPriority.DEBUG) { "[Perf] SKIP -> Animated image not supported" }
                return@coroutineScope null
            }

            val bytes = logStep("readSourceBytes") { source.peek().readByteArray() }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            logStep("decodeBounds") {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                logcat(LogPriority.DEBUG) { "[Perf] SKIP -> Invalid image dimensions (${bounds.outWidth}x${bounds.outHeight})" }
                return@coroutineScope null
            }
            val pixels = bounds.outWidth.toLong() * bounds.outHeight

            val doColor = wantColor && pixels <= AiConfig.colorizeMaxPixels
            val shortSide = minOf(bounds.outWidth, bounds.outHeight)
            // The page is shrunk once. When both the shrink step and the screentone step want it smaller, the one
            // that makes it smaller wins, so it is never shrunk twice.
            val normalize = AiConfig.normalizeSide
            val descreenSide = if (wantDescreen && AiConfig.descreenShrinkPercent > 0) {
                (shortSide * (100 - AiConfig.descreenShrinkPercent) / 100.0).roundToInt().coerceAtLeast(1)
            } else {
                0
            }
            val shrinkTarget = listOf(normalize, descreenSide).filter { it in 1 until shortSide }.minOrNull() ?: 0
            val upscaleInputPixels = if (shrinkTarget > 0) {
                val ratio = shrinkTarget.toDouble() / shortSide
                (pixels * ratio * ratio).toLong()
            } else {
                pixels
            }
            val doUpscale = wantUpscale && upscaleInputPixels <= AiConfig.upscaleMaxPixels
            val doShrink = shrinkTarget > 0
            val doDescreen = wantDescreen && upscaleInputPixels * DESCREEN_BYTES_PER_PIXEL <= AiConfig.memoryBudgetBytes
            val translationConfig = translation?.takeIf { pixels <= AiConfig.colorizeMaxPixels }
            if (!doColor && !doUpscale && !doShrink && !doDescreen && !wantFinal && translationConfig == null) {
                logcat(LogPriority.DEBUG) { "[Perf] SKIP -> Image exceeds pixel limits for enabled operations (${bounds.outWidth}x${bounds.outHeight})" }
                return@coroutineScope null
            }

            val imageHash = logStep("hashImage") { hash(bytes) }
            if (translationConfig != null) ChapterTranslationFile.noteSeen(imageHash)
            val shrinkSide = if (doShrink) shrinkTarget else 0
            val baseName = baseName(
                context,
                imageHash,
                if (doColor) intensity else -1f,
                doUpscale,
                shrinkSide,
                colorModel,
                samActive(context),
                doDescreen,
            )
            val effective = translationConfig?.effectiveSettings()
            val finalName = translationConfig?.let { config ->
                val s = effective!!
                val key = TranslationStore.key(
                    s.from.name,
                    s.to.name,
                    s.engine.name,
                    s.model,
                    config.ocrMode.name,
                    config.font.name,
                    config.filter.signature,
                    config.wordFitOptions().signature,
                    config.ocrSignature(),
                    AiConfig.forceTranslate(MangaTranslationContext.mangaId).toString(),
                )
                "${baseName}_T$key"
            }

            val flightId = finalName ?: baseName
            if (display) {
                prefetchInFlight[flightId]?.let { pending ->
                    logStep("waitPrefetch(hash=$imageHash)") { pending.await() }
                }
            } else {
                val mine = CompletableDeferred<Unit>()
                if (prefetchInFlight.putIfAbsent(flightId, mine) == null) {
                    flightKey = flightId
                    flight = mine
                }
            }

            if (display && finalName != null) {
                val cached = logStep("readCachedPage(name=$finalName)") {
                    readCachedPage(cacheFile(context, finalName))
                }
                if (cached != null) {
                    logcat(LogPriority.DEBUG) { "[Perf] CACHE HIT -> finalPage(name=$finalName)" }
                    return@coroutineScope RunOutcome(DisplayResult.Source(cached))
                }
            }

            val imageStageChanged = doColor || doUpscale || doShrink || doDescreen || wantFinal
            val stageFile = cacheFile(context, baseName)
            val stageBytes: ByteArray? = if (imageStageChanged) {
                logStep("0.readStageCache(name=$baseName)") { readStageBytes(stageFile) }
            } else {
                null
            }
            if (stageBytes != null && translationConfig == null) {
                logcat(LogPriority.DEBUG) { "[Perf] CACHE HIT -> imageStage(name=$baseName)" }
                return@coroutineScope RunOutcome(DisplayResult.Source(Buffer().write(stageBytes)))
            }
            val stageBitmap: Bitmap? = if (stageBytes != null) {
                logStep("0b.decodeStage(name=$baseName)") { decode(stageBytes) }
            } else {
                null
            }

            if (display && imageStageChanged && stageBitmap == null &&
                prefetchInFlight.isNotEmpty() && !prefetchInFlight.containsKey(flightId)
            ) {
                AiPrefetcher.cancelRunning()
            }

            val ocrOnOriginal = translationConfig != null && translationConfig.ocrOnOriginal &&
                shortSide >= EARLY_OCR_MIN_SHORT_SIDE
            var translationDeferred: Deferred<PageTranslation?>? = null
            var enqueueTask: Deferred<Unit>? = null
            if (translationConfig != null && effective != null && ocrOnOriginal) {
                if (display) {
                    translationDeferred = async {
                        logStep("2.translateNow(early, hash=$imageHash, mode=${translationConfig.ocrMode})") {
                            translateOwned(context, translationConfig, effective, imageHash) { decode(bytes) }
                        }
                    }
                } else {
                    enqueueTask = async {
                        logStep("2.enqueueTranslation(early, hash=$imageHash, mode=${translationConfig.ocrMode})") {
                            enqueueOwned(context, translationConfig, effective, imageHash) { decode(bytes) }
                        }
                    }
                }
            }

            val upscaledBitmap: Bitmap? = when {
                stageBitmap != null -> stageBitmap
                doUpscale || doShrink || doDescreen || wantFinal -> {
                    logStep("1.upscaleFirst(hash=$imageHash, w=${bounds.outWidth}, h=${bounds.outHeight}, upscale=$doUpscale, shrink=$shrinkSide, descreen=$doDescreen, final=$wantFinal)") {
                        upscaleFirstBitmap(context, bytes, imageHash, doUpscale, shrinkSide, pixels, wantFinal, doDescreen)
                    }
                }
                else -> null
            }

            var currentBitmap: Bitmap? = upscaledBitmap
            var ownsCurrentBitmap = upscaledBitmap != null
            var retainedBitmapForCaller: Bitmap? = null

            try {
                fun ensureWorkingBitmap(stepName: String): Bitmap? {
                    if (currentBitmap != null && !currentBitmap!!.isRecycled) return currentBitmap
                    val decoded = logStep(stepName) { decode(bytes) }
                    if (decoded != null) {
                        currentBitmap = decoded
                        ownsCurrentBitmap = true
                    }
                    return decoded
                }

                if (translationConfig != null && effective != null && !ocrOnOriginal) {
                    val createOcrBitmap: () -> Bitmap? = {
                        val existing = currentBitmap
                        if (existing != null && !existing.isRecycled) {
                            existing.copy(existing.config ?: Bitmap.Config.ARGB_8888, false)
                        } else {
                            decode(bytes)
                        }
                    }
                    if (display) {
                        translationDeferred = async {
                            logStep("2.translateNow(hash=$imageHash, mode=${translationConfig.ocrMode})") {
                                translateOwned(context, translationConfig, effective, imageHash, createOcrBitmap)
                            }
                        }
                    } else {
                        logStep("2.enqueueTranslation(hash=$imageHash, mode=${translationConfig.ocrMode})") {
                            enqueueOwned(context, translationConfig, effective, imageHash, createOcrBitmap)
                        }
                    }
                }

                var coloredBytes: ByteArray? = if (stageBitmap != null) stageBytes else null
                var coloredBitmap: Bitmap? = null
                if (doColor && stageBitmap == null) {
                    val srcBmp = ensureWorkingBitmap("3b.decodeSource(hash=$imageHash)")
                    if (srcBmp != null) {
                        val colorResult = logStep("3.colorizeOnly(hash=$imageHash, intensity=$intensity)") {
                            colorizeOnlyBitmap(context, srcBmp, imageHash, baseName, intensity, pixels)
                        }
                        if (colorResult != null) {
                            coloredBitmap = colorResult.bitmap
                            coloredBytes = colorResult.encodedBytes
                        }
                    }
                }

                if (stageBitmap == null && imageStageChanged && coloredBytes == null &&
                    upscaledBitmap != null && !upscaledBitmap.isRecycled
                ) {
                    if (display && translationConfig == null) {
                        ioScope.launch {
                            runCatching {
                                if (!upscaledBitmap.isRecycled) {
                                    val encoded = encode(upscaledBitmap, upscaledBitmap.hasAlpha(), "stageAsync")
                                    saveCachedPage(stageFile, encoded)
                                }
                            }
                        }
                    } else {
                        val encoded = logStep("3m.encodeStage(hash=$imageHash)") {
                            encode(upscaledBitmap, upscaledBitmap.hasAlpha(), "stage")
                        }
                        runCatching { saveCachedPage(stageFile, encoded) }
                        coloredBytes = encoded
                    }
                }

                try {
                    val activeBitmap = coloredBitmap ?: currentBitmap
                    val pendingTranslation = translationDeferred
                    enqueueTask?.await()
                    if (translationConfig == null || pendingTranslation == null) {
                        if (display && activeBitmap != null && !activeBitmap.isRecycled) {
                            retainedBitmapForCaller = activeBitmap
                            return@coroutineScope RunOutcome(
                                displayResult = DisplayResult.DirectBitmap(activeBitmap),
                                retainedBitmap = activeBitmap,
                            )
                        }
                        val src = when {
                            coloredBytes != null -> Buffer().write(coloredBytes)
                            activeBitmap != null && !activeBitmap.isRecycled ->
                                Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "direct_no_tx"))
                            else -> null
                        }
                        return@coroutineScope RunOutcome(src?.let { DisplayResult.Source(it) })
                    }

                    val translatedPage = logStep("4.awaitTranslation(hash=$imageHash)") {
                        pendingTranslation.await()
                    }
                    if (translatedPage == null) {
                        if (display && activeBitmap != null && !activeBitmap.isRecycled) {
                            retainedBitmapForCaller = activeBitmap
                            return@coroutineScope RunOutcome(
                                displayResult = DisplayResult.DirectBitmap(activeBitmap),
                                retainedBitmap = activeBitmap,
                            )
                        }
                        val src = when {
                            coloredBytes != null -> Buffer().write(coloredBytes)
                            activeBitmap != null && !activeBitmap.isRecycled ->
                                Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "tx_null"))
                            else -> Buffer().write(bytes)
                        }
                        return@coroutineScope RunOutcome(DisplayResult.Source(src))
                    }

                    val drawnOutcome = logStep("5.drawTranslation(hash=$imageHash)") {
                        drawTranslationOutcome(
                            context = context,
                            config = translationConfig,
                            translatedPage = translatedPage,
                            targetBitmap = activeBitmap,
                            fallbackBytes = coloredBytes ?: bytes,
                            finalName = finalName!!,
                            retainBitmapForDisplay = display,
                        )
                    }
                    if (drawnOutcome != null) {
                        retainedBitmapForCaller = drawnOutcome.retainedBitmap
                        return@coroutineScope drawnOutcome
                    }

                    if (display && activeBitmap != null && !activeBitmap.isRecycled) {
                        retainedBitmapForCaller = activeBitmap
                        return@coroutineScope RunOutcome(
                            displayResult = DisplayResult.DirectBitmap(activeBitmap),
                            retainedBitmap = activeBitmap,
                        )
                    }
                    val fallbackSrc = when {
                        coloredBytes != null -> Buffer().write(coloredBytes)
                        activeBitmap != null && !activeBitmap.isRecycled ->
                            Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "tx_fallback"))
                        else -> Buffer().write(bytes)
                    }
                    return@coroutineScope RunOutcome(DisplayResult.Source(fallbackSrc))
                } finally {
                    if (coloredBitmap != null && coloredBitmap !== retainedBitmapForCaller && !coloredBitmap.isRecycled) {
                        coloredBitmap.recycle()
                    }
                }
            } finally {
                if (ownsCurrentBitmap && currentBitmap != null && currentBitmap !== retainedBitmapForCaller && !currentBitmap!!.isRecycled) {
                    currentBitmap?.recycle()
                }
            }
        } finally {
            val ownedFlight = flight
            val ownedKey = flightKey
            if (ownedFlight != null && ownedKey != null) {
                prefetchInFlight.remove(ownedKey, ownedFlight)
                ownedFlight.complete(Unit)
            }
            logcat(LogPriority.DEBUG) { "[Perf] END   -> PageColorizer.run(display=$display) total=${SystemClock.elapsedRealtime() - totalStartMs}ms" }
        }
    }

    private fun readStageBytes(file: File): ByteArray? {
        if (!file.isFile || file.length() == 0L) return null
        file.setLastModified(System.currentTimeMillis())
        return runCatching { file.readBytes() }.getOrNull()
    }

    private suspend fun translateOwned(
        context: Context,
        config: TranslationConfig,
        settings: TranslatorSettings,
        imageHash: String,
        create: () -> Bitmap?,
    ): PageTranslation? {
        var ocrBitmap: Bitmap? = null
        return try {
            PageTranslationService.translateNow(context, settings, config.ocrMode, imageHash, config.limits) {
                create().also { ocrBitmap = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            null
        } finally {
            val owned = ocrBitmap
            if (owned != null && !owned.isRecycled) owned.recycle()
        }
    }

    private suspend fun enqueueOwned(
        context: Context,
        config: TranslationConfig,
        settings: TranslatorSettings,
        imageHash: String,
        create: () -> Bitmap?,
    ) {
        var ocrBitmap: Bitmap? = null
        try {
            PageTranslationService.enqueue(context, settings, config.ocrMode, imageHash, config.limits) {
                create().also { ocrBitmap = it }
            }
        } finally {
            val owned = ocrBitmap
            if (owned != null && !owned.isRecycled) owned.recycle()
        }
    }

    private suspend fun upscaleFirstBitmap(
        context: Context,
        bytes: ByteArray,
        imageHash: String,
        doUpscale: Boolean,
        shrinkSide: Int,
        pixels: Long,
        wantFinal: Boolean,
        doDescreen: Boolean,
    ): Bitmap? {
        val cancelContext = currentCoroutineContext()
        val cancelCheck: () -> Unit = { cancelContext.ensureActive() }
        val original = logStep("1a.decodeOriginal(hash=$imageHash)") { decode(bytes) } ?: return null
        val working = if (shrinkSide > 0) {
            logStep("1b.shrink(hash=$imageHash, side=$shrinkSide)") { PageResizer.shrink(original, shrinkSide) }
        } else {
            original
        }
        var current: Bitmap = working
        try {
            val upscale = doUpscale && !original.hasAlpha()
            val finalPass = wantFinal && acnetReady(context) && !original.hasAlpha()
            if (!upscale && !finalPass && !doDescreen) {
                if (working !== original) {
                    original.recycle()
                    return working
                }
                original.recycle()
                return null
            }
            if (estimateBytes(pixels, color = false, upscale = upscale, scale = upscaleScale()) > AiConfig.memoryBudgetBytes) {
                logcat(LogPriority.DEBUG) { "[Perf] 1.upscaleFirst memory budget exceeded -> returning shrunk/original" }
                if (working !== original) {
                    original.recycle()
                    return working
                }
                original.recycle()
                return null
            }

            logStep("1d.upscaleMutexLock(hash=$imageHash)") {
                upscaleMutex.withLock {
                    if (doDescreen) {
                        // Before cleaning and upscaling: the dots of the screentone are removed at the shrunk size.
                        val cleaned = logStep(
                            "1c.descreentone(hash=$imageHash, tile=${AiConfig.descreenTile}, overlap=${AiConfig.descreenOverlap})",
                        ) {
                            descreenEngine(context)
                                .process(current, AiConfig.descreenTile, AiConfig.descreenOverlap, cancelCheck)
                        }
                        if (current !== working && !current.isRecycled) current.recycle()
                        current = cleaned
                    }
                    if (upscale) {
                        val enlarged = logStep("1e.upscalerEngine.process(hash=$imageHash)") {
                            (upscalerEngine(context) ?: error("No upscaler model"))
                                .process(current, AiConfig.upscaleMaxOutputPixels, PageResizer.MAX_SIDE, cancelCheck)
                        }
                        if (current !== working && !current.isRecycled) current.recycle()
                        current = enlarged
                    }
                    if (finalPass) {
                        val refined = logStep("1f.acnetFinalPass(hash=$imageHash)") {
                            acnetFinalPass(context, current, cancelCheck)
                        }
                        if (refined !== current && current !== working && !current.isRecycled) current.recycle()
                        current = refined
                    }
                }
            }

            if (current === original) {
                original.recycle()
                return null
            }
            if (working !== original && current !== working && !working.isRecycled) {
                working.recycle()
            }
            if (!original.isRecycled) original.recycle()
            return current
        } catch (e: CancellationException) {
            if (current !== working && current !== original && !current.isRecycled) current.recycle()
            if (working !== original && !working.isRecycled) working.recycle()
            if (!original.isRecycled) original.recycle()
            throw e
        } catch (e: Throwable) {
            if (current !== working && current !== original && !current.isRecycled) current.recycle()
            if (working !== original && !working.isRecycled) working.recycle()
            if (!original.isRecycled) original.recycle()
            val accelerated = (doUpscale || doDescreen) && AiConfig.upscaleAcceleration != Acceleration.CPU
            if (accelerated && !acceleratorFailed) {
                acceleratorFailed = true
                upscaleMutex.withLock { releaseEngines() }
            }
            throw e
        }
    }

    private class ColorizeResult(val bitmap: Bitmap, val encodedBytes: ByteArray)

    private suspend fun colorizeOnlyBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        imageHash: String,
        baseName: String,
        intensity: Float,
        pixels: Long,
    ): ColorizeResult? {
        if (sourceBitmap.isRecycled) return null

        val file = cacheFile(context, baseName)
        if (file.isFile && file.length() > 0L) {
            file.setLastModified(System.currentTimeMillis())
            logcat(LogPriority.DEBUG) { "[Perf] 3.colorizeOnly CACHE HIT (name=$baseName)" }
            val cachedBytes = logStep("3a.readColorCache(name=$baseName)") { file.readBytes() }
            val cachedBitmap = decode(cachedBytes)
            if (cachedBitmap != null) {
                return ColorizeResult(cachedBitmap, cachedBytes)
            }
        }

        val grayscale = logStep("3c.looksGrayscale(hash=$imageHash)") { looksGrayscale(sourceBitmap) }
        if (!grayscale) {
            logcat(LogPriority.DEBUG) { "[Perf] 3.colorizeOnly SKIP -> Image is not grayscale" }
            return null
        }
        if (estimateBytes(pixels, color = true, upscale = false, scale = 1) > AiConfig.memoryBudgetBytes) {
            logcat(LogPriority.DEBUG) { "[Perf] 3.colorizeOnly SKIP -> Memory budget exceeded" }
            return null
        }

        val processed = try {
            logStep("3d.colorizeMutexLock(hash=$imageHash)") {
                colorizeMutex.withLock {
                    val colorModel = modelFile(context)
                    val sharpenScale = abs(AiConfig.colorizeHueShift)
                    val preEditedBitmap = if (sharpenScale > 0f) {
                        logStep("3d2.sharpenBeforeColorize(hash=$imageHash, scale=$sharpenScale)") {
                            applyPreColorizeSharpenFilter(sourceBitmap, sharpenScale)
                        }
                    } else {
                        sourceBitmap
                    }

                    try {
                        val chromaFile = chromaFile(context, imageHash, colorModel, sharpenScale)
                        val engine = logStep("3e.colorizerEngine(hash=$imageHash)") {
                            colorizerEngine(context, colorModel)
                        }
                        val chroma = logStep("3f.loadOrPredictChroma(hash=$imageHash)") {
                            loadChroma(chromaFile) ?: engine.predict(preEditedBitmap).also {
                                logStep("3g.saveChroma(hash=$imageHash)") {
                                    runCatching { saveChroma(context, chromaFile, it) }
                                }
                            }
                        }
                        val smartSat = AiConfig.saturation.coerceIn(0f, 2f)
                        val smartParams = AiConfig.smartSaturationParams
                        var page = logStep("3h.engine.render(hash=$imageHash, smartSat=$smartSat)") {
                            engine.render(
                                preEditedBitmap,
                                chroma,
                                intensity,
                                smartSaturation = smartSat,
                                smartParams = smartParams,
                            )
                        }

                        val overlayAlpha = AiConfig.colorizeOverlayAlpha
                        if (overlayAlpha > 0) {
                            val filtered = logStep("3i2.applyColorizeDefaultOverlayFilter(alpha=$overlayAlpha)") {
                                applyColorizeDefaultOverlayFilter(page, overlayAlpha)
                            }
                            if (filtered !== page && !page.isRecycled) page.recycle()
                            page = filtered
                        }

                        page
                    } finally {
                        if (preEditedBitmap !== sourceBitmap && !preEditedBitmap.isRecycled) {
                            preEditedBitmap.recycle()
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (AiConfig.colorizeAcceleration != Acceleration.CPU && !acceleratorFailed) {
                acceleratorFailed = true
                colorizeMutex.withLock { releaseEngines() }
            }
            throw e
        }

        val encoded = logStep("3j.encodeColored(hash=$imageHash)") {
            encode(processed, sourceBitmap.hasAlpha(), "colorizeOnly")
        }
        logStep("3k.saveColorCache(name=$baseName)") {
            runCatching { saveCachedPage(file, encoded) }
        }
        return ColorizeResult(processed, encoded)
    }

    private fun applyPreColorizeSharpenFilter(bitmap: Bitmap, scaleMagnitude: Float): Bitmap {
        val strength = (scaleMagnitude / 180f).coerceIn(0f, 1f)
        if (strength <= 0f) return bitmap

        val width = bitmap.width
        val height = bitmap.height
        val blurred = Bitmap.createScaledBitmap(bitmap, maxOf(1, width / 2), maxOf(1, height / 2), true)
        val soft = try {
            Bitmap.createScaledBitmap(blurred, width, height, true)
        } finally {
            if (blurred !== bitmap && !blurred.isRecycled) blurred.recycle()
        }

        val output = Bitmap.createBitmap(width, height, bitmap.config ?: Bitmap.Config.ARGB_8888)
        try {
            val bandRows = 64
            val srcBand = IntArray(width * bandRows)
            val softBand = IntArray(width * bandRows)
            val outBand = IntArray(width * bandRows)
            val amount = strength * 1.4f

            var y = 0
            while (y < height) {
                val rows = minOf(bandRows, height - y)
                val count = width * rows
                bitmap.getPixels(srcBand, 0, width, 0, y, width, rows)
                soft.getPixels(softBand, 0, width, 0, y, width, rows)

                for (i in 0 until count) {
                    val src = srcBand[i]
                    val alpha = src ushr 24
                    if (alpha == 0) {
                        outBand[i] = src
                        continue
                    }
                    val bVal = softBand[i]

                    val sr = (src ushr 16) and 0xFF
                    val sg = (src ushr 8) and 0xFF
                    val sb = src and 0xFF

                    val br = (bVal ushr 16) and 0xFF
                    val bg = (bVal ushr 8) and 0xFF
                    val bb = bVal and 0xFF

                    val r = (sr + (sr - br) * amount).roundToInt().coerceIn(0, 255)
                    val g = (sg + (sg - bg) * amount).roundToInt().coerceIn(0, 255)
                    val b = (sb + (sb - bb) * amount).roundToInt().coerceIn(0, 255)

                    outBand[i] = (alpha shl 24) or (r shl 16) or (g shl 8) or b
                }
                output.setPixels(outBand, 0, width, 0, y, width, rows)
                y += rows
            }
            return output
        } finally {
            if (soft !== bitmap && !soft.isRecycled) soft.recycle()
        }
    }

    private fun capSize(bitmap: Bitmap): Bitmap = PageResizer.fitTo(bitmap, AiConfig.upscaleMaxOutputPixels)

    private fun acnetFinalPass(context: Context, page: Bitmap, cancelCheck: () -> Unit = {}): Bitmap {
        if (!acnetReady(context)) return page
        val pixels = page.width.toLong() * page.height
        if (pixels > AiConfig.upscaleFinalPassMaxPixels) return page
        if (pixels * (14 + 4 * 21) > AiConfig.memoryBudgetBytes) return page
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.upscaleAcceleration
        val key = "${acceleration}_${AiConfig.aiThreads}_${OrtSessions.optionsSignature()}"

        val engine = acnetManager.getOrPut(key) { Anime4kUpscaler(context, acceleration, AiConfig.aiThreads) }

        val enlarged = logStep("1f1.acnet.upscale(${page.width}x${page.height})") {
            engine.upscale(page, cancelCheck = cancelCheck)
        }
        if (!AiConfig.upscaleFinalPassKeepSize) return capSize(enlarged)
        val restored = logStep("1f2.acnet.resizeTo(${page.width}x${page.height})") {
            PageResizer.resizeTo(enlarged, page.width, page.height)
        }
        if (restored !== enlarged && !enlarged.isRecycled) enlarged.recycle()
        return restored
    }

    @Suppress("unused")
    private fun applySaturation(bitmap: Bitmap, saturation: Float): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, bitmap.config ?: Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix().apply { setSaturation(saturation) },
            )
        }
        canvas.drawBitmap(bitmap, 0f, 0f, paint)
        return output
    }

    private fun applyColorizeDefaultOverlayFilter(bitmap: Bitmap, alpha: Int): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, bitmap.config ?: Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawBitmap(bitmap, 0f, 0f, null)

        val overlayColor = Color.argb(
            alpha,
            DEFAULT_COLORIZE_FILTER_RED,
            DEFAULT_COLORIZE_FILTER_GREEN,
            DEFAULT_COLORIZE_FILTER_BLUE,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val paint = Paint().apply {
                color = overlayColor
                blendMode = BlendMode.OVERLAY
            }
            canvas.drawRect(0f, 0f, output.width.toFloat(), output.height.toFloat(), paint)
        } else {
            canvas.drawColor(overlayColor, PorterDuff.Mode.OVERLAY)
        }
        return output
    }

    private fun drawTranslationOutcome(
        context: Context,
        config: TranslationConfig,
        translatedPage: PageTranslation,
        targetBitmap: Bitmap?,
        fallbackBytes: ByteArray,
        finalName: String,
        retainBitmapForDisplay: Boolean,
    ): RunOutcome? {
        val decodedFallback = if (targetBitmap == null || targetBitmap.isRecycled) {
            logStep("5a.decodeTarget") { decode(fallbackBytes) } ?: return null
        } else {
            null
        }
        val target = targetBitmap ?: decodedFallback!!
        var drawn: Bitmap? = null
        var retained: Bitmap? = null
        try {
            val result = logStep("5b.renderer.render(blocks=${translatedPage.blocks.size})") {
                PageTranslationRenderer.render(
                    target,
                    translatedPage,
                    config.font.typeface(context),
                    inPlace = true,
                    wordFit = config.wordFitOptions(),
                )
            }
            if (result !== target) drawn = result

            val appContext = context.applicationContext
            val hasAlpha = target.hasAlpha()
            val cacheTarget = cacheFile(appContext, finalName)

            if (retainBitmapForDisplay && !result.isRecycled) {
                ioScope.launch {
                    runCatching {
                        if (!result.isRecycled) {
                            val bytes = encode(result, hasAlpha, "cacheFinalAsync")
                            saveCachedPage(cacheTarget, bytes)
                        }
                    }
                }
                retained = result
                return RunOutcome(
                    displayResult = DisplayResult.DirectBitmap(result),
                    retainedBitmap = result,
                )
            }

            val encoded = logStep("5c.encodeTranslated") { encode(result, hasAlpha, "drawTranslation") }
            runCatching { saveCachedPage(cacheTarget, encoded) }
            return RunOutcome(DisplayResult.Source(Buffer().write(encoded)))
        } finally {
            if (drawn != null && drawn !== retained && !drawn.isRecycled) {
                drawn.recycle()
            }
            if (decodedFallback != null && decodedFallback !== retained && !decodedFallback.isRecycled) {
                decodedFallback.recycle()
            }
        }
    }

    private suspend fun warmChroma(context: Context, source: BufferedSource) {
        val model = modelFile(context)
        if (!AiConfig.colorizeEnabled || model.length() == 0L) return
        if (ImageUtil.isAnimatedAndSupported(source)) return
        val bytes = source.peek().readByteArray()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
        val pixels = bounds.outWidth.toLong() * bounds.outHeight
        if (pixels > AiConfig.colorizeMaxPixels) return
        if (estimateBytes(pixels, true, false, 1) > AiConfig.memoryBudgetBytes) return
        val imageHash = hash(bytes)
        val sharpenScale = abs(AiConfig.colorizeHueShift)
        val chromaFile = chromaFile(context, imageHash, model, sharpenScale)
        if (chromaFile.isFile) return
        val original = logStep("warmChroma.decode(hash=$imageHash)") { decode(bytes) } ?: return
        try {
            if (!looksGrayscale(original)) return
            prefetchChromaMutex.withLock {
                colorizeMutex.withLock {
                    if (!chromaFile.isFile) {
                        val preEdited = if (sharpenScale > 0f) {
                            applyPreColorizeSharpenFilter(original, sharpenScale)
                        } else {
                            original
                        }
                        try {
                            val chroma = logStep("warmChroma.predict(hash=$imageHash)") {
                                colorizerEngine(context, model).predict(preEdited)
                            }
                            logStep("warmChroma.save(hash=$imageHash)") {
                                saveChroma(context, chromaFile, chroma)
                            }
                        } finally {
                            if (preEdited !== original && !preEdited.isRecycled) {
                                preEdited.recycle()
                            }
                        }
                    }
                }
            }
        } finally {
            if (!original.isRecycled) original.recycle()
        }
    }

    private fun estimateBytes(pixels: Long, color: Boolean, upscale: Boolean, scale: Int): Long {
        var total = pixels * 4
        if (color) total += pixels * 20
        if (upscale) total += pixels * 14 + pixels * scale * scale * 21
        return total
    }

    private fun decode(bytes: ByteArray): Bitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

    private fun hasTransparentPixels(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        return try {
            val width = bitmap.width
            val height = bitmap.height
            val bandRows = 64
            val band = IntArray(width * bandRows)
            var y = 0
            while (y < height) {
                val rows = minOf(bandRows, height - y)
                bitmap.getPixels(band, 0, width, 0, y, width, rows)
                for (i in 0 until width * rows) {
                    if ((band[i] ushr 24) != 0xFF) return true
                }
                y += rows
            }
            false
        } catch (e: Throwable) {
            true
        }
    }

    private fun encode(bitmap: Bitmap, hasAlpha: Boolean, tag: String = "encode"): ByteArray {
        val startMs = SystemClock.elapsedRealtime()
        val format = if (hasAlpha && hasTransparentPixels(bitmap)) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val output = ByteArrayOutputStream()
        bitmap.compress(format, JPEG_QUALITY, output)
        val bytes = output.toByteArray()
        logcat(LogPriority.DEBUG) {
            "[Perf] encode($tag, ${bitmap.width}x${bitmap.height}, fmt=$format) took ${SystemClock.elapsedRealtime() - startMs}ms (${bytes.size / 1024} KB)"
        }
        return bytes
    }

    @Volatile
    private var acceleratorFailed = false

    private fun colorizerEngine(context: Context, model: File): MangaColorizer {
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.colorizeAcceleration
        val sam = samActive(context)
        val setup = "$acceleration/${AiConfig.aiThreads}/sam=$sam/${OrtSessions.optionsSignature()}"
        val key = "${model.absolutePath}_${setup}_${model.lastModified()}"
        return colorizerManager.getOrPut(key) {
            logcat(LogPriority.DEBUG) { "[Perf] Creating MangaColorizer engine ($setup)" }
            val guide = if (sam) {
                try {
                    SamFeatureProvider.load(context)
                } catch (e: Throwable) {
                    logcat(LogPriority.ERROR, e) { "SAM features: failed to load binary file" }
                    null
                }
            } else {
                null
            }
            MangaColorizer(model, acceleration, AiConfig.aiThreads, guide)
        }
    }

    private fun chosenModelFiles(context: Context): List<File> =
        listOf(AiConfig.upscaleRestoreModel, AiConfig.upscaleMainModel)
            .filter { it.isNotEmpty() }
            .map { Anime4kModels.file(context, it) }

    private fun upscaleReady(context: Context): Boolean =
        chosenModelFiles(context).let { files -> files.isNotEmpty() && files.all { it.length() > 0 } }

    private fun upscaleScale(): Int =
        Anime4kModels.scaleOf(AiConfig.upscaleRestoreModel) * Anime4kModels.scaleOf(AiConfig.upscaleMainModel)

    private fun upscaleSignature(): String = "m_${AiConfig.upscaleRestoreModel}_${AiConfig.upscaleMainModel}"

    /** The screentone step is on and the model file is in the assets of the app. */
    private fun descreenReady(context: Context): Boolean =
        AiConfig.descreenEnabled && DescreentoneModel.isAvailable(context)

    private fun descreenEngine(context: Context): DescreentoneModel {
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.upscaleAcceleration
        val key = "descreen_${acceleration}_${AiConfig.aiThreads}_${OrtSessions.optionsSignature()}"
        return descreenManager.getOrPut(key) {
            logcat(LogPriority.DEBUG) { "[Perf] Creating DescreentoneModel engine ($acceleration, threads=${AiConfig.aiThreads})" }
            DescreentoneModel(context, acceleration, AiConfig.aiThreads)
        }
    }

    /** The screentone settings, in the name of a saved page. Empty when the step is not run. */
    private fun descreenStamp(descreen: Boolean): String =
        if (descreen) "_d${AiConfig.descreenShrinkPercent}_${AiConfig.descreenTile}_${AiConfig.descreenOverlap}" else ""

    private fun upscalerEngine(context: Context): PageUpscaler? {
        val files = chosenModelFiles(context)
        if (files.isEmpty() || files.any { it.length() == 0L }) return null
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.upscaleAcceleration
        val fileStamp = files.joinToString("|") { "${it.name}_${it.lastModified()}" }
        val setup = "${acceleration}_${AiConfig.aiThreads}_${OrtSessions.optionsSignature()}"
        val key = "models_${fileStamp}_$setup"
        return upscalerManager.getOrPut(key) {
            logcat(LogPriority.DEBUG) { "[Perf] Creating Anime4kStageUpscaler engine ($acceleration, threads=${AiConfig.aiThreads})" }
            Anime4kStageUpscaler(files, acceleration, AiConfig.aiThreads)
        }
    }

    private fun looksGrayscale(bitmap: Bitmap): Boolean {
        val side = 64
        val sample = Bitmap.createScaledBitmap(bitmap, side, side, true)
        try {
            val pixels = IntArray(side * side)
            sample.getPixels(pixels, 0, side, 0, 0, side, side)
            var coloredPixels = 0
            for (pixel in pixels) {
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                if (maxOf(r, g, b) - minOf(r, g, b) > 24) coloredPixels++
            }
            return coloredPixels < pixels.size / 20
        } finally {
            if (sample !== bitmap && !sample.isRecycled) sample.recycle()
        }
    }

    private fun hash(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun baseName(
        context: Context,
        imageHash: String,
        intensity: Float,
        upscale: Boolean,
        shrinkSide: Int,
        colorModel: File,
        sam: Boolean,
        descreen: Boolean,
    ): String {
        val color = if (intensity < 0f) "n" else (intensity * 100).roundToInt().toString()
        val sharpenStamp = if (intensity < 0f) "" else "_sh${abs(AiConfig.colorizeHueShift).roundToInt()}"
        val overlayStamp = if (intensity < 0f) "" else "_ov${AiConfig.colorizeOverlayAlpha}"
        val upscaleStamp = if (upscale) "${upscaleSignature()}_${AiConfig.upscaleMaxOutputPixels / 1_000_000}" else "n"
        val finalPassStamp = "_f${if (AiConfig.upscaleFinalPassEnabled) "1" else "0"}${if (AiConfig.upscaleFinalPassKeepSize) "k" else "g"}${AiConfig.upscaleFinalPassMaxPixels / 1_000_000}"
        return "${imageHash}_c${color}${sharpenStamp}${overlayStamp}${if (sam) "s" else ""}_${colorModel.length()}_u${upscaleStamp}_s$shrinkSide${finalPassStamp}_t${(AiConfig.saturation * 100).roundToInt()}_ss1${smartStamp()}${descreenStamp(descreen)}"
    }

    /** The settings of the smart saturation, in the name of a saved page. Empty with the default values. */
    private fun smartStamp(): String {
        val params = AiConfig.smartSaturationParams
        return if (params == SmartSaturationParams()) "" else "_sp${params.signature}"
    }

    private fun cacheFile(context: Context, name: String): File = File(File(context.cacheDir, PAGE_CACHE_DIR), name)

    private fun readCachedPage(file: File): BufferedSource? {
        if (!file.isFile || file.length() == 0L) return null
        file.setLastModified(System.currentTimeMillis())
        return Buffer().write(file.readBytes())
    }

    private fun saveCachedPage(file: File, data: ByteArray) {
        if (AiConfig.isPost) return
        val dir = file.parentFile ?: return
        dir.mkdirs()
        val temp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
        temp.writeBytes(data)
        temp.renameTo(file)
        trimCache(dir, AiConfig.cacheBytes)
    }

    // Reuses _v2 chroma cache because chroma prediction does not depend on smart saturation.
    private fun chromaFile(context: Context, imageHash: String, model: File, sharpenScale: Float = 0f): File {
        val suffix = if (sharpenScale == 0f) "" else "_sh${sharpenScale.roundToInt()}"
        return File(
            File(context.cacheDir, CHROMA_CACHE_DIR),
            imageHash + "_" + model.length() + (if (samActive(context)) "_sam" else "") + suffix + "_v2",
        )
    }

    private fun loadChroma(file: File): MangaColorizer.Chroma? {
        if (!file.isFile) return null
        val bytes = file.readBytes()
        if (bytes.size <= CHROMA_HEADER_BYTES) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val w = buffer.int
        val h = buffer.int
        if (w <= 0 || h <= 0) return null
        val expectedFloatCount = w.toLong() * h.toLong() * 3L
        if (expectedFloatCount > Int.MAX_VALUE) return null
        val expectedBytes = CHROMA_HEADER_BYTES + expectedFloatCount * Float.SIZE_BYTES
        if (bytes.size.toLong() != expectedBytes) return null
        file.setLastModified(System.currentTimeMillis())
        val rgb = FloatArray(expectedFloatCount.toInt())
        buffer.asFloatBuffer().get(rgb)
        return MangaColorizer.Chroma(w, h, rgb)
    }

    private fun saveChroma(context: Context, file: File, chroma: MangaColorizer.Chroma) {
        val dir = file.parentFile ?: return
        dir.mkdirs()
        val payloadBytes = CHROMA_HEADER_BYTES + chroma.rgb.size * Float.SIZE_BYTES
        val buffer = ByteBuffer.allocate(payloadBytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(chroma.width)
        buffer.putInt(chroma.height)
        buffer.asFloatBuffer().put(chroma.rgb)
        val temp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
        temp.writeBytes(buffer.array())
        temp.renameTo(file)
        trimCache(dir, MAX_CHROMA_CACHE_BYTES)
    }

    private fun trimCache(dir: File, limit: Long) {
        val files = dir.listFiles()
            ?.filter { !it.name.endsWith(".tmp") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { file -> file.length() }
        for (file in files) {
            if (total <= limit) break
            total -= file.length()
            file.delete()
        }
    }
}
