package eu.kanade.tachiyomi.ui.reader.colorize

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.translation.AutoLanguage
import eu.kanade.translation.AutoLanguageOptions
import eu.kanade.translation.BatchLimits
import eu.kanade.translation.MangaTranslationContext
import eu.kanade.translation.MergeOptions
import eu.kanade.translation.OcrMode
import eu.kanade.translation.PageFilterOptions
import eu.kanade.translation.TranslationFont
import eu.kanade.translation.WordFitOptions
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.translator.TextTranslatorLanguage
import eu.kanade.translation.translator.TextTranslators
import eu.kanade.translation.translator.TranslatorSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.core.common.preference.Preference
import kotlin.math.roundToInt

/** Everything the translation stage needs, as one immutable snapshot. Null in the snapshot when it is off. */
class TranslationConfig(
    val settings: TranslatorSettings,
    val ocrMode: OcrMode,
    val font: TranslationFont,
    val limits: BatchLimits,
    /** How many pages ahead are read (OCR) and queued for translation in the background. */
    val preload: Int,
    val auto: AutoLanguageOptions,
    val filter: PageFilterOptions,
    val hybridPaddleBox: Boolean = false,
    /** ML Kit reads a grayscale copy of the page with more contrast. */
    val ocrFilter: Boolean = false,
    /** The second recognizer (Paddle) raises the contrast and sharpens each crop before reading it. */
    val paddleSharpen: Boolean = true,
    /** Small crops are not enlarged more than twice for the detection of the second recognizer. */
    val paddleLimitUpscale: Boolean = false,
    /** The text is read from the original image, at the same time as the image steps. */
    val ocrOnOriginal: Boolean = false,
    /** The bubble detector looks for text that ML Kit missed (hybrid mode). */
    val bubbleDetector: Boolean = true,
    val bubbleFreeText: Boolean = true,
    /** Detected lettering counts as already read when ML Kit's boxes cover this part of it (0..1). */
    val bubbleCoveredFraction: Float = 0.9f,
    /** The bubble detector comes first: ML Kit does not read the whole page, only the detected regions. */
    val bubbleFirst: Boolean = false,
    /** A detector region replaces a single ML Kit box when this part of the box lies inside it (0..1). */
    val bubbleFullCoverFraction: Float = 0.9f,
    /** A word of the translation is never cut across lines (see [WordFitOptions]). */
    val wordFit: Boolean = true,
    /** The smallest text size before the box is widened, as a part of the size of the original characters. */
    val wordFitMinSize: Float = 0.85f,
    /** How much wider than the original a box may become (2.0 = 100% wider). */
    val wordFitMaxExpand: Float = 2.0f,
    /** The smallest size of the translated text, in pixels. */
    val minTextPx: Int = 17,
    /** How much of the unused space of a bubble is cut away on each side, from 0 (none) to 1 (all). */
    val bubbleTrim: Float = 1.0f,
    /** How strongly boxes of text close to each other are joined into one bubble. */
    val merge: MergeOptions = MergeOptions(),
) {
    /**
     * Part of the key under which the text of a page is saved: every setting that changes what is read from a page
     * or how its text boxes are made. A change of any of them reads the pages again, instead of showing text that
     * was read with the old settings.
     */
    fun ocrSignature(): String {
        fun flag(value: Boolean) = if (value) 1 else 0
        val bubbles = "bd${flag(bubbleDetector)}${flag(bubbleFreeText)}${flag(bubbleFirst)}" +
            "_${(bubbleCoveredFraction * 100).roundToInt()}_${(bubbleFullCoverFraction * 100).roundToInt()}"
        val reading = "rd${flag(ocrFilter)}${flag(paddleSharpen)}${flag(paddleLimitUpscale)}" +
            "${flag(ocrOnOriginal)}${flag(hybridPaddleBox)}"
        val collisions = "cp${(AiConfig.translateCollisionPadding * 100).roundToInt()}"
        return listOf(merge.signature, bubbles, reading, collisions, filter.signature)
            .filter { it.isNotEmpty() }
            .joinToString("_")
    }

    fun wordFitOptions() = WordFitOptions(
        enabled = wordFit,
        minSizeFraction = wordFitMinSize,
        maxExpandFactor = wordFitMaxExpand,
        targetLanguage = settings.to,
        minTextPx = minTextPx,
        bubbleTrimFraction = bubbleTrim,
    )

    /** The settings with the page language chosen for the manga being processed (when auto language is on). */
    fun effectiveSettings(): TranslatorSettings {
        val language = AutoLanguage.resolve(
            fallback = settings.from,
            options = auto,
            title = AiConfig.mangaTitle,
            sourceLang = AiConfig.mangaSourceLang,
        ).language
        return if (language == settings.from) settings else settings.copy(from = language)
    }
}

/** All the AI settings at one moment. Never changes after it is made. */
class AiSnapshot(
    val colorizeEnabled: Boolean = false,
    val colorizeUseSam: Boolean = true,
    /** 0 = no color, 1 = model color, up to 1.2 */
    val colorizeIntensity: Float = 1.2f,
    /** Pre-colorize sharpness & color boost slider value (0..360); 0 leaves input unchanged. */
    val colorizeHueShift: Float = 0f,
    val colorizeMaxPixels: Long = 12_000_000L,
    val upscaleEnabled: Boolean = false,
    val restoreModelActive: Boolean = false,
    val upscaleRestoreModel: String = "",
    val upscaleMainModel: String = "",
    val upscaleFinalPassEnabled: Boolean = false,
    val upscaleFinalPassKeepSize: Boolean = false,
    val upscaleFinalPassMaxPixels: Long = 4_000_000L,
    val upscaleMaxPixels: Long = 3_000_000L,
    /** Upscaled pages bigger than this are scaled down: the viewer needs a full buffer per page. */
    val upscaleMaxOutputPixels: Long = 12_000_000L,
    val upscaleNormalizeEnabled: Boolean = true,
    val upscaleNormalizeSide: Int = 1279,
    /** Shrink the page by a percent (1..50) before it is processed. */
    val shrinkPercentEnabled: Boolean = false,
    val shrinkPercentValue: Int = 15,
    /** Estimated memory one page may need while being processed. Bigger pages are left as they are. */
    val memoryBudgetBytes: Long = 1024L * 1024 * 1024,
    /** Disk cache of processed pages. */
    val cacheBytes: Long = 1024L * 1024 * 1024,
    /** Pages the loader downloads ahead of the current one. */
    val pagePreload: Int = 4,
    /** Pages ahead that are colorized / upscaled in the background (used by the preload queue). */
    val colorizePreload: Int = 3,
    val upscalePreload: Int = 2,
    val colorizeAcceleration: Acceleration = Acceleration.CPU,
    val upscaleAcceleration: Acceleration = Acceleration.CPU,
    /** CPU threads for the AI models; 0 is automatic. */
    val aiThreads: Int = 0,
    /** Automatic threads: only the fast cores of the phone. */
    val aiFastCoresOnly: Boolean = true,
    /** The threads of ONNX Runtime keep working between two steps (faster, hotter). */
    val aiThreadSpinning: Boolean = true,
    val aiNnapiFp16: Boolean = false,
    val aiNnapiAcceleratorsOnly: Boolean = false,
    /** The reader shows the original page while the processed one is made. */
    val showOriginalFirst: Boolean = true,
    val previewDelayMs: Long = 0L,
    val processingIndicator: Boolean = true,
    /** Translation settings, or null when translation is off (or hidden, see [translationHidden]). */
    val translation: TranslationConfig? = null,
    /** The translation is on but hidden to show the pages as they are. Only the reader's snapshot is ever hidden. */
    val translationHidden: Boolean = false,
    val translateCollisionPadding: Float = 1.0f,
    /** 1 = colors as they are; more makes the colors of processed pages stronger. */
    val saturation: Float = 2.0f,
    /** How strongly the light filter over colorized pages is mixed in, 0 (no filter) to 255. */
    val colorizeOverlayAlpha: Int = 115,
    /** How the saturation boost holds back in bright areas, strong colors and the dark. */
    val smartSaturationParams: SmartSaturationParams = SmartSaturationParams(),
    /** The manga this snapshot is for, when it is not the one in [MangaTranslationContext] (post-download jobs). */
    val mangaTitle: String? = null,
    val mangaSourceLang: String? = null,
    /** Null: ask the manga's own switch. Otherwise this answer (post-download jobs never force). */
    val forceTranslate: Boolean? = null,
    /** The manga of a post-download job; null for the live snapshot, which uses the manga the reader has open. */
    val mangaId: Long? = null,
)

/**
 * Current AI settings, readable from anywhere (page loaders, holders, background jobs) without
 * dependency injection. By default they are the live snapshot, which follows the manga being read:
 * the general settings, or the settings of that manga when its "separate settings" box is checked
 * ([AiPrefs] decides which).
 *
 * A job can run with another snapshot through [withSnapshot]: inside it every read below gives that
 * snapshot, and the reader keeps its own settings at the same time.
 */
object AiConfig {

    @Volatile
    private var live = AiSnapshot()

    private val override = ThreadLocal<AiSnapshot?>()

    private val s: AiSnapshot
        get() = override.get() ?: live

    /** True inside [withSnapshot]: a job that is not the reader. */
    val isPost: Boolean
        get() = override.get() != null

    /** Runs [block] (and everything it calls, on any thread) with [snapshot] as the settings. */
    suspend fun <T> withSnapshot(snapshot: AiSnapshot, block: suspend () -> T): T =
        withContext(override.asContextElement(snapshot)) { block() }

    val colorizeEnabled: Boolean get() = s.colorizeEnabled
    val colorizeUseSam: Boolean get() = s.colorizeUseSam
    val colorizeIntensity: Float get() = s.colorizeIntensity
    val colorizeHueShift: Float get() = s.colorizeHueShift
    val colorizeMaxPixels: Long get() = s.colorizeMaxPixels
    val upscaleEnabled: Boolean get() = s.upscaleEnabled
    val restoreModelActive: Boolean get() = s.restoreModelActive
    val upscaleRestoreModel: String get() = s.upscaleRestoreModel
    val upscaleMainModel: String get() = s.upscaleMainModel
    val upscaleFinalPassEnabled: Boolean get() = s.upscaleFinalPassEnabled
    val upscaleFinalPassKeepSize: Boolean get() = s.upscaleFinalPassKeepSize
    val upscaleFinalPassMaxPixels: Long get() = s.upscaleFinalPassMaxPixels
    val upscaleMaxPixels: Long get() = s.upscaleMaxPixels
    val upscaleMaxOutputPixels: Long get() = s.upscaleMaxOutputPixels
    val upscaleNormalizeEnabled: Boolean get() = s.upscaleNormalizeEnabled
    val upscaleNormalizeSide: Int get() = s.upscaleNormalizeSide

    /** The percent the page is shrunk by, or 0 when that is off. */
    val shrinkPercent: Int
        get() = if (s.shrinkPercentEnabled) s.shrinkPercentValue else 0
    val memoryBudgetBytes: Long get() = s.memoryBudgetBytes
    val cacheBytes: Long get() = s.cacheBytes
    val pagePreload: Int get() = s.pagePreload
    val colorizePreload: Int get() = s.colorizePreload
    val upscalePreload: Int get() = s.upscalePreload
    val colorizeAcceleration: Acceleration get() = s.colorizeAcceleration
    val upscaleAcceleration: Acceleration get() = s.upscaleAcceleration
    val aiThreads: Int get() = s.aiThreads
    val aiFastCoresOnly: Boolean get() = s.aiFastCoresOnly
    val aiThreadSpinning: Boolean get() = s.aiThreadSpinning
    val aiNnapiFp16: Boolean get() = s.aiNnapiFp16
    val aiNnapiAcceleratorsOnly: Boolean get() = s.aiNnapiAcceleratorsOnly
    val showOriginalFirst: Boolean get() = s.showOriginalFirst
    val previewDelayMs: Long get() = s.previewDelayMs
    val processingIndicator: Boolean get() = s.processingIndicator
    val translation: TranslationConfig? get() = s.translation

    /** true: the reader shows the text of the pages as it is, while the translation stays on and saved. */
    val translationHidden: Boolean get() = s.translationHidden
    val translateCollisionPadding: Float get() = s.translateCollisionPadding
    val saturation: Float get() = s.saturation
    val colorizeOverlayAlpha: Int get() = s.colorizeOverlayAlpha
    val smartSaturationParams: SmartSaturationParams get() = s.smartSaturationParams

    /** Short side (pixels) big pages are shrunk to before upscaling, or 0 when this is off. */
    val normalizeSide: Int
        get() = if (s.upscaleNormalizeEnabled) s.upscaleNormalizeSide else 0

    /** The manga being processed: the one of the snapshot, or the one the reader has open. */
    val mangaTitle: String
        get() = s.mangaTitle.orEmpty().ifEmpty { MangaTranslationContext.title }

    /** The manga whose pages are being read or processed. Saved translations are marked with it. */
    val mangaId: Long
        get() = s.mangaId ?: MangaTranslationContext.mangaId

    val mangaSourceLang: String
        get() = s.mangaSourceLang.orEmpty().ifEmpty { MangaTranslationContext.sourceLang }

    val anyEnabled: Boolean
        get() = s.colorizeEnabled || s.upscaleEnabled || s.upscaleNormalizeEnabled || s.shrinkPercentEnabled ||
            s.upscaleFinalPassEnabled || s.translation != null ||
            (!isPost && usePostProcessed() && PostProcessStore.maybeHasResults)

    private var prefsRef: ReaderPreferences? = null
    private var viewerScope: CoroutineScope? = null
    private var onOutputChanged: (() -> Unit)? = null
    private var bindJob: Job? = null
    private var notifyJob: Job? = null

    /** False when the user turned off the use of pages processed in advance (batch processing). */
    fun usePostProcessed(): Boolean = prefsRef?.postUseProcessed?.get() != false

    /** True when the user asked to translate this manga even if the page language is the target language. */
    fun forceTranslate(mangaId: Long): Boolean =
        override.get()?.forceTranslate
            ?: (mangaId >= 0 && prefsRef?.mangaForceTranslate(mangaId)?.get() == true)

    /**
     * The snapshot of the post-download settings, for a job that processes downloaded chapters.
     * [mangaTitle] and [sourceLang] belong to the manga being processed (used by automatic language).
     */
    fun postSnapshot(prefs: ReaderPreferences, mangaId: Long, mangaTitle: String, sourceLang: String): AiSnapshot =
        snapshotFrom(
            AiPrefs(prefs, null, "_post"),
            mangaTitle,
            sourceLang,
            forceTranslate = false,
            mangaId = mangaId,
            pinLanguage = prefs.mangaPinLanguage(mangaId).get(),
        )

    /**
     * Copies the preferences now and whenever they change.
     * [onOutputChanged] runs after a change that alters how pages look, so the viewer can reload them.
     */
    fun attach(prefs: ReaderPreferences, scope: CoroutineScope, onOutputChanged: () -> Unit) {
        prefsRef = prefs
        viewerScope = scope
        this.onOutputChanged = onOutputChanged
        bindAll(notify = false)
    }

    /** Asks the viewer to reload the pages, for example after saved translations were deleted. */
    fun requestReload() {
        notifyChanged()
    }

    /** Call when the manga being read changes, so the right set of settings is used. */
    fun onMangaChanged() {
        bindAll(notify = false)
    }

    /** Several changes can come together, and reloading the pages while images are opening can crash the viewer. */
    private fun notifyChanged() {
        val scope = viewerScope ?: return
        notifyJob?.cancel()
        notifyJob = scope.launch {
            delay(600)
            onOutputChanged?.invoke()
        }
    }

    private fun bindAll(notify: Boolean) {
        val prefs = prefsRef ?: return
        val scope = viewerScope ?: return
        bindJob?.cancel()
        val job = SupervisorJob(scope.coroutineContext[Job])
        bindJob = job
        val bindScope = CoroutineScope(scope.coroutineContext + job)

        val mangaId = MangaTranslationContext.mangaId
        val own = mangaId >= 0 && prefs.mangaOverride(mangaId).get()
        val p = AiPrefs(prefs, if (own) mangaId else null)

        // A manga whose language was set by hand ignores the automatic detection of the language.
        fun pinned() = mangaId >= 0 && prefs.mangaPinLanguage(mangaId).get()

        // Every setting rebuilds the whole snapshot, so it is never half updated.
        live = snapshotFrom(p, pinLanguage = pinned())

        // The first value of a flow is not a change, and equal values are not changes either.
        fun watch(list: List<Preference<*>>, affectsOutput: Boolean) {
            list.forEach { pref ->
                pref.changes()
                    .distinctUntilChanged()
                    .drop(1)
                    .onEach {
                        live = snapshotFrom(p, pinLanguage = pinned())
                        if (affectsOutput) notifyChanged()
                    }
                    .launchIn(bindScope)
            }
        }
        watch(p.appearancePrefs, affectsOutput = true)
        watch(p.runtimePrefs, affectsOutput = false)

        // The box itself: checking or unchecking it switches every setting to the right set.
        if (mangaId >= 0) {
            prefs.mangaOverride(mangaId).changes()
                .distinctUntilChanged()
                .drop(1)
                .onEach { bindAll(notify = true) }
                .launchIn(bindScope)

            prefs.mangaForceTranslate(mangaId).changes()
                .distinctUntilChanged()
                .drop(1)
                .onEach { notifyChanged() }
                .launchIn(bindScope)

            prefs.mangaPinLanguage(mangaId).changes()
                .distinctUntilChanged()
                .drop(1)
                .onEach {
                    live = snapshotFrom(p, pinLanguage = pinned())
                    notifyChanged()
                }
                .launchIn(bindScope)
        }

        if (notify) notifyChanged()
    }

    private fun snapshotFrom(
        p: AiPrefs,
        mangaTitle: String? = null,
        sourceLang: String? = null,
        forceTranslate: Boolean? = null,
        mangaId: Long? = null,
        pinLanguage: Boolean = false,
    ): AiSnapshot {
        val upscaleOn = p.upscaleEnabled.get()
        val restoreModel = p.upscaleRestoreModel.get()
        // Only the reader hides the translation; a job that processes downloaded chapters always translates.
        val hideTranslation = mangaId == null && p.translateEnabled.get() && p.translateShowOriginal.get()
        return AiSnapshot(
            colorizeEnabled = p.colorizeEnabled.get(),
            colorizeUseSam = p.colorizeUseSam.get(),
            colorizeIntensity = p.colorizeIntensity.get() / 100f,
            colorizeHueShift = p.colorizeHueShift.get().coerceIn(0, 360).toFloat(),
            colorizeMaxPixels = p.colorizeMaxMegapixels.get() * 1_000_000L,
            upscaleEnabled = upscaleOn,
            restoreModelActive = upscaleOn && restoreModel.isNotEmpty(),
            upscaleRestoreModel = restoreModel,
            upscaleMainModel = p.upscaleMainModel.get(),
            upscaleFinalPassEnabled = p.upscaleFinalPassEnabled.get(),
            upscaleFinalPassKeepSize = p.upscaleFinalPassKeepSize.get(),
            upscaleFinalPassMaxPixels = p.upscaleFinalPassMaxMegapixels.get() * 1_000_000L,
            upscaleMaxPixels = p.upscaleMaxMegapixels.get() * 1_000_000L,
            upscaleMaxOutputPixels = p.upscaleMaxOutputMegapixels.get() * 1_000_000L,
            upscaleNormalizeEnabled = p.upscaleNormalizeEnabled.get(),
            upscaleNormalizeSide = p.upscaleNormalizeShortSide.get(),
            shrinkPercentEnabled = p.upscaleShrinkPercentEnabled.get(),
            shrinkPercentValue = p.upscaleShrinkPercent.get().coerceIn(1, 50),
            memoryBudgetBytes = p.aiMemoryBudgetMb.get() * 1024L * 1024,
            cacheBytes = p.aiCacheSizeMb.get() * 1024L * 1024,
            pagePreload = p.pagePreloadCount.get(),
            colorizePreload = p.colorizePreloadCount.get(),
            upscalePreload = p.upscalePreloadCount.get(),
            colorizeAcceleration = Acceleration.fromName(p.colorizeAcceleration.get()),
            upscaleAcceleration = Acceleration.fromName(p.upscaleAcceleration.get()),
            aiThreads = p.aiThreads.get(),
            aiFastCoresOnly = p.aiFastCoresOnly.get(),
            aiThreadSpinning = p.aiThreadSpinning.get(),
            aiNnapiFp16 = p.aiNnapiFp16.get(),
            aiNnapiAcceleratorsOnly = p.aiNnapiAcceleratorsOnly.get(),
            showOriginalFirst = p.aiShowOriginalFirst.get(),
            previewDelayMs = p.aiPreviewDelayMs.get().coerceIn(0, 2000).toLong(),
            processingIndicator = p.aiProcessingIndicator.get(),
            translation = if (hideTranslation) null else buildTranslation(p, pinLanguage),
            translationHidden = hideTranslation,
            translateCollisionPadding = p.translateCollisionPadding.get() / 100f,
            saturation = if (p.colorizeSaturationEnabled.get()) p.colorizeSaturation.get() / 100f else 1f,
            colorizeOverlayAlpha = p.colorizeOverlayAlpha.get().coerceIn(0, 255),
            smartSaturationParams = SmartSaturationParams(
                boost = p.colorizeSmartBoost.get().coerceIn(0, 100) / 100f,
                highlightStrength = p.colorizeSmartHighlightStrength.get().coerceIn(0, 100) / 100f,
                highlightStart = p.colorizeSmartHighlightStart.get().coerceIn(30, 95) / 100f,
                highlightEnd = p.colorizeSmartHighlightEnd.get().coerceIn(50, 100) / 100f,
                colorfulGuard = p.colorizeSmartColorfulGuard.get().coerceIn(0, 90) / 100f,
                shadowGuard = p.colorizeSmartShadowGuard.get().coerceIn(0, 60) / 100f,
                maxFactor = p.colorizeSmartMaxFactor.get().coerceIn(100, 200) / 100f,
                clipTarget = p.colorizeSmartClipTarget.get().coerceIn(1, 20) / 100f,
                guardFloor = p.colorizeSmartGuardFloor.get().coerceIn(20, 100) / 100f,
            ),
            mangaTitle = mangaTitle,
            mangaSourceLang = sourceLang,
            forceTranslate = forceTranslate,
            mangaId = mangaId,
        )
    }

    /** The translation settings of any set of settings (real-time, one manga's, or batch). Null when off. */
    fun translationFor(p: AiPrefs): TranslationConfig? = buildTranslation(p)

    private fun buildTranslation(p: AiPrefs, pinLanguage: Boolean = false): TranslationConfig? {
        if (!p.translateEnabled.get()) return null
        val from = p.translateFrom.get()
        val to = p.translateTo.get()
        return TranslationConfig(
            settings = TranslatorSettings(
                engine = TextTranslators.fromName(p.translationEngine.get()),
                from = TextRecognizerLanguage.entries.firstOrNull { it.name.equals(from, ignoreCase = true) }
                    ?: TextRecognizerLanguage.entries.first(),
                to = TextTranslatorLanguage.entries.firstOrNull { it.name.equals(to, ignoreCase = true) }
                    ?: TextTranslatorLanguage.entries.first(),
                model = p.translationModel.get(),
                apiKey = p.translationApiKey.get(),
                temperature = p.translationTemperature.get().toFloatOrNull() ?: 1f,
                maxOutputTokens = p.translationMaxTokens.get().toIntOrNull() ?: 8192,
                serverUrl = p.translationServerUrl.get(),
            ),
            ocrMode = OcrMode.entries.firstOrNull { it.name.equals(p.translationOcrMode.get(), ignoreCase = true) }
                ?: OcrMode.MLKIT,
            font = TranslationFont.fromName(p.translationFont.get()),
            limits = BatchLimits(
                maxPages = p.translatePagesPerRequest.get().coerceAtLeast(1),
                maxChars = p.translateMaxChars.get().coerceAtLeast(200),
                maxWaitMillis = p.translateMaxWaitSeconds.get().coerceAtLeast(1) * 1000L,
            ),
            preload = p.translatePreloadCount.get(),
            auto = if (pinLanguage) {
                // The language chosen in the settings is the one used: nothing is detected.
                AutoLanguageOptions(enabled = false, fromTitle = false, fromSource = false, confirmPerPage = false)
            } else {
                AutoLanguageOptions(
                    enabled = p.translateAutoLanguage.get(),
                    fromTitle = p.translateAutoFromTitle.get(),
                    fromSource = p.translateAutoFromSource.get(),
                    confirmPerPage = p.translateConfirmLanguage.get(),
                )
            },
            filter = PageFilterOptions(
                words = if (p.translateFilterWordsEnabled.get()) {
                    PageFilterOptions.parseWords(p.translateFilterWords.get())
                } else {
                    emptyList()
                },
                latinEnabled = p.translateLatinFilterEnabled.get(),
                latinMinLetters = p.translateLatinMinLetters.get().coerceIn(1, 10),
                keepWords = PageFilterOptions.parseWords(p.translateLatinKeepWords.get()),
                keepCommon = p.translateLatinKeepCommon.get(),
                skipSameLanguage = p.translateSkipSameLanguage.get(),
            ),
            hybridPaddleBox = p.translateHybridPaddleBox.get(),
            ocrFilter = p.translateOcrFilter.get(),
            paddleSharpen = p.translatePaddleSharpen.get(),
            paddleLimitUpscale = p.translatePaddleLimitUpscale.get(),
            ocrOnOriginal = p.translateOcrOnOriginal.get(),
            bubbleDetector = p.translateBubbleDetector.get(),
            bubbleFreeText = p.translateBubbleFreeText.get(),
            bubbleCoveredFraction = p.translateBubbleCovered.get().coerceIn(5, 95) / 100f,
            bubbleFirst = p.translateBubbleFirst.get(),
            bubbleFullCoverFraction = p.translateBubbleFullCover.get().coerceIn(30, 100) / 100f,
            wordFit = p.translateWordFit.get(),
            wordFitMinSize = p.translateWordFitMinSize.get().coerceIn(40, 200) / 100f,
            wordFitMaxExpand = 1f + p.translateWordFitMaxExpand.get().coerceIn(0, 150) / 100f,
            minTextPx = p.translateMinTextPx.get().coerceIn(6, 40),
            bubbleTrim = p.translateBubbleTrim.get().coerceIn(0, 100) / 100f,
            merge = MergeOptions(
                gapScale = p.translateMergeGap.get().coerceIn(0, 300) / 100f,
                alignScale = p.translateMergeAlign.get().coerceIn(50, 200) / 100f,
                angleTolerance = p.translateMergeAngle.get().coerceIn(0, 45).toFloat(),
                horizontalInHorizontal = p.translateMergeHInH.get().coerceIn(0, 300) / 100f,
                verticalInHorizontal = p.translateMergeVInH.get().coerceIn(0, 300) / 100f,
                verticalInVertical = p.translateMergeVInV.get().coerceIn(0, 300) / 100f,
                horizontalInVertical = p.translateMergeHInV.get().coerceIn(0, 300) / 100f,
            ),
        )
    }
}
