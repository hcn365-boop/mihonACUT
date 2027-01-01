package eu.kanade.tachiyomi.ui.reader.colorize

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import tachiyomi.core.common.preference.Preference

/**
 * The AI settings, in one of three sets: the general ones, the copy that belongs to one manga ([mangaId]),
 * or the copy used for post-download processing ([scope] "_post").
 *
 * Settings that describe how a manga should look (colorize, upscale, translation, language...) can be
 * kept per manga. Settings that belong to the phone or to a service account (memory, cache, threads,
 * hardware, model links, API key, server, request limits) are always the general ones.
 */
class AiPrefs(
    private val base: ReaderPreferences,
    private val mangaId: Long?,
    scope: String? = null,
) {

    /** Added to the key of every setting that can be kept apart; null for the general settings. */
    private val suffix: String? = scope ?: mangaId?.let { "_m$it" }

    private fun <T> own(pref: Preference<T>): Preference<T> =
        if (suffix != null) base.scoped(pref, suffix) else pref

    // region Can belong to one manga

    val colorizeEnabled: Preference<Boolean> = own(base.colorizeEnabled)
    val colorizeIntensity: Preference<Int> = own(base.colorizeIntensity)
    val colorizeHueShift: Preference<Int> = own(base.colorizeHueShift)
    val colorizeMaxMegapixels: Preference<Int> = own(base.colorizeMaxMegapixels)
    val colorizePreloadCount: Preference<Int> = own(base.colorizePreloadCount)
    val colorizeUseSam: Preference<Boolean> = own(base.colorizeUseSam)
    val colorizeSaturationEnabled: Preference<Boolean> = own(base.colorizeSaturationEnabled)
    val colorizeSaturation: Preference<Int> = own(base.colorizeSaturation)
    val colorizeOverlayAlpha: Preference<Int> = own(base.colorizeOverlayAlpha)
    val colorizeSmartBoost: Preference<Int> = own(base.colorizeSmartBoost)
    val colorizeSmartHighlightStrength: Preference<Int> = own(base.colorizeSmartHighlightStrength)
    val colorizeSmartHighlightStart: Preference<Int> = own(base.colorizeSmartHighlightStart)
    val colorizeSmartHighlightEnd: Preference<Int> = own(base.colorizeSmartHighlightEnd)
    val colorizeSmartColorfulGuard: Preference<Int> = own(base.colorizeSmartColorfulGuard)
    val colorizeSmartShadowGuard: Preference<Int> = own(base.colorizeSmartShadowGuard)
    val colorizeSmartMaxFactor: Preference<Int> = own(base.colorizeSmartMaxFactor)
    val colorizeSmartClipTarget: Preference<Int> = own(base.colorizeSmartClipTarget)
    val colorizeSmartGuardFloor: Preference<Int> = own(base.colorizeSmartGuardFloor)

    val upscaleEnabled: Preference<Boolean> = own(base.upscaleEnabled)
    val upscaleRestoreModel: Preference<String> = own(base.upscaleRestoreModel)
    val upscaleMainModel: Preference<String> = own(base.upscaleMainModel)
    val upscaleMaxMegapixels: Preference<Int> = own(base.upscaleMaxMegapixels)
    val upscaleMaxOutputMegapixels: Preference<Int> = own(base.upscaleMaxOutputMegapixels)
    val upscaleNormalizeEnabled: Preference<Boolean> = own(base.upscaleNormalizeEnabled)
    val upscaleNormalizeShortSide: Preference<Int> = own(base.upscaleNormalizeShortSide)
    val upscaleShrinkPercentEnabled: Preference<Boolean> = own(base.upscaleShrinkPercentEnabled)
    val upscaleShrinkPercent: Preference<Int> = own(base.upscaleShrinkPercent)
    val upscalePreloadCount: Preference<Int> = own(base.upscalePreloadCount)
    val upscaleFinalPassEnabled: Preference<Boolean> = own(base.upscaleFinalPassEnabled)
    val upscaleFinalPassKeepSize: Preference<Boolean> = own(base.upscaleFinalPassKeepSize)
    val upscaleFinalPassMaxMegapixels: Preference<Int> = own(base.upscaleFinalPassMaxMegapixels)

    val translateEnabled: Preference<Boolean> = own(base.translateEnabled)
    val translateFrom: Preference<String> = own(base.translateFrom)
    val translateTo: Preference<String> = own(base.translateTo)
    val translationEngine: Preference<String> = own(base.translationEngine)
    val translationOcrMode: Preference<String> = own(base.translationOcrMode)
    val translateHybridPaddleBox: Preference<Boolean> = own(base.translateHybridPaddleBox)
    val translationFont: Preference<String> = own(base.translationFont)
    val translatePreloadCount: Preference<Int> = own(base.translatePreloadCount)
    val translateAutoLanguage: Preference<Boolean> = own(base.translateAutoLanguage)
    val translateAutoFromTitle: Preference<Boolean> = own(base.translateAutoFromTitle)
    val translateAutoFromSource: Preference<Boolean> = own(base.translateAutoFromSource)
    val translateConfirmLanguage: Preference<Boolean> = own(base.translateConfirmLanguage)
    val translateCollisionPadding: Preference<Int> = own(base.translateCollisionPadding)
    val translateFilterWordsEnabled: Preference<Boolean> = own(base.translateFilterWordsEnabled)
    val translateFilterWords: Preference<String> = own(base.translateFilterWords)
    val translateLatinFilterEnabled: Preference<Boolean> = own(base.translateLatinFilterEnabled)
    val translateLatinMinLetters: Preference<Int> = own(base.translateLatinMinLetters)
    val translateSkipSameLanguage: Preference<Boolean> = own(base.translateSkipSameLanguage)
    val translateLatinKeepWords: Preference<String> = own(base.translateLatinKeepWords)
    val translateLatinKeepCommon: Preference<Boolean> = own(base.translateLatinKeepCommon)
    val translateOcrFilter: Preference<Boolean> = own(base.translateOcrFilter)
    val translatePaddleSharpen: Preference<Boolean> = own(base.translatePaddleSharpen)
    val translatePaddleLimitUpscale: Preference<Boolean> = own(base.translatePaddleLimitUpscale)
    val translateOcrOnOriginal: Preference<Boolean> = own(base.translateOcrOnOriginal)
    val translateBubbleDetector: Preference<Boolean> = own(base.translateBubbleDetector)
    val translateBubbleFreeText: Preference<Boolean> = own(base.translateBubbleFreeText)
    val translateBubbleCovered: Preference<Int> = own(base.translateBubbleCovered)
    val translateBubbleFirst: Preference<Boolean> = own(base.translateBubbleFirst)
    val translateBubbleFullCover: Preference<Int> = own(base.translateBubbleFullCover)
    val translateWordFit: Preference<Boolean> = own(base.translateWordFit)
    val translateWordFitMinSize: Preference<Int> = own(base.translateWordFitMinSize)
    val translateWordFitMaxExpand: Preference<Int> = own(base.translateWordFitMaxExpand)
    val translateMinTextPx: Preference<Int> = own(base.translateMinTextPx)
    val translateBubbleTrim: Preference<Int> = own(base.translateBubbleTrim)
    val translateMergeGap: Preference<Int> = own(base.translateMergeGap)
    val translateMergeAlign: Preference<Int> = own(base.translateMergeAlign)
    val translateMergeAngle: Preference<Int> = own(base.translateMergeAngle)
    val translateMergeHInH: Preference<Int> = own(base.translateMergeHInH)
    val translateMergeVInH: Preference<Int> = own(base.translateMergeVInH)
    val translateMergeVInV: Preference<Int> = own(base.translateMergeVInV)
    val translateMergeHInV: Preference<Int> = own(base.translateMergeHInV)

    fun forceTranslate(mangaId: Long): Preference<Boolean> = base.mangaForceTranslate(mangaId)

    /** The language chosen in the settings is used for this manga; automatic detection is left out. */
    fun pinLanguage(mangaId: Long): Preference<Boolean> = base.mangaPinLanguage(mangaId)

    // endregion

    // region Always general

    val colorizeModelUrl: Preference<String> = base.colorizeModelUrl
    val upscaleModelsBaseUrl: Preference<String> = base.upscaleModelsBaseUrl
    val colorizeAcceleration: Preference<String> = base.colorizeAcceleration
    val upscaleAcceleration: Preference<String> = base.upscaleAcceleration
    val aiThreads: Preference<Int> = base.aiThreads
    val translateShowOriginal: Preference<Boolean> = base.translateShowOriginal
    val aiFastCoresOnly: Preference<Boolean> = base.aiFastCoresOnly
    val aiThreadSpinning: Preference<Boolean> = base.aiThreadSpinning
    val aiNnapiFp16: Preference<Boolean> = base.aiNnapiFp16
    val aiNnapiAcceleratorsOnly: Preference<Boolean> = base.aiNnapiAcceleratorsOnly
    val aiShowOriginalFirst: Preference<Boolean> = base.aiShowOriginalFirst
    val aiPreviewDelayMs: Preference<Int> = base.aiPreviewDelayMs
    val aiProcessingIndicator: Preference<Boolean> = base.aiProcessingIndicator
    val aiMemoryBudgetMb: Preference<Int> = base.aiMemoryBudgetMb
    val aiCacheSizeMb: Preference<Int> = base.aiCacheSizeMb
    val pagePreloadCount: Preference<Int> = base.pagePreloadCount
    val translationModel: Preference<String> = base.translationModel
    val translationApiKey: Preference<String> = base.translationApiKey
    val translationTemperature: Preference<String> = base.translationTemperature
    val translationMaxTokens: Preference<String> = base.translationMaxTokens
    val translationServerUrl: Preference<String> = base.translationServerUrl
    val translatePagesPerRequest: Preference<Int> = own(base.translatePagesPerRequest)
    val translateMaxChars: Preference<Int> = own(base.translateMaxChars)
    val translateMaxWaitSeconds: Preference<Int> = own(base.translateMaxWaitSeconds)

    // endregion

    /** The translation settings; any change to one of them rebuilds the translation snapshot. */
    val translationPrefs: List<Preference<*>> = listOf(
        translateEnabled, translateFrom, translateTo, translationEngine, translationOcrMode,
        translateHybridPaddleBox, translationFont, translatePreloadCount, translateAutoLanguage,
        translateAutoFromTitle, translateAutoFromSource, translateConfirmLanguage, translationModel,
        translationApiKey, translationTemperature, translationMaxTokens, translationServerUrl,
        translatePagesPerRequest, translateMaxChars, translateMaxWaitSeconds, translateCollisionPadding,
        translateFilterWordsEnabled, translateFilterWords, translateLatinFilterEnabled,
        translateLatinMinLetters, translateSkipSameLanguage, translateLatinKeepWords, translateLatinKeepCommon,
        translateOcrFilter, translatePaddleSharpen, translatePaddleLimitUpscale, translateOcrOnOriginal,
        translateBubbleDetector, translateBubbleFreeText, translateBubbleCovered,
        translateBubbleFirst, translateBubbleFullCover,
        translateWordFit, translateWordFitMinSize, translateWordFitMaxExpand,
        translateMinTextPx, translateBubbleTrim,
        translateMergeGap, translateMergeAlign, translateMergeAngle,
        translateMergeHInH, translateMergeVInH, translateMergeVInV, translateMergeHInV,
    )

    /** Settings that change how a page looks: a change reloads the pages being read. */
    val appearancePrefs: List<Preference<*>> = listOf(
        colorizeEnabled, colorizeUseSam, colorizeIntensity, colorizeHueShift, colorizeMaxMegapixels,
        colorizeSaturationEnabled, colorizeSaturation, colorizeOverlayAlpha,
        colorizeSmartBoost,
        colorizeSmartHighlightStrength,
        colorizeSmartHighlightStart,
        colorizeSmartHighlightEnd,
        colorizeSmartColorfulGuard,
        colorizeSmartShadowGuard,
        colorizeSmartMaxFactor,
        colorizeSmartClipTarget,
        colorizeSmartGuardFloor,
        upscaleEnabled, upscaleRestoreModel, upscaleMainModel, upscaleMaxMegapixels, upscaleMaxOutputMegapixels,
        upscaleNormalizeEnabled, upscaleNormalizeShortSide,
        upscaleShrinkPercentEnabled, upscaleShrinkPercent,
        upscaleFinalPassEnabled, upscaleFinalPassKeepSize, upscaleFinalPassMaxMegapixels,
        translateShowOriginal,
    ) + translationPrefs

    /** Settings of the phone and of the queues: a change does not reload pages. */
    val runtimePrefs: List<Preference<*>> = listOf(
        aiMemoryBudgetMb, aiCacheSizeMb, pagePreloadCount, colorizePreloadCount, upscalePreloadCount,
        colorizeAcceleration, upscaleAcceleration, aiThreads, aiFastCoresOnly, aiThreadSpinning,
        aiNnapiFp16, aiNnapiAcceleratorsOnly, aiShowOriginalFirst, aiPreviewDelayMs, aiProcessingIndicator,
    )

    /** Puts the settings of this scope back to their defaults. Keys, server addresses and model links are kept. */
    fun resetToDefaults() {
        fun <T> reset(pref: Preference<T>) = pref.set(pref.defaultValue())
        reset(colorizeEnabled)
        reset(colorizeIntensity)
        reset(colorizeHueShift)
        reset(colorizeMaxMegapixels)
        reset(colorizePreloadCount)
        reset(colorizeUseSam)
        reset(colorizeSaturationEnabled)
        reset(colorizeSaturation)
        reset(colorizeOverlayAlpha)
        reset(colorizeSmartBoost)
        reset(colorizeSmartHighlightStrength)
        reset(colorizeSmartHighlightStart)
        reset(colorizeSmartHighlightEnd)
        reset(colorizeSmartColorfulGuard)
        reset(colorizeSmartShadowGuard)
        reset(colorizeSmartMaxFactor)
        reset(colorizeSmartClipTarget)
        reset(colorizeSmartGuardFloor)
        reset(upscaleEnabled)
        reset(upscaleRestoreModel)
        reset(upscaleMainModel)
        reset(upscaleMaxMegapixels)
        reset(upscaleMaxOutputMegapixels)
        reset(upscaleNormalizeEnabled)
        reset(upscaleNormalizeShortSide)
        reset(upscaleShrinkPercentEnabled)
        reset(upscaleShrinkPercent)
        reset(upscalePreloadCount)
        reset(upscaleFinalPassEnabled)
        reset(upscaleFinalPassKeepSize)
        reset(upscaleFinalPassMaxMegapixels)
        reset(translateEnabled)
        reset(translateFrom)
        reset(translateTo)
        reset(translationEngine)
        reset(translationOcrMode)
        reset(translateHybridPaddleBox)
        reset(translationFont)
        reset(translatePreloadCount)
        reset(translateAutoLanguage)
        reset(translateAutoFromTitle)
        reset(translateAutoFromSource)
        reset(translateConfirmLanguage)
        reset(translatePagesPerRequest)
        reset(translateMaxChars)
        reset(translateMaxWaitSeconds)
        reset(translateCollisionPadding)
        reset(translateFilterWordsEnabled)
        reset(translateFilterWords)
        reset(translateLatinFilterEnabled)
        reset(translateLatinMinLetters)
        reset(translateSkipSameLanguage)
        reset(translateLatinKeepWords)
        reset(translateLatinKeepCommon)
        reset(translateOcrFilter)
        reset(translatePaddleSharpen)
        reset(translatePaddleLimitUpscale)
        reset(translateOcrOnOriginal)
        reset(translateBubbleDetector)
        reset(translateBubbleFreeText)
        reset(translateBubbleCovered)
        reset(translateBubbleFirst)
        reset(translateBubbleFullCover)
        reset(translateWordFit)
        reset(translateWordFitMinSize)
        reset(translateWordFitMaxExpand)
        reset(translateMinTextPx)
        reset(translateBubbleTrim)
        reset(translateMergeGap)
        reset(translateMergeAlign)
        reset(translateMergeAngle)
        reset(translateMergeHInH)
        reset(translateMergeVInH)
        reset(translateMergeVInV)
        reset(translateMergeHInV)
        // The settings of the phone and of the services are shared by every set: only the general set resets them.
        if (suffix == null) {
            reset(aiCacheSizeMb)
            reset(aiFastCoresOnly)
            reset(aiMemoryBudgetMb)
            reset(aiNnapiAcceleratorsOnly)
            reset(aiNnapiFp16)
            reset(aiPreviewDelayMs)
            reset(aiProcessingIndicator)
            reset(aiShowOriginalFirst)
            reset(aiThreadSpinning)
            reset(aiThreads)
            reset(colorizeAcceleration)
            reset(pagePreloadCount)
            reset(translateShowOriginal)
            reset(translationMaxTokens)
            reset(translationTemperature)
            reset(upscaleAcceleration)
        }
    }

    /**
     * Values for batch processing: nothing waits for the reader there, so the page limits can be wider
     * and the translation requests bigger. The limit on the size of the result stays, because the reader
     * still has to open the processed pages.
     */
    fun applyBatchDefaults() {
        val key = suffix ?: return
        fun <T> put(general: Preference<T>, value: T) = base.scoped(general, key).set(value)
        put(base.colorizeMaxMegapixels, 40)
        put(base.upscaleMaxMegapixels, 12)
        put(base.upscaleMaxOutputMegapixels, 12)
        put(base.upscaleFinalPassMaxMegapixels, 12)
        put(base.translatePagesPerRequest, 4)
        put(base.translateMaxChars, 3000)
        put(base.translateMaxWaitSeconds, 8)
    }

    /** Gives this set a copy of the general settings, so it starts from what you have now. */
    fun copyGeneralSettings() {
        val key = suffix ?: return
        fun <T> copy(general: Preference<T>) = base.scoped(general, key).set(general.get())
        copy(base.colorizeEnabled)
        copy(base.colorizeIntensity)
        copy(base.colorizeHueShift)
        copy(base.colorizeMaxMegapixels)
        copy(base.colorizePreloadCount)
        copy(base.colorizeUseSam)
        copy(base.colorizeSaturationEnabled)
        copy(base.colorizeSaturation)
        copy(base.colorizeOverlayAlpha)
        copy(base.colorizeSmartBoost)
        copy(base.colorizeSmartHighlightStrength)
        copy(base.colorizeSmartHighlightStart)
        copy(base.colorizeSmartHighlightEnd)
        copy(base.colorizeSmartColorfulGuard)
        copy(base.colorizeSmartShadowGuard)
        copy(base.colorizeSmartMaxFactor)
        copy(base.colorizeSmartClipTarget)
        copy(base.colorizeSmartGuardFloor)
        copy(base.upscaleEnabled)
        copy(base.upscaleRestoreModel)
        copy(base.upscaleMainModel)
        copy(base.upscaleMaxMegapixels)
        copy(base.upscaleMaxOutputMegapixels)
        copy(base.upscaleNormalizeEnabled)
        copy(base.upscaleNormalizeShortSide)
        copy(base.upscaleShrinkPercentEnabled)
        copy(base.upscaleShrinkPercent)
        copy(base.upscalePreloadCount)
        copy(base.upscaleFinalPassEnabled)
        copy(base.upscaleFinalPassKeepSize)
        copy(base.upscaleFinalPassMaxMegapixels)
        copy(base.translateEnabled)
        copy(base.translateFrom)
        copy(base.translateTo)
        copy(base.translationEngine)
        copy(base.translationOcrMode)
        copy(base.translateHybridPaddleBox)
        copy(base.translationFont)
        copy(base.translatePreloadCount)
        copy(base.translateAutoLanguage)
        copy(base.translateAutoFromTitle)
        copy(base.translateAutoFromSource)
        copy(base.translateConfirmLanguage)
        copy(base.translatePagesPerRequest)
        copy(base.translateMaxChars)
        copy(base.translateMaxWaitSeconds)
        copy(base.translateCollisionPadding)
        copy(base.translateFilterWordsEnabled)
        copy(base.translateFilterWords)
        copy(base.translateLatinFilterEnabled)
        copy(base.translateLatinMinLetters)
        copy(base.translateSkipSameLanguage)
        copy(base.translateLatinKeepWords)
        copy(base.translateLatinKeepCommon)
        copy(base.translateOcrFilter)
        copy(base.translatePaddleSharpen)
        copy(base.translatePaddleLimitUpscale)
        copy(base.translateOcrOnOriginal)
        copy(base.translateBubbleDetector)
        copy(base.translateBubbleFreeText)
        copy(base.translateBubbleCovered)
        copy(base.translateBubbleFirst)
        copy(base.translateBubbleFullCover)
        copy(base.translateWordFit)
        copy(base.translateWordFitMinSize)
        copy(base.translateWordFitMaxExpand)
        copy(base.translateMinTextPx)
        copy(base.translateBubbleTrim)
        copy(base.translateMergeGap)
        copy(base.translateMergeAlign)
        copy(base.translateMergeAngle)
        copy(base.translateMergeHInH)
        copy(base.translateMergeVInH)
        copy(base.translateMergeVInV)
        copy(base.translateMergeHInV)
    }
}
