package eu.kanade.presentation.reader.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import eu.kanade.tachiyomi.ui.reader.colorize.ColorizerModelInstaller
import eu.kanade.tachiyomi.ui.reader.colorize.ModelKind
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.colorize.DescreentoneModel
import eu.kanade.translation.MangaTranslationContext
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import kotlin.coroutines.cancellation.CancellationException

// region Pages of the reader settings (one tab each)

@Composable
internal fun ColumnScope.ColorizePage(viewModel: ReaderSettingsViewModel) {
    ColorizeSettings(MangaScope(viewModel.preferences))
}

@Composable
internal fun ColumnScope.UpscalePage(viewModel: ReaderSettingsViewModel) {
    UpscaleSettings(MangaScope(viewModel.preferences))
}

@Composable
internal fun ColumnScope.TranslatePage(viewModel: ReaderSettingsViewModel) {
    val prefs = MangaScope(viewModel.preferences)
    val translateOn by prefs.translateEnabled.collectAsState()
    TranslationSection(prefs, inReader = true)
    if (translateOn) {
        OcrAdvancedSection(prefs)
        ResetToDefaultsButton(translationTuningPrefs(prefs) + ocrTuningPrefs(prefs))
    }
}

/**
 * The "separate settings for this manga" box, shown at the top of each AI tab of the reader.
 * @return the settings to show: the manga's own when the box is checked, the general ones otherwise
 */
@Composable
internal fun MangaScope(base: ReaderPreferences): AiPrefs {
    val mangaId = MangaTranslationContext.mangaId
    val ownPref = remember(mangaId) { if (mangaId >= 0) base.mangaOverride(mangaId) else null }
    val ownOn = ownPref?.collectAsState()?.value == true
    val prefs = remember(mangaId, ownOn) { AiPrefs(base, if (ownOn) mangaId else null) }

    if (ownPref != null) {
        CheckboxItem(
            label = stringResource(MR.strings.ai_manga_override),
            checked = ownOn,
            onClick = {
                // Its own settings start as a copy of the general ones.
                if (!ownOn) AiPrefs(base, mangaId).copyGeneralSettings()
                ownPref.set(!ownOn)
            },
        )
    }
    return prefs
}

// endregion

// region Settings, shared by the reader tabs and the app's settings screen

@Composable
internal fun ColorizeSettings(prefs: AiPrefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by prefs.colorizeEnabled.collectAsState()
    val saturationOn by prefs.colorizeSaturationEnabled.collectAsState()
    var status by remember { mutableStateOf("") }
    var colorizerInstalled by remember { mutableStateOf(ColorizerModelInstaller.isInstalled(context)) }

    fun refresh() {
        colorizerInstalled = ColorizerModelInstaller.isInstalled(context)
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                runInstall(context, { status = it }) { ColorizerModelInstaller.importModel(context, ModelKind.COLORIZER, uri) }
                refresh()
            }
        }
    }

    fun download() {
        if (status.isNotEmpty()) return
        val url = prefs.colorizeModelUrl.get()
        scope.launch {
            runInstall(context, { status = it }) {
                ColorizerModelInstaller.downloadModel(context, ModelKind.COLORIZER, url) { progress ->
                    status = context.getString(MR.strings.ai_downloading_progress.resourceId, (progress * 100).toInt())
                }
            }
            refresh()
        }
    }

    // The model comes first: it has to be on the phone before colorizing can work.
    SettingsCard {
        CheckboxItem(label = stringResource(MR.strings.ai_colorize_enabled), pref = prefs.colorizeEnabled)
        ModelRow(
            title = stringResource(MR.strings.ai_colorizer_model),
            installed = colorizerInstalled,
            status = status,
            onDownload = { download() },
            onImport = {
                importLauncher.launch(arrayOf("*/*"))
            },
        )
    }
    if (enabled) {
        SettingsCard {
            PrefSlider(stringResource(MR.strings.ai_colorize_intensity), prefs.colorizeIntensity, 0..120) { "$it%" }
            ScaledPrefSlider(
                label = stringResource(MR.strings.ai_colorize_sharpness_boost),
                pref = prefs.colorizeHueShift,
                unit = 20,
                range = 0..18,
            )
        }
        SettingsCard {
            CheckboxItem(
                label = stringResource(MR.strings.ai_colorize_saturation_enabled),
                pref = prefs.colorizeSaturationEnabled,
            )
            if (saturationOn) {
                PrefSlider(
                    stringResource(MR.strings.ai_colorize_saturation),
                    prefs.colorizeSaturation,
                    100..200,
                ) { "$it%" }
            }
        }
        SettingsCard {
            PrefSlider(stringResource(MR.strings.ai_colorize_overlay_alpha), prefs.colorizeOverlayAlpha, 0..255) {
                "${it * 100 / 255}%"
            }
            CheckboxItem(label = stringResource(MR.strings.ai_colorize_use_sam), pref = prefs.colorizeUseSam)
        }
    }

    AdvancedSettings(changed = colorizeAdvancedPrefs(prefs)) {
        SettingsCard {
            UrlField(stringResource(MR.strings.ai_colorizer_model_url), prefs.colorizeModelUrl)
            PrefSlider(stringResource(MR.strings.ai_colorize_max_mp), prefs.colorizeMaxMegapixels, 1..40) {
                "$it MP"
            }
            PrefSlider(stringResource(MR.strings.ai_colorize_preload), prefs.colorizePreloadCount, 0..10)
        }
        if (saturationOn) {
            SettingsCard { SmartSaturationSettings(prefs) }
        }
    }
    ResetToDefaultsButton(colorizeTuningPrefs(prefs))
}

/**
 * How the saturation boost holds back where a stronger color would look wrong: bright areas, colors that are already
 * strong and the dark. The page guard lowers the boost when too many pixels would reach the maximum.
 */
@Composable
private fun SmartSaturationSettings(prefs: AiPrefs) {
    HeadingItem(MR.strings.ai_section_smart_saturation)
    SettingsNote(stringResource(MR.strings.ai_smart_saturation_note))
    PrefSlider(stringResource(MR.strings.ai_smart_boost), prefs.colorizeSmartBoost, 0..100) { "$it%" }
    PrefSlider(stringResource(MR.strings.ai_smart_max_factor), prefs.colorizeSmartMaxFactor, 100..200) { "$it%" }
    PrefSlider(
        stringResource(MR.strings.ai_smart_highlight_strength),
        prefs.colorizeSmartHighlightStrength,
        0..100,
    ) { "$it%" }
    PrefSlider(stringResource(MR.strings.ai_smart_highlight_start), prefs.colorizeSmartHighlightStart, 30..95) {
        "$it%"
    }
    PrefSlider(stringResource(MR.strings.ai_smart_highlight_end), prefs.colorizeSmartHighlightEnd, 50..100) {
        "$it%"
    }
    PrefSlider(stringResource(MR.strings.ai_smart_colorful_guard), prefs.colorizeSmartColorfulGuard, 0..90) {
        "$it%"
    }
    PrefSlider(stringResource(MR.strings.ai_smart_shadow_guard), prefs.colorizeSmartShadowGuard, 0..60) { "$it%" }
    PrefSlider(stringResource(MR.strings.ai_smart_clip_target), prefs.colorizeSmartClipTarget, 1..20) { "$it%" }
    PrefSlider(stringResource(MR.strings.ai_smart_guard_floor), prefs.colorizeSmartGuardFloor, 20..100) { "$it%" }
}

/** The settings of the colorize tab that are folded under "Advanced settings". */
private fun colorizeAdvancedPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.colorizeMaxMegapixels,
    prefs.colorizePreloadCount,
    prefs.colorizeSmartBoost,
    prefs.colorizeSmartMaxFactor,
    prefs.colorizeSmartHighlightStrength,
    prefs.colorizeSmartHighlightStart,
    prefs.colorizeSmartHighlightEnd,
    prefs.colorizeSmartColorfulGuard,
    prefs.colorizeSmartShadowGuard,
    prefs.colorizeSmartClipTarget,
    prefs.colorizeSmartGuardFloor,
)

/** The sliders of the colorize tab, for the reset button. Not the switches, the model or its link. */
internal fun colorizeTuningPrefs(prefs: AiPrefs): List<Preference<*>> = listOf<Preference<*>>(
    prefs.colorizeIntensity,
    prefs.colorizeHueShift,
    prefs.colorizeSaturation,
    prefs.colorizeOverlayAlpha,
) + colorizeAdvancedPrefs(prefs)

@Composable
internal fun UpscaleSettings(prefs: AiPrefs) {
    val normalize by prefs.upscaleNormalizeEnabled.collectAsState()
    val finalPass by prefs.upscaleFinalPassEnabled.collectAsState()
    val descreen by prefs.upscaleDescreenEnabled.collectAsState()
    val context = LocalContext.current
    val descreenModelFound = remember { DescreentoneModel.isAvailable(context) }

    SettingsCard {
        CheckboxItem(label = stringResource(MR.strings.ai_upscale_enabled), pref = prefs.upscaleEnabled)
        SettingsNote(stringResource(MR.strings.ai_upscale_pipeline_order))
    }

    SettingsCard {
        CheckboxItem(
            label = stringResource(MR.strings.ai_upscale_shrink_enabled),
            pref = prefs.upscaleNormalizeEnabled,
        )
        if (normalize) {
            PrefSlider(stringResource(MR.strings.ai_upscale_shrink_side), prefs.upscaleNormalizeShortSide, 600..1600) {
                "$it px"
            }
        }
    }

    // Step 2: the dots of the screentone are removed before the page is cleaned and upscaled.
    SettingsCard {
        CheckboxItem(
            label = stringResource(MR.strings.ai_upscale_descreen_enabled),
            pref = prefs.upscaleDescreenEnabled,
        )
        if (descreen) {
            if (!descreenModelFound) SettingsNote(stringResource(MR.strings.ai_upscale_descreen_missing))
            PrefSlider(
                label = stringResource(MR.strings.ai_upscale_descreen_shrink),
                pref = prefs.upscaleDescreenShrink,
                range = 0..50,
            ) { "$it%" }
            ScaledPrefSlider(
                label = stringResource(MR.strings.ai_upscale_descreen_tile),
                pref = prefs.upscaleDescreenTile,
                unit = 64,
                range = 2..12,
            ) { "$it px" }
            SettingsNote(stringResource(MR.strings.ai_upscale_descreen_note))
        }
    }

    UpscalerModelsSection(prefs, showUrl = false) // steps 3 and 4, each in its own box

    SettingsCard {
        CheckboxItem(label = stringResource(MR.strings.ai_upscale_final_pass), pref = prefs.upscaleFinalPassEnabled)
    }

    AdvancedSettings(changed = upscaleAdvancedPrefs(prefs)) {
        if (descreen) {
            ScaledPrefSlider(
                label = stringResource(MR.strings.ai_upscale_descreen_overlap),
                pref = prefs.upscaleDescreenOverlap,
                unit = 8,
                range = 0..8,
            ) { "$it px" }
        }
        if (finalPass) {
            CheckboxItem(
                label = stringResource(MR.strings.ai_upscale_final_keep_size),
                pref = prefs.upscaleFinalPassKeepSize,
            )
            PrefSlider(
                stringResource(MR.strings.ai_upscale_final_max_mp),
                prefs.upscaleFinalPassMaxMegapixels,
                1..12,
            ) { "$it MP" }
        }
        PrefSlider(stringResource(MR.strings.ai_upscale_max_mp), prefs.upscaleMaxMegapixels, 1..12) { "$it MP" }
        PrefSlider(
            stringResource(MR.strings.ai_upscale_max_output_mp),
            prefs.upscaleMaxOutputMegapixels,
            2..40,
        ) { "$it MP" }
        PrefSlider(stringResource(MR.strings.ai_upscale_preload), prefs.upscalePreloadCount, 0..10)
        UpscalerModelsUrlField(prefs)
    }
    ResetToDefaultsButton(upscaleTuningPrefs(prefs))
}

private fun upscaleAdvancedPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.upscaleDescreenOverlap,
    prefs.upscaleFinalPassKeepSize,
    prefs.upscaleFinalPassMaxMegapixels,
    prefs.upscaleMaxMegapixels,
    prefs.upscaleMaxOutputMegapixels,
    prefs.upscalePreloadCount,
)

/** The sliders and options of the upscale tab, for the reset button. Not the switches or the models. */
internal fun upscaleTuningPrefs(prefs: AiPrefs): List<Preference<*>> =
    listOf<Preference<*>>(
        prefs.upscaleNormalizeShortSide,
        prefs.upscaleDescreenShrink,
        prefs.upscaleDescreenTile,
    ) + upscaleAdvancedPrefs(prefs)

/** Settings of the phone, not of a manga: memory, cache, threads and hardware. Shown in the app settings. */
@Composable
internal fun PerformanceSettings(prefs: AiPrefs) {
    AccelerationSection(prefs)
    AiDisplaySection(prefs)
    AdvancedSettings(
        changed = listOf(prefs.aiMemoryBudgetMb, prefs.aiCacheSizeMb, prefs.pagePreloadCount),
        title = stringResource(MR.strings.ai_memory_cache_title),
    ) {
        ScaledPrefSlider(
            label = stringResource(MR.strings.ai_memory_budget),
            pref = prefs.aiMemoryBudgetMb,
            unit = 128,
            range = 2..48,
        ) { "$it MB" }
        ScaledPrefSlider(
            label = stringResource(MR.strings.ai_cache_size),
            pref = prefs.aiCacheSizeMb,
            unit = 256,
            range = 1..32,
        ) { "$it MB" }
        PrefSlider(stringResource(MR.strings.ai_page_preload), prefs.pagePreloadCount, 1..16)
    }
    ResetToDefaultsButton(performanceTuningPrefs(prefs))
}

/** Everything the performance screen tunes, for the reset button. */
internal fun performanceTuningPrefs(prefs: AiPrefs): List<Preference<*>> =
    accelerationTuningPrefs(prefs) + displayTuningPrefs(prefs) +
        listOf<Preference<*>>(prefs.aiMemoryBudgetMb, prefs.aiCacheSizeMb, prefs.pagePreloadCount)

// endregion

@Composable
private fun UrlField(label: String, pref: Preference<String>) {
    val value by pref.collectAsState()
    OutlinedTextField(
        value = value,
        onValueChange = { pref.set(it) },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
    )
}

@Composable
private fun ModelRow(
    title: String,
    installed: Boolean,
    status: String,
    onDownload: () -> Unit,
    onImport: () -> Unit,
) {
    val state = when {
        status.isNotEmpty() -> status
        installed -> stringResource(MR.strings.ai_model_installed)
        else -> stringResource(MR.strings.ai_model_not_installed)
    }
    Column(modifier = Modifier.padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp)) {
        Text(text = "$title: $state", style = MaterialTheme.typography.bodyMedium)
        Row {
            TextButton(onClick = onDownload) { Text(stringResource(MR.strings.ai_model_download)) }
            TextButton(onClick = onImport) { Text(stringResource(MR.strings.ai_model_import)) }
        }
    }
}

private suspend fun runInstall(
    context: android.content.Context,
    onStatus: (String) -> Unit,
    block: suspend () -> Unit,
) {
    onStatus(context.getString(MR.strings.ai_model_installing.resourceId))
    try {
        block()
        Toast.makeText(
            context,
            context.getString(MR.strings.ai_model_install_success.resourceId),
            Toast.LENGTH_SHORT,
        ).show()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Toast.makeText(
            context,
            e.message ?: context.getString(MR.strings.ai_model_install_failed.resourceId),
            Toast.LENGTH_LONG,
        ).show()
    } finally {
        onStatus("")
    }
}
