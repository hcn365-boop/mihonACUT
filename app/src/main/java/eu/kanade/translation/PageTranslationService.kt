package eu.kanade.translation

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.translation.TranslationStore.Kind
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.translator.TextTranslator
import eu.kanade.translation.translator.TextTranslatorLanguage
import eu.kanade.translation.translator.TranslatorSettings
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * How pages are grouped into translator requests. A request is sent as soon as one limit is reached,
 * or when the oldest waiting page has waited [maxWaitMillis].
 */
data class BatchLimits(
    val maxPages: Int = 4,
    val maxChars: Int = 3000,
    val maxWaitMillis: Long = 8_000,
)

/**
 * Gives the translated text blocks of pages, doing as little work as possible:
 *  1. the page is already translated and stored: return it;
 *  2. its OCR is stored but not the translation: only translate;
 *  3. nothing is stored: OCR, then translate.
 * Each result is saved as soon as it exists, so nothing is lost if the app is closed.
 *
 * Pages that need translating are collected and sent together (see [BatchLimits]), because one page
 * often has only a few short bubbles and a request per page wastes time and API quota.
 * - [enqueue] is for pages that are not on screen yet: it returns at once and the page is sent later.
 * - [translateNow] is for the page being read: it sends everything waiting right away and returns its result.
 */
object PageTranslationService {

    private class Pending(
        val context: Context,
        val name: String,
        val page: PageTranslation,
        val settings: TranslatorSettings,
    ) {
        val done = CompletableDeferred<PageTranslation?>()
        val chars: Int = page.blocks.sumOf { it.text.length }
        val createdNs: Long = System.nanoTime()
    }

    private sealed interface Prepared {
        class Ready(val page: PageTranslation?) : Prepared
        class Waiting(val entry: Pending) : Prepared
    }

    private const val TRACE_ID_LENGTH = 8
    private const val NS_PER_MS = 1_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ocrMutex = Mutex()
    private val translateMutex = Mutex()
    private val pendingLock = Any()
    private val pending = LinkedHashMap<String, Pending>()
    private var timer: Job? = null

    private var ocrSession: OcrSession? = null
    private var ocrSessionKey = ""
    private var translator: TextTranslator? = null
    private var translatorSettings: TranslatorSettings? = null

    /** For a page that is not on screen yet. Returns once the page is stored or waiting to be sent. */
    suspend fun enqueue(
        context: Context,
        settings: TranslatorSettings,
        ocrMode: OcrMode,
        imageHash: String,
        limits: BatchLimits,
        loadBitmap: () -> Bitmap?,
    ) {
        if (prepare(context.applicationContext, settings, ocrMode, imageHash, loadBitmap) !is Prepared.Waiting) return
        val full = synchronized(pendingLock) {
            pending.size >= limits.maxPages || pending.values.sumOf { it.chars } >= limits.maxChars
        }
        if (full) scope.launch { flush(limits) } else scheduleFlush(limits)
    }

    /**
     * Like [enqueue], but returns something to wait for: it completes with the translated page (or null when
     * the page has no text) once the translation is stored, and fails if the translator failed.
     */
    suspend fun enqueueTracked(
        context: Context,
        settings: TranslatorSettings,
        ocrMode: OcrMode,
        imageHash: String,
        limits: BatchLimits,
        loadBitmap: () -> Bitmap?,
    ): Deferred<PageTranslation?> =
        when (val prepared = prepare(context.applicationContext, settings, ocrMode, imageHash, loadBitmap)) {
            is Prepared.Ready -> CompletableDeferred(prepared.page)
            is Prepared.Waiting -> {
                val full = synchronized(pendingLock) {
                    pending.size >= limits.maxPages || pending.values.sumOf { it.chars } >= limits.maxChars
                }
                if (full) scope.launch { flush(limits) } else scheduleFlush(limits)
                prepared.entry.done
            }
        }

    /**
     * For the page being read: sends it together with every page already waiting, without waiting for
     * more. The request runs on its own, so leaving the page does not cancel it for the others.
     *
     * @param loadBitmap the decoded page; only called when OCR is needed. The caller owns the bitmap.
     * @return the page's blocks with translations, or null if the page has no text
     */
    suspend fun translateNow(
        context: Context,
        settings: TranslatorSettings,
        ocrMode: OcrMode,
        imageHash: String,
        limits: BatchLimits,
        loadBitmap: () -> Bitmap?,
    ): PageTranslation? {
        return when (val prepared = prepare(context.applicationContext, settings, ocrMode, imageHash, loadBitmap)) {
            is Prepared.Ready -> prepared.page
            is Prepared.Waiting -> {
                scope.launch { flush(limits, first = prepared.entry) }
                prepared.entry.done.await()?.takeIf { it.blocks.isNotEmpty() }
            }
        }
    }

    /** Sends whatever is waiting, for example when the preload queue has run out of pages. */
    fun flushNow(limits: BatchLimits) {
        scope.launch { flush(limits) }
    }

    /** Releases the OCR engines and the translator (for example when the reader is closed). */
    suspend fun release() {
        ocrMutex.withLock {
            ocrSession?.close()
            ocrSession = null
            ocrSessionKey = ""
        }
        translateMutex.withLock {
            translator?.close()
            translator = null
            translatorSettings = null
        }
    }

    /** Looks the page up in the store, running OCR if needed. Never waits for a translator. */
    private suspend fun prepare(
        context: Context,
        settings: TranslatorSettings,
        ocrMode: OcrMode,
        imageHash: String,
        loadBitmap: () -> Bitmap?,
    ): Prepared = PipelineTrace.page(
        id = imageHash.take(TRACE_ID_LENGTH),
        title = "mode=${ocrMode.name} from=${settings.from.name}",
    ) {
        prepareUntraced(context, settings, ocrMode, imageHash, loadBitmap)
    }

    private suspend fun prepareUntraced(
        context: Context,
        settings: TranslatorSettings,
        ocrMode: OcrMode,
        imageHash: String,
        loadBitmap: () -> Bitmap?,
    ): Prepared {
        val translationConfig = AiConfig.translation
        val resolvedAuto = translationConfig?.let { cfg ->
            AutoLanguage.resolve(
                fallback = settings.from,
                options = cfg.auto,
                title = AiConfig.mangaTitle,
                sourceLang = AiConfig.mangaSourceLang,
            )
        }
        val isDefinitive = resolvedAuto?.definitive == true
        val initialFrom = if (resolvedAuto != null && (translationConfig.auto.enabled || isDefinitive)) {
            resolvedAuto.language
        } else {
            settings.from
        }
        val effectiveInitialSettings = if (initialFrom == settings.from) {
            settings
        } else {
            settings.copy(from = initialFrom)
        }

        val filter = translationConfig?.filter
        val skipSame = filter?.skipSameLanguage == true && !AiConfig.forceTranslate(MangaTranslationContext.mangaId)

        // The page is already in the target language, and nobody asked for a translation.
        if (skipSame && isSameLanguage(effectiveInitialSettings.from, effectiveInitialSettings.to)) {
            return Prepared.Ready(null)
        }

        // The text found on a page is saved after the boxes were found and merged, so a change of those settings
        // gives pages a new name (the usual settings keep the usual name, and the pages already read).
        val ocrSignature = AiConfig.translation?.ocrSignature().orEmpty()
        val ocrKeyParts = listOf(effectiveInitialSettings.from.name, ocrMode.name) +
            listOfNotNull(ocrSignature.takeIf { it.isNotEmpty() })
        val ocrName = "${imageHash}_${TranslationStore.key(*ocrKeyParts.toTypedArray())}"

        // ربط مفتاح الكاش صراحةً بلغة الهدف (Target Language) لضمان عدم تداخل الترجمات القديمة عند تغيير اللغة
        val targetLangCode = effectiveInitialSettings.to.name
        val translationName = "${ocrName}_lang_${targetLangCode}_${TranslationStore.key(effectiveInitialSettings.to.name, effectiveInitialSettings.engine.name, effectiveInitialSettings.model, filter?.signature.orEmpty())}"

        val storedTranslation = PipelineTrace.step("cache.translated", { if (it != null) "hit" else "miss" }) {
            TranslationStore.load(context, Kind.TRANSLATED, translationName)
        }
        storedTranslation?.let {
            return Prepared.Ready(it.takeIf { page -> page.blocks.isNotEmpty() })
        }
        synchronized(pendingLock) { pending[translationName] }?.let { return Prepared.Waiting(it) }

        // لا يتم تشغيل فحص لغة الصفحة بعد القراءة إذا نجح إيجاد اللغة من العنوان أو المصدر أو كان الخيار مطفأً
        val confirm = translationConfig?.auto?.confirmPerPage == true && !isDefinitive

        // A stored OCR result is read without the lock: it must not wait for the OCR of another page.
        val storedOcr = PipelineTrace.step("cache.ocr", { if (it != null) "hit" else "miss" }) {
            TranslationStore.load(context, Kind.OCR, ocrName)
        }
        val ocrPage = storedOcr ?: run {
            val waitStartNs = System.nanoTime()
            ocrMutex.withLock {
                PipelineTrace.note(
                    "ocr.mutex.wait",
                    "time spent waiting for the page being read before this one",
                    (System.nanoTime() - waitStartNs) / NS_PER_MS,
                )
                TranslationStore.load(context, Kind.OCR, ocrName) ?: run {
                    val bitmap = PipelineTrace.step("load.bitmap", { "${it?.width}x${it?.height}" }) {
                        loadBitmap()
                    } ?: return Prepared.Ready(null)
                    var language = effectiveInitialSettings.from
                    val firstSession = PipelineTrace.step("ocr.session") { session(context, language, ocrMode) }
                    var found = PipelineTrace.step("ocr.extract", { "blocks=${it?.blocks?.size ?: 0}" }) {
                        firstSession.extractor.extract(bitmap)
                    }
                    if (confirm && found != null) {
                        val readText = found.blocks.joinToString("\n") { it.text }
                        val detected = PipelineTrace.step("ocr.langcheck", { "language=${it?.name}" }) {
                            OcrLanguageCheck.detect(readText)
                        }
                        if (detected != null && detected != language) {
                            // The text is in another language than expected: read the page again with the right one.
                            val againSession = session(context, detected, ocrMode)
                            val again = PipelineTrace.step("ocr.extract.again", { "blocks=${it?.blocks?.size ?: 0}" }) {
                                againSession.extractor.extract(bitmap)
                            }
                            if (again != null) {
                                found = again
                                language = detected
                            }
                        }
                    }
                    PipelineTrace.step("store.save.ocr") {
                        TranslationStore.saveText(context, Kind.LANGUAGE, ocrName, language.name)
                        val result = found ?: PageTranslation(
                            imgWidth = bitmap.width.toFloat(),
                            imgHeight = bitmap.height.toFloat(),
                        )
                        TranslationStore.save(context, Kind.OCR, ocrName, result)
                        result
                    }
                }
            }
        }

        // Remove the bubbles the filters do not want. The stored OCR result itself is not changed.
        val page = PipelineTrace.step("filter", { "blocks=${it.blocks.size}" }) {
            if (filter != null) PageFilter.apply(ocrPage, filter) else ocrPage
        }
        if (page.blocks.isEmpty()) {
            TranslationStore.save(context, Kind.TRANSLATED, translationName, page)
            return Prepared.Ready(null)
        }
        val usedName = TranslationStore.loadText(context, Kind.LANGUAGE, ocrName)
        val used = TextRecognizerLanguage.entries.firstOrNull { it.name == usedName } ?: effectiveInitialSettings.from
        val effective = if (used == effectiveInitialSettings.from) {
            effectiveInitialSettings
        } else {
            effectiveInitialSettings.copy(from = used)
        }

        // The language check after OCR may have found that the page is already in the target language.
        if (skipSame && isSameLanguage(effective.from, effective.to)) return Prepared.Ready(null)

        val entry = synchronized(pendingLock) {
            pending.getOrPut(translationName) { Pending(context, translationName, page, effective) }
        }
        PipelineTrace.note("queued.for.translation", "blocks=${page.blocks.size} chars=${entry.chars}")
        return Prepared.Waiting(entry)
    }

    private fun isSameLanguage(
        from: TextRecognizerLanguage,
        to: TextTranslatorLanguage,
    ): Boolean {
        if (from.name.equals(to.name, ignoreCase = true)) return true
        val fromKey = normalizeLanguageKey(from.code, from.name, from.label)
        val toKey = normalizeLanguageKey(to.code, to.name, to.label)
        return fromKey.isNotEmpty() && fromKey == toKey
    }

    private fun normalizeLanguageKey(vararg values: String?): String {
        for (raw in values) {
            val primary = raw
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.substringBefore("-")
                ?.substringBefore("_")
                ?.substringBefore(";")
                ?.substringBefore(",")
                ?.substringBefore("(")
                ?.trim()
                .orEmpty()
            if (primary.isEmpty()) continue
            val alphaOnly = primary.filter { it.isLetter() }
            if (alphaOnly.length >= 2) {
                return alphaOnly.take(2)
            }
            if (alphaOnly.isNotEmpty()) {
                return alphaOnly
            }
        }
        return ""
    }

    /** Starts a timer so a page never waits longer than [BatchLimits.maxWaitMillis]. */
    private fun scheduleFlush(limits: BatchLimits) {
        synchronized(pendingLock) {
            if (timer?.isActive == true) return
            timer = scope.launch {
                delay(limits.maxWaitMillis)
                flush(limits)
            }
        }
    }

    /**
     * Sends everything that waits. [first] is the page the reader is waiting for: it is sent alone and before the
     * others, so it never waits for the requests of pages that are not on screen.
     */
    private suspend fun flush(limits: BatchLimits, first: Pending? = null) {
        translateMutex.withLock {
            var entries = synchronized(pendingLock) { pending.values.toList().also { pending.clear() } }
            if (first != null && entries.any { it === first }) {
                translateChunk(first.settings, listOf(first))
                entries = entries.filter { it !== first }
            }
            for ((settings, group) in entries.groupBy { it.settings }) {
                for (chunk in chunks(group, limits)) translateChunk(settings, chunk)
            }
        }
    }

    /** Splits waiting pages into requests of at most maxPages pages and about maxChars characters. */
    private fun chunks(entries: List<Pending>, limits: BatchLimits): List<List<Pending>> {
        val result = mutableListOf<MutableList<Pending>>()
        var chars = 0
        for (entry in entries) {
            val current = result.lastOrNull()
            if (current == null || current.size >= limits.maxPages || chars + entry.chars > limits.maxChars) {
                // A single page above the character limit still goes alone.
                result.add(mutableListOf(entry))
                chars = entry.chars
            } else {
                current.add(entry)
                chars += entry.chars
            }
        }
        return result
    }

    private suspend fun translateChunk(settings: TranslatorSettings, chunk: List<Pending>) {
        val pages = LinkedHashMap<String, PageTranslation>()
        chunk.forEach { pages[it.name] = it.page }
        val startNs = System.nanoTime()
        // how long the oldest page of the request waited for it (the batch limits and the other requests)
        val queuedMs = chunk.maxOf { (startNs - it.createdNs) / NS_PER_MS }
        try {
            val activeTranslator = translator(settings)
            val builtNs = System.nanoTime()
            activeTranslator.translate(pages)
            val requestedNs = System.nanoTime()
            chunk.forEach {
                TranslationStore.save(it.context, Kind.TRANSLATED, it.name, it.page)
                it.done.complete(it.page)
            }
            val savedNs = System.nanoTime()
            PipelineTrace.event(
                "translate pages=${chunk.joinToString(",") { it.name.take(TRACE_ID_LENGTH) }} " +
                    "blocks=${chunk.sumOf { it.page.blocks.size }} chars=${chunk.sumOf { it.chars }} " +
                    "engine=${settings.engine.name} queued=${queuedMs}ms build=${(builtNs - startNs) / NS_PER_MS}ms " +
                    "request=${(requestedNs - builtNs) / NS_PER_MS}ms save=${(savedNs - requestedNs) / NS_PER_MS}ms",
            )
        } catch (e: CancellationException) {
            chunk.forEach { it.done.cancel() }
            throw e
        } catch (e: Throwable) {
            // The pages stay untranslated and are tried again when they are opened.
            logcat(LogPriority.ERROR, e)
            PipelineTrace.event(
                "translate FAILED pages=${chunk.joinToString(",") { it.name.take(TRACE_ID_LENGTH) }} " +
                    "after ${(System.nanoTime() - startNs) / NS_PER_MS}ms: ${e.javaClass.simpleName}",
            )
            chunk.forEach { it.done.completeExceptionally(e) }
        }
    }

    private fun session(context: Context, language: TextRecognizerLanguage, mode: OcrMode): OcrSession {
        val key = "${language.name}_${mode.name}"
        val current = ocrSession
        if (current != null && key == ocrSessionKey) return current
        current?.close()
        ocrSession = null
        return OcrSession.acquire(context, language, mode).also {
            ocrSession = it
            ocrSessionKey = key
        }
    }

    private fun translator(settings: TranslatorSettings): TextTranslator {
        val current = translator
        if (current != null && settings == translatorSettings) return current
        current?.close()
        translator = null
        return settings.engine.build(settings).also {
            translator = it
            translatorSettings = settings
        }
    }
}
