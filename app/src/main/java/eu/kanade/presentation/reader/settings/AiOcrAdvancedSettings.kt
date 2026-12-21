package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * How the text of a page is found and read. These settings can belong to one manga, like the other
 * translation settings.
 */
@Composable
internal fun OcrAdvancedSection(prefs: AiPrefs) {
    val bubbleDetector by prefs.translateBubbleDetector.collectAsState()

    Text(
        text = stringResource(MR.strings.ai_ocr_advanced_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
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
        PercentSlider(
            label = stringResource(MR.strings.ai_ocr_bubble_covered),
            pref = prefs.translateBubbleCovered,
            range = 10..90,
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_ocr_bubble_first),
            pref = prefs.translateBubbleFirst,
        )
        PercentSlider(
            label = stringResource(MR.strings.ai_ocr_bubble_full_cover),
            pref = prefs.translateBubbleFullCover,
            range = 30..100,
        )
    }
    WordFitSection(prefs)
    MergeSection(prefs)
}

/** Keeps a word of the translation from being cut across lines. These settings can belong to one manga. */
@Composable
private fun WordFitSection(prefs: AiPrefs) {
    val wordFit by prefs.translateWordFit.collectAsState()

    Text(
        text = stringResource(MR.strings.ai_wordfit_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_wordfit_enabled),
        pref = prefs.translateWordFit,
    )
    // these two are used whether or not words are kept whole
    val minTextPx by prefs.translateMinTextPx.collectAsState()
    SliderItem(
        label = stringResource(MR.strings.ai_wordfit_min_text_px),
        value = minTextPx,
        valueRange = MIN_TEXT_PX_RANGE,
        valueString = "$minTextPx px",
        onChange = { prefs.translateMinTextPx.set(it) },
    )
    PercentSlider(
        label = stringResource(MR.strings.ai_bubble_trim),
        pref = prefs.translateBubbleTrim,
        range = 0..100,
    )
    if (wordFit) {
        PercentSlider(
            label = stringResource(MR.strings.ai_wordfit_min_size),
            pref = prefs.translateWordFitMinSize,
            range = 40..200,
        )
        PercentSlider(
            label = stringResource(MR.strings.ai_wordfit_max_expand),
            pref = prefs.translateWordFitMaxExpand,
            range = 0..150,
        )
        Text(
            text = stringResource(MR.strings.ai_wordfit_note),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

/** How the reader shows a page while it is being processed. General settings, not per manga. */
@Composable
internal fun AiDisplaySection(prefs: AiPrefs) {
    val showOriginal by prefs.aiShowOriginalFirst.collectAsState()
    val delay by prefs.aiPreviewDelayMs.collectAsState()
    val steps = (delay / DELAY_STEP_MS).coerceIn(0, DELAY_MAX_STEPS)

    Text(
        text = stringResource(MR.strings.ai_display_section_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    CheckboxItem(
        label = stringResource(MR.strings.ai_display_show_original_first),
        pref = prefs.aiShowOriginalFirst,
    )
    if (showOriginal) {
        SliderItem(
            label = stringResource(MR.strings.ai_display_preview_delay),
            value = steps,
            valueRange = 0..DELAY_MAX_STEPS,
            valueString = "${steps * DELAY_STEP_MS} ms",
            onChange = { prefs.aiPreviewDelayMs.set(it * DELAY_STEP_MS) },
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_display_processing_indicator),
            pref = prefs.aiProcessingIndicator,
        )
    }
}

/** How strongly boxes of text that are close to each other are joined into one bubble. */
@Composable
private fun MergeSection(prefs: AiPrefs) {
    Text(
        text = stringResource(MR.strings.ai_merge_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    PercentSlider(
        label = stringResource(MR.strings.ai_merge_gap),
        pref = prefs.translateMergeGap,
        range = 0..300,
    )
    PercentSlider(
        label = stringResource(MR.strings.ai_merge_align),
        pref = prefs.translateMergeAlign,
        range = 50..200,
    )
    val angle by prefs.translateMergeAngle.collectAsState()
    SliderItem(
        label = stringResource(MR.strings.ai_merge_angle),
        value = angle,
        valueRange = 0..45,
        valueString = "$angle°",
        onChange = { prefs.translateMergeAngle.set(it) },
    )
    Text(
        text = stringResource(MR.strings.ai_merge_note),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun PercentSlider(label: String, pref: Preference<Int>, range: IntRange) {
    val value by pref.collectAsState()
    SliderItem(
        label = label,
        value = value,
        valueRange = range,
        valueString = "$value%",
        onChange = { pref.set(it) },
    )
}

private val MIN_TEXT_PX_RANGE = 6..40
private const val DELAY_STEP_MS = 50
private const val DELAY_MAX_STEPS = 20
