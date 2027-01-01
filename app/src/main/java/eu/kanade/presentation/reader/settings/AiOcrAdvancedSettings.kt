package eu.kanade.presentation.reader.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * How the text of a page is found and read, how the translation is fitted in the bubbles and how boxes
 * of text are joined. Folded until opened. These settings can belong to one manga, like the other
 * translation settings.
 */
@Composable
internal fun OcrAdvancedSection(prefs: AiPrefs) {
    AdvancedSettings(
        changed = ocrTuningPrefs(prefs),
        title = stringResource(MR.strings.ai_ocr_advanced_title),
    ) {
        SettingsCard { TextReadingSettings(prefs) }
        SettingsCard { WordFitSettings(prefs) }
        SettingsCard { MergeSettings(prefs) }
    }
}

/** Finding the lettering on the page: contrast filter, the Paddle options and the bubble detector. */
@Composable
private fun TextReadingSettings(prefs: AiPrefs) {
    val bubbleDetector by prefs.translateBubbleDetector.collectAsState()

    HeadingItem(MR.strings.ai_section_text_reading)
    CheckboxItem(
        label = stringResource(MR.strings.ai_ocr_contrast_filter),
        pref = prefs.translateOcrFilter,
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_ocr_paddle_sharpen),
        pref = prefs.translatePaddleSharpen,
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_ocr_paddle_limit_upscale),
        pref = prefs.translatePaddleLimitUpscale,
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_ocr_on_original),
        pref = prefs.translateOcrOnOriginal,
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_ocr_bubble_detector),
        pref = prefs.translateBubbleDetector,
    )
    if (bubbleDetector) {
        CheckboxItem(
            label = stringResource(MR.strings.ai_ocr_bubble_free_text),
            pref = prefs.translateBubbleFreeText,
        )
        PrefSlider(
            label = stringResource(MR.strings.ai_ocr_bubble_covered),
            pref = prefs.translateBubbleCovered,
            range = 10..90,
        ) { "$it%" }
        CheckboxItem(
            label = stringResource(MR.strings.ai_ocr_bubble_first),
            pref = prefs.translateBubbleFirst,
        )
        PrefSlider(
            label = stringResource(MR.strings.ai_ocr_bubble_full_cover),
            pref = prefs.translateBubbleFullCover,
            range = 30..100,
        ) { "$it%" }
    }
}

/** Fitting the translation in the bubbles: the text size, keeping words whole, widening and trimming. */
@Composable
private fun WordFitSettings(prefs: AiPrefs) {
    val wordFit by prefs.translateWordFit.collectAsState()

    HeadingItem(MR.strings.ai_wordfit_title)
    CheckboxItem(
        label = stringResource(MR.strings.ai_wordfit_enabled),
        pref = prefs.translateWordFit,
    )
    // these are used whether or not words are kept whole
    PrefSlider(
        label = stringResource(MR.strings.ai_wordfit_min_text_px),
        pref = prefs.translateMinTextPx,
        range = MIN_TEXT_PX_RANGE,
    ) { "$it px" }
    PrefSlider(
        label = stringResource(MR.strings.ai_translate_collision_padding),
        pref = prefs.translateCollisionPadding,
        range = 100..200,
        hint = stringResource(MR.strings.ai_translate_collision_padding_hint),
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_bubble_trim),
        pref = prefs.translateBubbleTrim,
        range = 0..100,
    ) { "$it%" }
    if (wordFit) {
        PrefSlider(
            label = stringResource(MR.strings.ai_wordfit_min_size),
            pref = prefs.translateWordFitMinSize,
            range = 40..200,
        ) { "$it%" }
        PrefSlider(
            label = stringResource(MR.strings.ai_wordfit_max_expand),
            pref = prefs.translateWordFitMaxExpand,
            range = 0..150,
        ) { "$it%" }
        SettingsNote(stringResource(MR.strings.ai_wordfit_note))
    }
}

/** How strongly boxes of text that are close to each other are joined into one bubble. */
@Composable
private fun MergeSettings(prefs: AiPrefs) {
    HeadingItem(MR.strings.ai_merge_title)
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_gap),
        pref = prefs.translateMergeGap,
        range = 0..300,
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_h_in_h),
        pref = prefs.translateMergeHInH,
        range = 0..300,
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_v_in_h),
        pref = prefs.translateMergeVInH,
        range = 0..300,
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_v_in_v),
        pref = prefs.translateMergeVInV,
        range = 0..300,
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_h_in_v),
        pref = prefs.translateMergeHInV,
        range = 0..300,
    ) { "$it%" }
    SettingsNote(stringResource(MR.strings.ai_merge_axes_note))
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_align),
        pref = prefs.translateMergeAlign,
        range = 50..200,
    ) { "$it%" }
    PrefSlider(
        label = stringResource(MR.strings.ai_merge_angle),
        pref = prefs.translateMergeAngle,
        range = 0..45,
    ) { "$it°" }
    SettingsNote(stringResource(MR.strings.ai_merge_note))
}

/** The options and sliders of the text reading and fitting settings that the reset button puts back. */
internal fun ocrTuningPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.translateOcrFilter,
    prefs.translatePaddleSharpen,
    prefs.translatePaddleLimitUpscale,
    prefs.translateOcrOnOriginal,
    prefs.translateBubbleDetector,
    prefs.translateBubbleFreeText,
    prefs.translateBubbleCovered,
    prefs.translateBubbleFirst,
    prefs.translateBubbleFullCover,
    prefs.translateHybridPaddleBox,
    prefs.translateWordFit,
    prefs.translateMinTextPx,
    prefs.translateCollisionPadding,
    prefs.translateBubbleTrim,
    prefs.translateWordFitMinSize,
    prefs.translateWordFitMaxExpand,
    prefs.translateMergeGap,
    prefs.translateMergeAlign,
    prefs.translateMergeAngle,
    prefs.translateMergeHInH,
    prefs.translateMergeVInH,
    prefs.translateMergeVInV,
    prefs.translateMergeHInV,
)

/** How the reader shows a page while it is being processed. General settings, not per manga. */
@Composable
internal fun AiDisplaySection(prefs: AiPrefs) {
    val showOriginal by prefs.aiShowOriginalFirst.collectAsState()

    SettingsCard {
        HeadingItem(MR.strings.ai_display_section_title)
        CheckboxItem(
            label = stringResource(MR.strings.ai_display_show_original_first),
            pref = prefs.aiShowOriginalFirst,
        )
        if (showOriginal) {
            ScaledPrefSlider(
                label = stringResource(MR.strings.ai_display_preview_delay),
                pref = prefs.aiPreviewDelayMs,
                unit = DELAY_STEP_MS,
                range = 0..DELAY_MAX_STEPS,
            ) { "$it ms" }
            CheckboxItem(
                label = stringResource(MR.strings.ai_display_processing_indicator),
                pref = prefs.aiProcessingIndicator,
            )
        }
    }
}

/** The options of the page display, for the reset button of the performance screen. */
internal fun displayTuningPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.aiShowOriginalFirst,
    prefs.aiPreviewDelayMs,
    prefs.aiProcessingIndicator,
)

private val MIN_TEXT_PX_RANGE = 6..40
private const val DELAY_STEP_MS = 50
private const val DELAY_MAX_STEPS = 20
