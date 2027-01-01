package eu.kanade.tachiyomi.ui.reader.setting

import android.os.Build
import androidx.compose.ui.graphics.BlendMode
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.core.common.preference.getEnumSet
import tachiyomi.i18n.MR

@Inject
@SingleIn(AppScope::class)
class ReaderPreferences(
    val preferenceStore: PreferenceStore,
) {

    // region General

    val pageTransitions: Preference<Boolean> = preferenceStore.getBoolean("pref_enable_transitions_key", true)

    val flashOnPageChange: Preference<Boolean> = preferenceStore.getBoolean("pref_reader_flash", false)

    val flashDurationMillis: Preference<Int> = preferenceStore.getInt("pref_reader_flash_duration", MILLI_CONVERSION)

    val flashPageInterval: Preference<Int> = preferenceStore.getInt("pref_reader_flash_interval", 1)

    val flashColor: Preference<FlashColor> = preferenceStore.getEnum("pref_reader_flash_mode", FlashColor.BLACK)

    val doubleTapAnimSpeed: Preference<Int> = preferenceStore.getInt("pref_double_tap_anim_speed", 500)

    val showPageNumber: Preference<Boolean> = preferenceStore.getBoolean("pref_show_page_number_key", true)

    val verticalNavigator: Preference<Set<ReadingMode>> = preferenceStore.getEnumSet(
        "pref_vertical_navigator",
        emptySet(),
    )

    val verticalNavigatorOnLeft: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_vertical_navigator_on_left",
        false,
    )

    val verticalNavigatorHeight: Preference<Int> = preferenceStore.getInt(
        "pref_vertical_navigator_height",
        65,
    )

    val showReadingMode: Preference<Boolean> = preferenceStore.getBoolean("pref_show_reading_mode", true)

    val fullscreen: Preference<Boolean> = preferenceStore.getBoolean("fullscreen", true)

    val drawUnderCutout: Preference<Boolean> = preferenceStore.getBoolean("cutout_short", true)

    val keepScreenOn: Preference<Boolean> = preferenceStore.getBoolean("pref_keep_screen_on_key", false)

    val defaultReadingMode: Preference<Int> = preferenceStore.getInt(
        "pref_default_reading_mode_key",
        ReadingMode.RIGHT_TO_LEFT.flagValue,
    )

    val defaultOrientationType: Preference<Int> = preferenceStore.getInt(
        "pref_default_orientation_type_key",
        ReaderOrientation.FREE.flagValue,
    )

    val webtoonDoubleTapZoomEnabled: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_enable_double_tap_zoom_webtoon",
        true,
    )

    val imageScaleType: Preference<Int> = preferenceStore.getInt("pref_image_scale_type_key", 1)

    val zoomStart: Preference<Int> = preferenceStore.getInt("pref_zoom_start_key", 1)

    val readerTheme: Preference<Int> = preferenceStore.getInt("pref_reader_theme_key", 1)

    val alwaysShowChapterTransition: Preference<Boolean> = preferenceStore.getBoolean(
        "always_show_chapter_transition",
        true,
    )

    val cropBorders: Preference<Boolean> = preferenceStore.getBoolean("crop_borders", false)

    val navigateToPan: Preference<Boolean> = preferenceStore.getBoolean("navigate_pan", true)

    val landscapeZoom: Preference<Boolean> = preferenceStore.getBoolean("landscape_zoom", true)

    val cropBordersWebtoon: Preference<Boolean> = preferenceStore.getBoolean("crop_borders_webtoon", false)

    val webtoonSidePadding: Preference<Int> = preferenceStore.getInt("webtoon_side_padding", WEBTOON_PADDING_MIN)

    val readerHideThreshold: Preference<ReaderHideThreshold> = preferenceStore.getEnum(
        "reader_hide_threshold",
        ReaderHideThreshold.LOW,
    )

    val folderPerManga: Preference<Boolean> = preferenceStore.getBoolean("create_folder_per_manga", false)

    val skipRead: Preference<Boolean> = preferenceStore.getBoolean("skip_read", false)

    val skipFiltered: Preference<Boolean> = preferenceStore.getBoolean("skip_filtered", true)

    val skipDupe: Preference<Boolean> = preferenceStore.getBoolean("skip_dupe", false)

    val webtoonDisableZoomOut: Preference<Boolean> = preferenceStore.getBoolean("webtoon_disable_zoom_out", false)

    // endregion

    // region Split two-page spread

    val dualPageSplitPaged: Preference<Boolean> = preferenceStore.getBoolean("pref_dual_page_split", false)

    val dualPageInvertPaged: Preference<Boolean> = preferenceStore.getBoolean("pref_dual_page_invert", false)

    val dualPageSplitWebtoon: Preference<Boolean> = preferenceStore.getBoolean("pref_dual_page_split_webtoon", false)

    val dualPageInvertWebtoon: Preference<Boolean> = preferenceStore.getBoolean("pref_dual_page_invert_webtoon", false)

    val dualPageRotateToFit: Preference<Boolean> = preferenceStore.getBoolean("pref_dual_page_rotate", false)

    val dualPageRotateToFitInvert: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_dual_page_rotate_invert",
        false,
    )

    val dualPageRotateToFitWebtoon: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_dual_page_rotate_webtoon",
        false,
    )

    val dualPageRotateToFitInvertWebtoon: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_dual_page_rotate_invert_webtoon",
        false,
    )

    val dualPageView: Preference<DualPageView> = preferenceStore.getEnum(
        "pref_dual_page_view",
        DualPageView.NEVER,
    )

    // endregion

    // region Color filter

    val customBrightness: Preference<Boolean> = preferenceStore.getBoolean("pref_custom_brightness_key", false)

    val customBrightnessValue: Preference<Int> = preferenceStore.getInt("custom_brightness_value", 0)

    val colorFilter: Preference<Boolean> = preferenceStore.getBoolean("pref_color_filter_key", false)

    val colorFilterValue: Preference<Int> = preferenceStore.getInt("color_filter_value", 0)

    val colorFilterMode: Preference<Int> = preferenceStore.getInt("color_filter_mode", 0)

    val grayscale: Preference<Boolean> = preferenceStore.getBoolean("pref_grayscale", false)

    val invertedColors: Preference<Boolean> = preferenceStore.getBoolean("pref_inverted_colors", false)

    // endregion

    // region Colorization

    val colorizeEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_colorize_enabled", false)

    val colorizeIntensity: Preference<Int> = preferenceStore.getInt("pref_colorize_intensity", 120)

    val colorizeHueShift: Preference<Int> = preferenceStore.getInt("pref_colorize_hue_shift", 0)

    // Boost the color saturation of processed pages
    val colorizeSaturationEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_colorize_saturation_enabled", false)

    val colorizeSaturation: Preference<Int> = preferenceStore.getInt("pref_colorize_saturation", 200)

    // How strongly the light filter (overlay) over colorized pages is mixed in: 0 (no filter) to 255
    val colorizeOverlayAlpha: Preference<Int> = preferenceStore.getInt("pref_colorize_overlay_alpha", 115)

    // The smart saturation (percent): how much of the boost is used, and how it holds back in bright areas, in strong
    // colors and in the dark, and when too many pixels reach the maximum
    val colorizeSmartBoost: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_boost", 45)
    val colorizeSmartHighlightStrength: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_highlight_strength", 80)
    val colorizeSmartHighlightStart: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_highlight_start", 65)
    val colorizeSmartHighlightEnd: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_highlight_end", 100)
    val colorizeSmartColorfulGuard: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_colorful_guard", 60)
    val colorizeSmartShadowGuard: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_shadow_guard", 15)
    val colorizeSmartMaxFactor: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_max_factor", 200)
    val colorizeSmartClipTarget: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_clip_target", 5)
    val colorizeSmartGuardFloor: Preference<Int> = preferenceStore.getInt("pref_colorize_smart_guard_floor", 70)

    val colorizeAcceleration: Preference<String> = preferenceStore.getString("pref_colorize_accel", "CPU")

    val upscaleAcceleration: Preference<String> = preferenceStore.getString("pref_upscale_accel", "CPU")

    val aiThreads: Preference<Int> = preferenceStore.getInt("pref_ai_threads", 0)

    val pagePreloadCount: Preference<Int> = preferenceStore.getInt("pref_page_preload", 4)

    val colorizeModelUrl: Preference<String> = preferenceStore.getString("pref_colorize_model_url", COLORIZE_MODEL_URL)

    // Use the SAM features guide from assets
    val colorizeUseSam: Preference<Boolean> = preferenceStore.getBoolean("pref_colorize_use_sam", false)

    val upscaleEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_upscale_enabled", false)

    val upscaleNormalizeEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_upscale_normalize", false)

    val upscaleNormalizeShortSide: Preference<Int> = preferenceStore.getInt("pref_upscale_normalize_side", 1080)

    // Shrinking the page by a percent (1..50) before it is processed, besides the shrink to a short side. When both
    // are on, the one that makes the page smaller is used.
    val upscaleShrinkPercentEnabled: Preference<Boolean> =
        preferenceStore.getBoolean("pref_upscale_shrink_percent_enabled", false)
    val upscaleShrinkPercent: Preference<Int> = preferenceStore.getInt("pref_upscale_shrink_percent", 15)

    // Names (without .onnx) of the Anime4K models; empty means not used
    val upscaleRestoreModel: Preference<String> = preferenceStore.getString("pref_upscale_restore_model", "")

    val upscaleMainModel: Preference<String> = preferenceStore.getString("pref_upscale_main_model", "Upscale_L")

    val upscaleModelsBaseUrl: Preference<String> =
        preferenceStore.getString("pref_upscale_models_base_url", UPSCALE_MODELS_BASE_URL)
    val colorizeMaxMegapixels: Preference<Int> = preferenceStore.getInt("pref_colorize_max_mp", 12)

    val upscaleMaxMegapixels: Preference<Int> = preferenceStore.getInt("pref_upscale_max_mp", 3)

    val upscaleMaxOutputMegapixels: Preference<Int> = preferenceStore.getInt("pref_upscale_max_output_mp", 3)

    val aiMemoryBudgetMb: Preference<Int> = preferenceStore.getInt("pref_ai_memory_budget_mb", 1024)

    val aiCacheSizeMb: Preference<Int> = preferenceStore.getInt("pref_ai_cache_size_mb", 1024)

    val colorizePreloadCount: Preference<Int> = preferenceStore.getInt("pref_colorize_preload", 3)

    val upscalePreloadCount: Preference<Int> = preferenceStore.getInt("pref_upscale_preload", 2)

    val upscaleFinalPassEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_upscale_final_pass", false)

    val upscaleFinalPassKeepSize: Preference<Boolean> = preferenceStore.getBoolean("pref_upscale_final_keep_size", true)

    val upscaleFinalPassMaxMegapixels: Preference<Int> = preferenceStore.getInt("pref_upscale_final_max_mp", 4)
    // endregion

    // Batch processing of downloaded chapters
    val postProcessAuto: Preference<Boolean> = preferenceStore.getBoolean("pref_post_process_auto", false)

    val postUseProcessed: Preference<Boolean> = preferenceStore.getBoolean("pref_post_use_processed", true)

    // Batch processing: keep the original pages? When off, the processed page replaces the original
    val postKeepOriginals: Preference<Boolean> = preferenceStore.getBoolean("pref_post_keep_originals", true)

    // Draw the translation into the processed images (permanent) instead of keeping it apart
    val postTranslationInImages: Preference<Boolean> = preferenceStore.getBoolean("pref_post_translation_in_images", false)

    // Keep the separate translation as json files next to the chapter, not only in the app
    val postTranslationInFolder: Preference<Boolean> = preferenceStore.getBoolean("pref_post_translation_in_folder", false)

    // region Translation

    val translateCollisionPadding: Preference<Int> = preferenceStore.getInt("pref_translate_collision_padding", 100)

    val translateAutoLanguage: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_auto_language", false)

    val translateAutoFromTitle: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_auto_title", true)

    val translateAutoFromSource: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_auto_source", true)

    val translateConfirmLanguage: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_confirm_language", false)

    fun mangaLanguage(mangaId: Long): Preference<String> =
        preferenceStore.getString("pref_translate_from_manga_$mangaId", "")

    fun mangaOverride(mangaId: Long): Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_manga_override_$mangaId", false)

    /** true once the manga's own settings were started as a copy of the general ones (this is done only once). */
    fun mangaOverrideCopied(mangaId: Long): Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_manga_override_copied_$mangaId", false)

    /**
     * Set by hand for one manga: its language is the one chosen in the settings. The automatic detection of the
     * language (from the title, the source, or the page) is not used for it.
     */
    fun mangaPinLanguage(mangaId: Long): Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_pin_language_m$mangaId", false)

    /** The same setting kept apart under a suffix: for one manga ("_m12") or for batch processing ("_post"). */
    @Suppress("UNCHECKED_CAST")
    fun <T> scoped(pref: Preference<T>, suffix: String): Preference<T> {
        val key = "${pref.key()}$suffix"
        return when (val default = pref.defaultValue()) {
            is Boolean -> preferenceStore.getBoolean(key, default)
            is Int -> preferenceStore.getInt(key, default)
            is String -> preferenceStore.getString(key, default)
            else -> error("Unsupported setting type for $key")
        } as Preference<T>
    }

    fun <T> scoped(pref: Preference<T>, mangaId: Long): Preference<T> = scoped(pref, "_m$mangaId")

    val translateEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_enabled", false)

    val translateFrom: Preference<String> = preferenceStore.getString("pref_translate_from", "JAPANESE")

    val translateTo: Preference<String> = preferenceStore.getString("pref_translate_to", "ARABIC")

    val translationEngine: Preference<String> = preferenceStore.getString("pref_translate_engine", "MLKIT")

    val translationModel: Preference<String> = preferenceStore.getString("pref_translate_model", "")

    val translationApiKey: Preference<String> = preferenceStore.getString("pref_translate_api_key", "")

    val translationTemperature: Preference<String> = preferenceStore.getString("pref_translate_temperature", "1.0")

    val translationMaxTokens: Preference<String> = preferenceStore.getString("pref_translate_max_tokens", "8192")

    val translationServerUrl: Preference<String> = preferenceStore.getString("pref_translate_server_url", "")

    val translationOcrMode: Preference<String> = preferenceStore.getString("pref_translate_ocr_mode", "MLKIT")

    val translateHybridPaddleBox: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_hybrid_paddle_box", false)

    // region Advanced AI options

    // Text reading (can be kept per manga)
    val translateOcrFilter: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_ocr_filter", false)

    val translatePaddleSharpen: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_paddle_sharpen", true)

    val translatePaddleLimitUpscale: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_paddle_limit_upscale", false)

    val translateOcrOnOriginal: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_ocr_on_original", false)

    val translateBubbleDetector: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_bubble_detector", true)

    val translateBubbleFreeText: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_bubble_free_text", true)

    // Percent of a detected lettering that ML Kit's boxes must cover for it to count as already read
    val translateBubbleCovered: Preference<Int> = preferenceStore.getInt("pref_translate_bubble_covered", 90)

    // The bubble detector is the first step: ML Kit is not run on the whole page, only on the detected regions
    val translateBubbleFirst: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_bubble_first", false)

    // Percent of an ML Kit box that must lie inside a detected region for the region to replace that box
    val translateBubbleFullCover: Preference<Int> =
        preferenceStore.getInt("pref_translate_bubble_full_cover", 90)

    // How the translated text is kept from cutting a word across lines (can be kept per manga)
    val translateWordFit: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_word_fit", true)

    // Percent of the size of the original characters that the text may shrink to before the box is widened
    val translateWordFitMinSize: Preference<Int> = preferenceStore.getInt("pref_translate_word_fit_min_size", 85)

    // Percent of extra width a box may get
    val translateWordFitMaxExpand: Preference<Int> = preferenceStore.getInt("pref_translate_word_fit_max_expand", 100)

    // Smallest size of the translated text, in pixels, whatever the size of the original text
    val translateMinTextPx: Preference<Int> = preferenceStore.getInt("pref_translate_min_text_px", 17)

    // Percent of the unused space of a bubble (between its box and the text) that is cut away on each side
    val translateBubbleTrim: Preference<Int> = preferenceStore.getInt("pref_translate_bubble_trim", 100)

    // How strongly boxes of text that are close to each other are joined into one bubble (per manga too)
    // Largest gap, in percent of the usual one
    val translateMergeGap: Preference<Int> = preferenceStore.getInt("pref_translate_merge_gap", 100)

    // How forgiving the alignment test is, in percent of the usual one
    val translateMergeAlign: Preference<Int> = preferenceStore.getInt("pref_translate_merge_align", 100)

    // Largest difference of angle between two boxes that are joined, in degrees
    val translateMergeAngle: Preference<Int> = preferenceStore.getInt("pref_translate_merge_angle", 15)

    // Largest gap for joining boxes, by direction and kind of text, in percent of the usual one
    val translateMergeHInH: Preference<Int> = preferenceStore.getInt("pref_translate_merge_h_in_h", 100)

    val translateMergeVInH: Preference<Int> = preferenceStore.getInt("pref_translate_merge_v_in_h", 100)

    val translateMergeVInV: Preference<Int> = preferenceStore.getInt("pref_translate_merge_v_in_v", 100)

    val translateMergeHInV: Preference<Int> = preferenceStore.getInt("pref_translate_merge_h_in_v", 100)

    // Hide the translation to see the pages as they are, without turning the translation off (general setting)
    val translateShowOriginal: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_show_original", false)

    // Hardware and display (always the general settings)
    val aiFastCoresOnly: Preference<Boolean> = preferenceStore.getBoolean("pref_ai_fast_cores_only", true)

    val aiThreadSpinning: Preference<Boolean> = preferenceStore.getBoolean("pref_ai_thread_spinning", true)

    val aiNnapiFp16: Preference<Boolean> = preferenceStore.getBoolean("pref_ai_nnapi_fp16", false)

    val aiNnapiAcceleratorsOnly: Preference<Boolean> =
        preferenceStore.getBoolean("pref_ai_nnapi_accelerators_only", false)

    val aiShowOriginalFirst: Preference<Boolean> = preferenceStore.getBoolean("pref_ai_show_original_first", true)

    val aiPreviewDelayMs: Preference<Int> = preferenceStore.getInt("pref_ai_preview_delay_ms", 0)

    val aiProcessingIndicator: Preference<Boolean> =
        preferenceStore.getBoolean("pref_ai_processing_indicator", true)

    // endregion

    val translationFont: Preference<String> = preferenceStore.getString("pref_translate_font", "SYSTEM")

    val translatePagesPerRequest: Preference<Int> = preferenceStore.getInt("pref_translate_pages_per_request", 9)

    val translateMaxChars: Preference<Int> = preferenceStore.getInt("pref_translate_max_chars", 1000)

    val translateMaxWaitSeconds: Preference<Int> = preferenceStore.getInt("pref_translate_max_wait_s", 2)

    val translatePreloadCount: Preference<Int> = preferenceStore.getInt("pref_translate_preload", 9)

    // Remove bubbles that contain certain words (separated by commas)
    val translateFilterWordsEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_filter_words_enabled", false)

    val translateFilterWords: Preference<String> = preferenceStore.getString("pref_translate_filter_words", "")

    // Words the "few different letters" filter must keep, such as is, or, i (separated by commas)
    val translateLatinKeepWords: Preference<String> = preferenceStore.getString("pref_translate_latin_keep_words", "")

    // Also keep the common short English words (I, is, or, the, you, her...)
    val translateLatinKeepCommon: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_latin_keep_common", true)

    // Remove Latin bubbles with fewer different letters than this
    val translateLatinFilterEnabled: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_latin_filter", false)

    val translateLatinMinLetters: Preference<Int> = preferenceStore.getInt("pref_translate_latin_min_letters", 3)

    // Do not translate a page that is already in the target language, unless asked
    val translateSkipSameLanguage: Preference<Boolean> = preferenceStore.getBoolean("pref_translate_skip_same_language", false)

    // Set by hand for one manga: translate it even if its language is the target language
    fun mangaForceTranslate(mangaId: Long): Preference<Boolean> =
        preferenceStore.getBoolean("pref_translate_force_m$mangaId", false)

    // endregion

    // region Controls

    val readWithLongTap: Preference<Boolean> = preferenceStore.getBoolean("reader_long_tap", true)

    val readWithVolumeKeys: Preference<Boolean> = preferenceStore.getBoolean("reader_volume_keys", false)

    val readWithVolumeKeysInverted: Preference<Boolean> = preferenceStore.getBoolean(
        "reader_volume_keys_inverted",
        false,
    )

    val navigationModePager: Preference<Int> = preferenceStore.getInt("reader_navigation_mode_pager", 0)

    val navigationModeWebtoon: Preference<Int> = preferenceStore.getInt("reader_navigation_mode_webtoon", 0)

    val pagerNavInverted: Preference<TappingInvertMode> = preferenceStore.getEnum(
        "reader_tapping_inverted",
        TappingInvertMode.NONE,
    )

    val webtoonNavInverted: Preference<TappingInvertMode> = preferenceStore.getEnum(
        "reader_tapping_inverted_webtoon",
        TappingInvertMode.NONE,
    )

    val showNavigationOverlayNewUser: Preference<Boolean> = preferenceStore.getBoolean(
        "reader_navigation_overlay_new_user",
        true,
    )

    val showNavigationOverlayOnStart: Preference<Boolean> = preferenceStore.getBoolean(
        "reader_navigation_overlay_on_start",
        false,
    )

    // endregion

    // region WebGpu

    val transitionAnimation: Preference<TransitionAnimation> =
        preferenceStore.getEnum("webgpu_transition_animation", TransitionAnimation.BASIC)

    val transitionAnimationDual: Preference<TransitionAnimation> =
        preferenceStore.getEnum("webgpu_dual_transition_animation", TransitionAnimation.BASIC)

    val cutoutMode: Preference<CutoutMode> = preferenceStore.getEnum("webgpu_cutout_mode", CutoutMode.AVOID)

    val cutoutModeDual: Preference<CutoutMode> = preferenceStore.getEnum("webgpu_dual_cutout_mode", CutoutMode.IGNORE)

    val continuousMinWidth: Preference<Int> = preferenceStore.getInt("webgpu_continuous_minwidth", 100)

    val continuousGap: Preference<Int> = preferenceStore.getInt("webgpu_continuous_gap", 10)

    // endregion

    enum class FlashColor {
        BLACK,
        WHITE,
        WHITE_BLACK,
    }

    enum class TappingInvertMode(
        val titleRes: StringResource,
        val shouldInvertHorizontal: Boolean = false,
        val shouldInvertVertical: Boolean = false,
    ) {
        NONE(MR.strings.tapping_inverted_none),
        HORIZONTAL(
            MR.strings.tapping_inverted_horizontal,
            shouldInvertHorizontal = true,
        ),
        VERTICAL(
            MR.strings.tapping_inverted_vertical,
            shouldInvertVertical = true,
        ),
        BOTH(MR.strings.tapping_inverted_both, shouldInvertHorizontal = true, shouldInvertVertical = true),
    }

    enum class ReaderHideThreshold(val threshold: Int) {
        HIGHEST(5),
        HIGH(13),
        LOW(31),
        LOWEST(47),
    }

    enum class TransitionAnimation(val titleRes: StringResource) {
        BASIC(MR.strings.transition_animation_basic),
        FLIP(MR.strings.transition_animation_flip),
        FLIP_LEFT(MR.strings.transition_animation_flip_left),
        FLIP_RIGHT(
            MR.strings.transition_animation_flip_right,
        ),
        STACK_LEFT(MR.strings.transition_animation_stack_left),
        STACK_RIGHT(MR.strings.transition_animation_stack_right),
        STACK_UP(
            MR.strings.transition_animation_stack_up,
        ),
        STACK_DOWN(MR.strings.transition_animation_stack_down),
        SPHERE(MR.strings.transition_animation_sphere),
        CUBE_INSIDE(
            MR.strings.transition_animation_cube_inside,
        ),
        CUBE_OUTSIDE(MR.strings.transition_animation_cube_outside),
        FADE(MR.strings.transition_animation_fade),
        FADE_WHITE(
            MR.strings.transition_animation_fade_white,
        ),
        NONE(MR.strings.transition_animation_none),
    }

    enum class CutoutMode(val titleRes: StringResource) {
        IGNORE(MR.strings.cutout_mode_ignore),
        AVOID(MR.strings.cutout_mode_avoid),
        SHIFT(MR.strings.cutout_mode_shift),
    }

    enum class DualPageView(val titleRes: StringResource) {
        NEVER(MR.strings.dual_page_view_never),
        ALWAYS(MR.strings.dual_page_view_always),
        WIDE(MR.strings.dual_page_view_wide),
    }

    companion object {
        const val WEBTOON_PADDING_MIN = 0
        const val WEBTOON_PADDING_MAX = 25

        const val MILLI_CONVERSION = 100

        const val COLORIZE_MODEL_URL = "https://huggingface.co/sharky172/manga-light-colorizer/resolve/" +
            "2fb022c4ce55632b7671a1df306f63984928e36a/models/v6_generator.onnx"

        const val UPSCALE_MODELS_BASE_URL = "https://github.com/kato-megumi/anime4kOnnx/raw/master/anime4kOnnx"

        val TapZones = listOf(
            MR.strings.label_default,
            MR.strings.l_nav,
            MR.strings.kindlish_nav,
            MR.strings.edge_nav,
            MR.strings.right_and_left_nav,
            MR.strings.disabled_nav,
        )

        val ImageScaleType = listOf(
            MR.strings.scale_type_fit_screen,
            MR.strings.scale_type_stretch,
            MR.strings.scale_type_fit_width,
            MR.strings.scale_type_fit_height,
            MR.strings.scale_type_original_size,
            MR.strings.scale_type_smart_fit,
        )

        val ImageScaleTypeWebGpuViewer = listOf(
            MR.strings.scale_type_fit_screen,
            MR.strings.scale_type_fit_width,
            MR.strings.scale_type_fit_height,
            MR.strings.scale_type_original_size,
        )

        val ZoomStart = listOf(
            MR.strings.zoom_start_automatic,
            MR.strings.zoom_start_left,
            MR.strings.zoom_start_right,
            MR.strings.zoom_start_center,
        )

        val ColorFilterMode = buildList {
            addAll(
                listOf(
                    MR.strings.label_default to BlendMode.SrcOver,
                    MR.strings.filter_mode_multiply to BlendMode.Modulate,
                    MR.strings.filter_mode_screen to BlendMode.Screen,
                ),
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                addAll(
                    listOf(
                        MR.strings.filter_mode_overlay to BlendMode.Overlay,
                        MR.strings.filter_mode_lighten to BlendMode.Lighten,
                        MR.strings.filter_mode_darken to BlendMode.Darken,
                    ),
                )
            }
        }
    }
}
