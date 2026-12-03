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
import eu.kanade.translation.TranslationStore
import eu.kanade.translation.model.PageTranslation
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * 1. OCR & Translate (parallel, does not block colorization) -> 2. Colorize ->
 * 3. Upscale/shrink/ACNet final pass (after colorization) -> 4. Colorize overlay filter -> 5. Draw translated text.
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

    private const val DEFAULT_COLORIZE_FILTER_RED = 255
    private const val DEFAULT_COLORIZE_FILTER_GREEN = 255
    private const val DEFAULT_COLORIZE_FILTER_BLUE = 255
    private const val DEFAULT_COLORIZE_FILTER_ALPHA = 80

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Separate locks so upscaling, active colorization, and background prefetch do not block each other unnecessarily.
    private val upscaleMutex = Mutex()
    private val colorizeMutex = Mutex()
    private val prefetchChromaMutex = Mutex()

    /**
     * Pages being processed by the background prefetch, keyed by cache name. A display request for the same
     * page waits for it instead of running the same upscale/colorize work a second time.
     */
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

    suspend fun processForDisplay(context: Context, source: BufferedSource): DisplayResult {
        return try {
            run(context.applicationContext, source, display = true)?.displayResult ?: DisplayResult.Source(source)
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
                    return@coroutineScope RunOutcome(composed?.let { DisplayResult.Source(it) })
                }
            }

            val colorModel = modelFile(context)
            val intensity = AiConfig.colorizeIntensity
            val wantColor = AiConfig.colorizeEnabled && intensity > 0f && colorModel.length() > 0
            val wantUpscale = AiConfig.upscaleEnabled && upscaleReady(context)
            val wantFinal = AiConfig.upscaleFinalPassEnabled && acnetReady(context)
            val translation = if (translate) AiConfig.translation else null
            val wantShrink = AiConfig.normalizeSide > 0
            if (!wantColor && !wantUpscale && !wantShrink && !wantFinal && translation == null) {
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
            val normalize = AiConfig.normalizeSide
            val upscaleInputPixels = if (normalize in 1 until shortSide) {
                val ratio = normalize.toDouble() / shortSide
                (pixels * ratio * ratio).toLong()
            } else {
                pixels
            }
            val doUpscale = wantUpscale && upscaleInputPixels <= AiConfig.upscaleMaxPixels
            val doShrink = normalize in 1 until shortSide
            val translationConfig = translation?.takeIf { pixels <= AiConfig.colorizeMaxPixels }
            if (!doColor && !doUpscale && !doShrink && !wantFinal && translationConfig == null) {
                logcat(LogPriority.DEBUG) { "[Perf] SKIP -> Image exceeds pixel limits for enabled operations (${bounds.outWidth}x${bounds.outHeight})" }
                return@coroutineScope null
            }

            val imageHash = logStep("hashImage") { hash(bytes) }
            if (translationConfig != null) ChapterTranslationFile.noteSeen(imageHash)
            val shrinkSide = if (doShrink) normalize else 0
            val baseName = baseName(context, imageHash, if (doColor) intensity else -1f, doUpscale, shrinkSide, colorModel, samActive(context))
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
                    AiConfig.forceTranslate(MangaTranslationContext.mangaId).toString(),
                )
                "${baseName}_T$key"
            }

            val flightId = finalName ?: baseName
            if (display) {
                // A prefetch is already working on this exact page: wait for it, then reuse its cached results.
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

            var currentBitmap: Bitmap? = null
            var ownsCurrentBitmap = false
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

                // 1. OCR & Translation (starts in parallel without blocking colorization).
                val translationDeferred = if (translationConfig != null && display) {
                    async {
                        logStep("1.translateNow(hash=$imageHash, mode=${translationConfig.ocrMode})") {
                            var ocrBitmap: Bitmap? = null
                            var ownsOcrBitmap = false
                            try {
                                PageTranslationService.translateNow(
                                    context,
                                    effective!!,
                                    translationConfig.ocrMode,
                                    imageHash,
                                    translationConfig.limits,
                                ) {
                                    logStep("1a.decodeForOcr(hash=$imageHash)") {
                                        val existing = currentBitmap
                                        if (existing != null && !existing.isRecycled) {
                                            existing.copy(existing.config ?: Bitmap.Config.ARGB_8888, false).also {
                                                ocrBitmap = it
                                                ownsOcrBitmap = true
                                            }
                                        } else {
                                            decode(bytes).also {
                                                ocrBitmap = it
                                                ownsOcrBitmap = true
                                            }
                                        }
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                logcat(LogPriority.ERROR, e)
                                null
                            } finally {
                                if (ownsOcrBitmap && ocrBitmap != null && !ocrBitmap!!.isRecycled) {
                                    ocrBitmap?.recycle()
                                }
                            }
                        }
                    }
                } else {
                    if (translationConfig != null) {
                        logStep("1.enqueueTranslation(hash=$imageHash, mode=${translationConfig.ocrMode})") {
                            var ocrBitmap: Bitmap? = null
                            var ownsOcrBitmap = false
                            try {
                                PageTranslationService.enqueue(
                                    context,
                                    effective!!,
                                    translationConfig.ocrMode,
                                    imageHash,
                                    translationConfig.limits,
                                ) {
                                    logStep("1a.decodeForEnqueueOcr(hash=$imageHash)") {
                                        val existing = currentBitmap
                                        if (existing != null && !existing.isRecycled) {
                                            existing.copy(existing.config ?: Bitmap.Config.ARGB_8888, false).also {
                                                ocrBitmap = it
                                                ownsOcrBitmap = true
                                            }
                                        } else {
                                            decode(bytes).also {
                                                ocrBitmap = it
                                                ownsOcrBitmap = true
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (ownsOcrBitmap && ocrBitmap != null && !ocrBitmap!!.isRecycled) {
                                    ocrBitmap?.recycle()
                                }
                            }
                        }
                    }
                    null
                }

                // 2. Colorize first.
                var coloredBytes: ByteArray? = null
                var coloredBitmap: Bitmap? = null
                var didColorize = false
                if (doColor) {
                    val srcBmp = ensureWorkingBitmap("2b.decodeSource(hash=$imageHash)")
                    if (srcBmp != null) {
                        val colorResult = logStep("2.colorizeOnly(hash=$imageHash, intensity=$intensity)") {
                            colorizeOnlyBitmap(context, srcBmp, imageHash, baseName, intensity, pixels)
                        }
                        if (colorResult != null) {
                            coloredBitmap = colorResult.bitmap
                            coloredBytes = colorResult.encodedBytes
                            didColorize = true
                        }
                    }
                }

                // 3. Upscale/shrink/ACNet after colorization, followed by the colorize overlay filter.
                var finalUpscaledBitmap: Bitmap? = null
                var filteredBitmap: Bitmap? = null
                try {
                    val baseForUpscale: Bitmap? = coloredBitmap
                        ?: currentBitmap
                        ?: if (doUpscale || doShrink || wantFinal) {
                            ensureWorkingBitmap("3a.decodeForUpscale(hash=$imageHash)")
                        } else {
                            null
                        }

                    if (baseForUpscale != null && !baseForUpscale.isRecycled && (doUpscale || doShrink || wantFinal)) {
                        val upscaled = logStep("3.upscaleAfterColor(hash=$imageHash, upscale=$doUpscale, shrink=$shrinkSide, final=$wantFinal)") {
                            upscaleAfterColorBitmap(
                                context = context,
                                source = baseForUpscale,
                                imageHash = imageHash,
                                doUpscale = doUpscale,
                                shrinkSide = shrinkSide,
                                wantFinal = wantFinal,
                            )
                        }
                        if (upscaled != null && upscaled !== baseForUpscale) {
                            if (baseForUpscale === coloredBitmap) {
                                coloredBitmap = null
                            } else if (baseForUpscale === currentBitmap && ownsCurrentBitmap) {
                                currentBitmap = null
                                ownsCurrentBitmap = false
                            }
                            if (!baseForUpscale.isRecycled) baseForUpscale.recycle()
                            finalUpscaledBitmap = upscaled
                        }
                    }

                    val preFilterBitmap: Bitmap? = finalUpscaledBitmap ?: coloredBitmap ?: currentBitmap
                    if (didColorize && preFilterBitmap != null && !preFilterBitmap.isRecycled) {
                        val applied = logStep("3f.applyColorizeDefaultOverlayFilter(hash=$imageHash)") {
                            applyColorizeDefaultOverlayFilter(preFilterBitmap)
                        }
                        if (applied !== preFilterBitmap && !applied.isRecycled) {
                            if (preFilterBitmap === finalUpscaledBitmap) {
                                finalUpscaledBitmap = null
                            } else if (preFilterBitmap === coloredBitmap) {
                                coloredBitmap = null
                            } else if (preFilterBitmap === currentBitmap && ownsCurrentBitmap) {
                                currentBitmap = null
                                ownsCurrentBitmap = false
                            }
                            if (!preFilterBitmap.isRecycled) preFilterBitmap.recycle()
                            filteredBitmap = applied
                        }
                    }

                    val activeBitmap = filteredBitmap ?: finalUpscaledBitmap ?: coloredBitmap ?: currentBitmap
                    val hasPostFilter = filteredBitmap != null
                    if (translationConfig == null || translationDeferred == null) {
                        if (display && activeBitmap != null && !activeBitmap.isRecycled) {
                            retainedBitmapForCaller = activeBitmap
                            return@coroutineScope RunOutcome(
                                displayResult = DisplayResult.DirectBitmap(activeBitmap),
                                retainedBitmap = activeBitmap,
                            )
                        }
                        val src = when {
                            activeBitmap != null && !activeBitmap.isRecycled ->
                                Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "post_filter_no_tx"))
                            coloredBytes != null && !hasPostFilter && finalUpscaledBitmap == null ->
                                Buffer().write(coloredBytes)
                            else -> null
                        }
                        return@coroutineScope RunOutcome(src?.let { DisplayResult.Source(it) })
                    }

                    // 4. Apply translation after colorization, upscaling, and overlay filter.
                    val translatedPage = logStep("4.awaitTranslation(hash=$imageHash)") {
                        translationDeferred.await()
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
                            activeBitmap != null && !activeBitmap.isRecycled ->
                                Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "post_filter_tx_null"))
                            coloredBytes != null && !hasPostFilter && finalUpscaledBitmap == null ->
                                Buffer().write(coloredBytes)
                            else -> Buffer().write(bytes)
                        }
                        return@coroutineScope RunOutcome(DisplayResult.Source(src))
                    }

                    val fallbackForTranslate = if (activeBitmap != null && !activeBitmap.isRecycled) {
                        encode(activeBitmap, activeBitmap.hasAlpha(), "pre_translate")
                    } else {
                        coloredBytes ?: bytes
                    }

                    val drawnOutcome = logStep("5.drawTranslation(hash=$imageHash)") {
                        drawTranslationOutcome(
                            context = context,
                            config = translationConfig,
                            translatedPage = translatedPage,
                            targetBitmap = activeBitmap,
                            fallbackBytes = fallbackForTranslate,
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
                        activeBitmap != null && !activeBitmap.isRecycled ->
                            Buffer().write(encode(activeBitmap, activeBitmap.hasAlpha(), "post_filter_tx_fallback"))
                        coloredBytes != null && !hasPostFilter && finalUpscaledBitmap == null ->
                            Buffer().write(coloredBytes)
                        else -> Buffer().write(bytes)
                    }
                    return@coroutineScope RunOutcome(DisplayResult.Source(fallbackSrc))
                } finally {
                    if (filteredBitmap != null && filteredBitmap !== retainedBitmapForCaller && !filteredBitmap.isRecycled) {
                        filteredBitmap.recycle()
                    }
                    if (finalUpscaledBitmap != null && finalUpscaledBitmap !== retainedBitmapForCaller && !finalUpscaledBitmap.isRecycled) {
                        finalUpscaledBitmap.recycle()
                    }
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

    /** Step 3: Upscale/shrink/refine after colorization, returning a new Bitmap when modified. */
    private suspend fun upscaleAfterColorBitmap(
        context: Context,
        source: Bitmap,
        imageHash: String,
        doUpscale: Boolean,
        shrinkSide: Int,
        wantFinal: Boolean,
    ): Bitmap? {
        if (source.isRecycled) return null
        val working = if (shrinkSide > 0 && minOf(source.width, source.height) > shrinkSide) {
            logStep("3b.shrink(hash=$imageHash, side=$shrinkSide)") { PageResizer.shrink(source, shrinkSide) }
        } else {
            source
        }
        val pixels = working.width.toLong() * working.height
        var current: Bitmap = working
        try {
            val hasAlphaChannel = hasTransparentPixels(source)
            val upscale = doUpscale && !hasAlphaChannel
            val finalPass = wantFinal && acnetReady(context) && !hasAlphaChannel
            if (!upscale && !finalPass) {
                return if (working !== source) working else null
            }
            if (estimateBytes(pixels, color = false, upscale = upscale, scale = upscaleScale()) > AiConfig.memoryBudgetBytes) {
                logcat(LogPriority.DEBUG) { "[Perf] 3.upscaleAfterColor memory budget exceeded -> returning shrunk/original" }
                return if (working !== source) working else null
            }

            logStep("3c.upscaleMutexLock(hash=$imageHash)") {
                upscaleMutex.withLock {
                    if (upscale) {
                        val enlarged = logStep("3d.upscalerEngine.process(hash=$imageHash)") {
                            (upscalerEngine(context) ?: error("No upscaler model"))
                                .process(current, AiConfig.upscaleMaxOutputPixels, PageResizer.MAX_SIDE)
                        }
                        if (current !== working && !current.isRecycled) current.recycle()
                        current = enlarged
                    }
                    if (finalPass) {
                        val refined = logStep("3e.acnetFinalPass(hash=$imageHash)") {
                            acnetFinalPass(context, current)
                        }
                        if (refined !== current && current !== working && !current.isRecycled) current.recycle()
                        current = refined
                    }
                }
            }

            if (working !== source && current !== working && !working.isRecycled) {
                working.recycle()
            }
            return if (current === source) null else current
        } catch (e: CancellationException) {
            if (current !== working && current !== source && !current.isRecycled) current.recycle()
            if (working !== source && !working.isRecycled) working.recycle()
            throw e
        } catch (e: Throwable) {
            if (current !== working && current !== source && !current.isRecycled) current.recycle()
            if (working !== source && !working.isRecycled) working.recycle()
            val accelerated = doUpscale && AiConfig.upscaleAcceleration != Acceleration.CPU
            if (accelerated && !acceleratorFailed) {
                acceleratorFailed = true
                upscaleMutex.withLock { releaseEngines() }
            }
            throw e
        }
    }

    private class ColorizeResult(val bitmap: Bitmap, val encodedBytes: ByteArray)

    /** Step 2: Colorize (and apply saturation) without waiting for translation or applying post-upscale overlay filter. */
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
            logcat(LogPriority.DEBUG) { "[Perf] 2.colorizeOnly CACHE HIT (name=$baseName)" }
            val cachedBytes = logStep("2a.readColorCache(name=$baseName)") { file.readBytes() }
            val cachedBitmap = decode(cachedBytes)
            if (cachedBitmap != null) {
                return ColorizeResult(cachedBitmap, cachedBytes)
            }
        }

        val grayscale = logStep("2c.looksGrayscale(hash=$imageHash)") { looksGrayscale(sourceBitmap) }
        if (!grayscale) {
            logcat(LogPriority.DEBUG) { "[Perf] 2.colorizeOnly SKIP -> Image is not grayscale" }
            return null
        }
        if (estimateBytes(pixels, color = true, upscale = false, scale = 1) > AiConfig.memoryBudgetBytes) {
            logcat(LogPriority.DEBUG) { "[Perf] 2.colorizeOnly SKIP -> Memory budget exceeded" }
            return null
        }

        val processed = try {
            logStep("2d.colorizeMutexLock(hash=$imageHash)") {
                colorizeMutex.withLock {
                    val colorModel = modelFile(context)
                    val chromaFile = chromaFile(context, imageHash, colorModel)
                    val engine = logStep("2e.colorizerEngine(hash=$imageHash)") {
                        colorizerEngine(context, colorModel)
                    }
                    val chroma = logStep("2f.loadOrPredictChroma(hash=$imageHash)") {
                        loadChroma(chromaFile) ?: engine.predict(sourceBitmap).also {
                            logStep("2g.saveChroma(hash=$imageHash)") {
                                runCatching { saveChroma(context, chromaFile, it) }
                            }
                        }
                    }
                    var page = logStep("2h.engine.render(hash=$imageHash)") {
                        engine.render(sourceBitmap, chroma, intensity)
                    }

                    val saturation = AiConfig.saturation
                    if (saturation != 1f) {
                        val saturated = logStep("2i.applySaturation(hash=$imageHash, sat=$saturation)") {
                            applySaturation(page, saturation)
                        }
                        if (saturated !== page && !page.isRecycled) page.recycle()
                        page = saturated
                    }

                    page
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

        val encoded = logStep("2j.encodeColored(hash=$imageHash)") {
            encode(processed, sourceBitmap.hasAlpha(), "colorizeOnly")
        }
        logStep("2k.saveColorCache(name=$baseName)") {
            runCatching { saveCachedPage(file, encoded) }
        }
        return ColorizeResult(processed, encoded)
    }

    private fun capSize(bitmap: Bitmap): Bitmap = PageResizer.fitTo(bitmap, AiConfig.upscaleMaxOutputPixels)

    private fun acnetFinalPass(context: Context, page: Bitmap): Bitmap {
        if (!acnetReady(context)) return page
        val pixels = page.width.toLong() * page.height
        if (pixels > AiConfig.upscaleFinalPassMaxPixels) return page
        if (pixels * (14 + 4 * 21) > AiConfig.memoryBudgetBytes) return page
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.upscaleAcceleration
        val key = "${acceleration}_${AiConfig.aiThreads}"

        val engine = acnetManager.getOrPut(key) { Anime4kUpscaler(context, acceleration, AiConfig.aiThreads) }

        val enlarged = logStep("3e1.acnet.upscale(${page.width}x${page.height})") {
            engine.upscale(page)
        }
        if (!AiConfig.upscaleFinalPassKeepSize) return capSize(enlarged)
        val restored = logStep("3e2.acnet.resizeTo(${page.width}x${page.height})") {
            PageResizer.resizeTo(enlarged, page.width, page.height)
        }
        if (restored !== enlarged && !enlarged.isRecycled) enlarged.recycle()
        return restored
    }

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

    private fun applyColorizeDefaultOverlayFilter(bitmap: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(bitmap.width, bitmap.height, bitmap.config ?: Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawBitmap(bitmap, 0f, 0f, null)

        val overlayColor = Color.argb(
            DEFAULT_COLORIZE_FILTER_ALPHA,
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
                PageTranslationRenderer.render(target, translatedPage, config.font.typeface(context))
            }
            if (result !== target) drawn = result

            val appContext = context.applicationContext
            val hasAlpha = target.hasAlpha()
            val cacheTarget = cacheFile(appContext, finalName)

            if (retainBitmapForDisplay && !result.isRecycled) {
                // The caller keeps showing this bitmap, so the cache write happens in the background.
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

            // Background work: encode once, save it, and hand the same bytes back. (The bitmap is recycled below,
            // so it must not be encoded from another coroutine.)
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
        val chromaFile = chromaFile(context, imageHash, model)
        if (chromaFile.isFile) return
        val original = logStep("warmChroma.decode(hash=$imageHash)") { decode(bytes) } ?: return
        try {
            if (!looksGrayscale(original)) return
            prefetchChromaMutex.withLock {
                colorizeMutex.withLock {
                    if (!chromaFile.isFile) {
                        val chroma = logStep("warmChroma.predict(hash=$imageHash)") {
                            colorizerEngine(context, model).predict(original)
                        }
                        logStep("warmChroma.save(hash=$imageHash)") {
                            saveChroma(context, chromaFile, chroma)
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

    /** True if any pixel of [bitmap] is not fully opaque. Scans in bands so it needs little memory. */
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
            true // when unsure, keep the lossless format
        }
    }

    private fun encode(bitmap: Bitmap, hasAlpha: Boolean, tag: String = "encode"): ByteArray {
        val startMs = SystemClock.elapsedRealtime()
        // PNG only when some pixel is really transparent. Bitmaps made with Bitmap.createBitmap() are flagged
        // hasAlpha even when fully opaque, and PNG of a full page costs ~2.4 s and ~5 MB versus a fraction of that for JPEG.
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
        val setup = "$acceleration/${AiConfig.aiThreads}/sam=$sam"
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

    private fun upscalerEngine(context: Context): PageUpscaler? {
        val files = chosenModelFiles(context)
        if (files.isEmpty() || files.any { it.length() == 0L }) return null
        val acceleration = if (acceleratorFailed) Acceleration.CPU else AiConfig.upscaleAcceleration
        val key = "models_${files.joinToString("|") { "${it.name}_${it.lastModified()}" }}_${acceleration}_${AiConfig.aiThreads}"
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
    ): String {
        val color = if (intensity < 0f) "n" else (intensity * 100).roundToInt().toString()
        val overlayStamp = if (intensity < 0f) "" else "_ov${DEFAULT_COLORIZE_FILTER_ALPHA}_post"
        val upscaleStamp = if (upscale) "${upscaleSignature()}_${AiConfig.upscaleMaxOutputPixels / 1_000_000}" else "n"
        val finalPassStamp = "_f${if (AiConfig.upscaleFinalPassEnabled) "1" else "0"}${if (AiConfig.upscaleFinalPassKeepSize) "k" else "g"}${AiConfig.upscaleFinalPassMaxPixels / 1_000_000}"
        return "${imageHash}_c${color}${overlayStamp}${if (sam) "s" else ""}_${colorModel.length()}_u${upscaleStamp}_s$shrinkSide${finalPassStamp}_t${(AiConfig.saturation * 100).roundToInt()}"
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

    private fun chromaFile(context: Context, imageHash: String, model: File): File =
        File(File(context.cacheDir, CHROMA_CACHE_DIR), imageHash + "_" + model.length() + (if (samActive(context)) "_sam" else "") + "_v2")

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
