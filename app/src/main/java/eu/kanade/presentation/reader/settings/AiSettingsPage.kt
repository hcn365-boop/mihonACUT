package eu.kanade.presentation.reader.settings

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import eu.kanade.tachiyomi.ui.reader.colorize.ColorizeModelType
import eu.kanade.tachiyomi.ui.reader.colorize.ColorizerModelInstaller
import eu.kanade.tachiyomi.ui.reader.colorize.CoverStore
import eu.kanade.tachiyomi.ui.reader.colorize.ModelKind
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.translation.MangaTranslationContext
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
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
    TranslationSection(MangaScope(viewModel.preferences), inReader = true)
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
    val modelName by prefs.colorizeModelType.collectAsState()
    val modelType = ColorizeModelType.fromName(modelName)
    var status by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    var importKind by remember { mutableStateOf(ModelKind.COLORIZER) }

    val lightInstalled = remember(tick) { ColorizerModelInstaller.isInstalled(context, ModelKind.COLORIZER) }
    val unetInstalled = remember(tick) { ColorizerModelInstaller.isInstalled(context, ModelKind.COLORUNET) }
    val coverEncoderInstalled = remember(tick) { ColorizerModelInstaller.isInstalled(context, ModelKind.COVER_ENCODER) }
    val nullTokensInstalled = remember(tick) { ColorizerModelInstaller.isInstalled(context, ModelKind.NULL_TOKENS) }
    val coverColorizerInstalled = remember(tick) { ColorizerModelInstaller.isInstalled(context, ModelKind.COLORUNET_REF) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val kind = importKind
            scope.launch {
                runInstall(context, { status = it }) { ColorizerModelInstaller.importModel(context, kind, uri) }
                tick++
            }
        }
    }

    fun download(kinds: List<Pair<ModelKind, String>>) {
        if (status.isNotEmpty()) return
        scope.launch {
            runInstall(context, { status = it }) {
                for ((kind, url) in kinds) {
                    ColorizerModelInstaller.downloadModel(context, kind, url) { progress ->
                        status = context.getString(MR.strings.ai_downloading_progress.resourceId, (progress * 100).toInt())
                    }
                }
            }
            tick++
        }
    }

    CheckboxItem(label = stringResource(MR.strings.ai_colorize_enabled), pref = prefs.colorizeEnabled)
    if (enabled) {
        IntSlider(stringResource(MR.strings.ai_colorize_intensity), prefs.colorizeIntensity, 0..120) { "$it%" }
        val saturationOn by prefs.colorizeSaturationEnabled.collectAsState()
        CheckboxItem(
            label = stringResource(MR.strings.ai_colorize_saturation_enabled),
            pref = prefs.colorizeSaturationEnabled,
        )
        if (saturationOn) {
            IntSlider(stringResource(MR.strings.ai_colorize_saturation), prefs.colorizeSaturation, 100..200) { "$it%" }
        }
    }

    Text(
        text = stringResource(MR.strings.ai_colorize_model_type),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    ModelChoice(
        label = stringResource(MR.strings.ai_colorize_model_manga_light),
        selected = modelType == ColorizeModelType.MANGA_LIGHT,
        onSelect = { prefs.colorizeModelType.set(ColorizeModelType.MANGA_LIGHT.name) },
    )
    ModelChoice(
        label = stringResource(MR.strings.ai_colorize_model_colorunet),
        selected = modelType == ColorizeModelType.COLORUNET,
        onSelect = { prefs.colorizeModelType.set(ColorizeModelType.COLORUNET.name) },
    )

    if (modelType == ColorizeModelType.MANGA_LIGHT) {
        CheckboxItem(label = stringResource(MR.strings.ai_colorize_use_sam), pref = prefs.colorizeUseSam)

        ModelRow(
            title = stringResource(MR.strings.ai_colorizer_model),
            installed = lightInstalled,
            status = status,
            onDownload = { download(listOf(ModelKind.COLORIZER to prefs.colorizeModelUrl.get())) },
            onImport = {
                importKind = ModelKind.COLORIZER
                importLauncher.launch(arrayOf("*/*"))
            },
        )
        UrlField(stringResource(MR.strings.ai_colorizer_model_url), prefs.colorizeModelUrl)
    } else {
        ModelRow(
            title = stringResource(MR.strings.ai_colorunet_model),
            installed = unetInstalled,
            status = status,
            onDownload = { download(listOf(ModelKind.COLORUNET to prefs.colorUnetModelUrl.get())) },
            onImport = {
                importKind = ModelKind.COLORUNET
                importLauncher.launch(arrayOf("*/*"))
            },
        )
        UrlField(stringResource(MR.strings.ai_colorunet_model_url), prefs.colorUnetModelUrl)

        CheckboxItem(label = stringResource(MR.strings.ai_colorize_direct_mode), pref = prefs.colorizeDirectMode)
        CheckboxItem(label = stringResource(MR.strings.ai_colorize_force_fix), pref = prefs.colorizeForceFix)

        // Cover (color reference)
        CheckboxItem(label = stringResource(MR.strings.ai_cover_use), pref = prefs.colorizeUseCover)
        CheckboxItem(label = stringResource(MR.strings.ai_cover_auto), pref = prefs.colorizeAutoCover)
        ModelRow(
            title = stringResource(MR.strings.ai_cover_encoder),
            installed = coverEncoderInstalled,
            status = status,
            onDownload = { download(listOf(ModelKind.COVER_ENCODER to prefs.colorUnetEncoderUrl.get())) },
            onImport = {
                importKind = ModelKind.COVER_ENCODER
                importLauncher.launch(arrayOf("*/*"))
            },
        )
        UrlField(stringResource(MR.strings.ai_cover_encoder_url), prefs.colorUnetEncoderUrl)
        ModelRow(
            title = stringResource(MR.strings.ai_cover_colorizer),
            installed = coverColorizerInstalled,
            status = status,
            onDownload = { download(listOf(ModelKind.COLORUNET_REF to prefs.colorUnetRefModelUrl.get())) },
            onImport = {
                importKind = ModelKind.COLORUNET_REF
                importLauncher.launch(arrayOf("*/*"))
            },
        )
        UrlField(stringResource(MR.strings.ai_cover_colorizer_url), prefs.colorUnetRefModelUrl)
        ModelRow(
            title = stringResource(MR.strings.ai_cover_null_tokens),
            installed = nullTokensInstalled,
            status = status,
            onDownload = {
                val base = prefs.colorUnetRefModelUrl.get().trim().substringBeforeLast('/')
                download(listOf(ModelKind.NULL_TOKENS to "$base/null-tokens.bin"))
            },
            onImport = {
                importKind = ModelKind.NULL_TOKENS
                importLauncher.launch(arrayOf("*/*"))
            },
        )

        val mangaId = MangaTranslationContext.mangaId
        val useCover by prefs.colorizeUseCover.collectAsState()
        val hasCover = mangaId >= 0 &&
            remember(tick, mangaId) { CoverStore.state(context, mangaId) } != CoverStore.State.NONE
        Text(
            text = when {
                !coverColorizerInstalled -> stringResource(MR.strings.ai_active_plain)
                hasCover && useCover -> stringResource(MR.strings.ai_active_cover)
                nullTokensInstalled -> stringResource(MR.strings.ai_active_null)
                else -> stringResource(MR.strings.ai_active_plain)
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (mangaId >= 0) {
            val coverState = remember(tick, mangaId) { CoverStore.state(context, mangaId) }
            Text(
                text = when (coverState) {
                    CoverStore.State.NONE -> stringResource(MR.strings.ai_cover_status_none)
                    CoverStore.State.AUTO -> stringResource(MR.strings.ai_cover_status_auto)
                    CoverStore.State.MANUAL -> stringResource(MR.strings.ai_cover_status_manual)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Row(modifier = Modifier.padding(horizontal = 8.dp)) {
                TextButton(
                    onClick = {
                        scope.launch {
                            val bytes = withIOContext { CoverStore.currentPageBytes?.invoke() }
                            val message = when {
                                !CoverStore.filesReady(context) -> MR.strings.ai_cover_need_files
                                bytes == null -> MR.strings.ai_cover_no_page
                                else -> try {
                                    CoverStore.setCover(context, mangaId, bytes, manual = true)
                                    AiConfig.requestReload()
                                    MR.strings.ai_cover_set_done
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    MR.strings.ai_cover_set_failed
                                }
                            }
                            Toast.makeText(context, context.getString(message.resourceId), Toast.LENGTH_SHORT).show()
                            tick++
                        }
                    },
                ) { Text(stringResource(MR.strings.ai_cover_set_current)) }
                if (coverState != CoverStore.State.NONE) {
                    TextButton(
                        onClick = {
                            CoverStore.remove(context, mangaId)
                            AiConfig.requestReload()
                            tick++
                        },
                    ) { Text(stringResource(MR.strings.ai_cover_remove)) }
                }
            }
        }
    }

    IntSlider(stringResource(MR.strings.ai_colorize_max_mp), prefs.colorizeMaxMegapixels, 1..40) { "$it MP" }
    IntSlider(stringResource(MR.strings.ai_colorize_preload), prefs.colorizePreloadCount, 0..10) { "$it" }
}

@Composable
internal fun UpscaleSettings(prefs: AiPrefs) {
    val normalize by prefs.upscaleNormalizeEnabled.collectAsState()
    val finalPass by prefs.upscaleFinalPassEnabled.collectAsState()

    CheckboxItem(label = stringResource(MR.strings.ai_upscale_enabled), pref = prefs.upscaleEnabled)
    Text(
        text = stringResource(MR.strings.ai_upscale_pipeline_order),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )

    CheckboxItem(label = stringResource(MR.strings.ai_upscale_shrink_enabled), pref = prefs.upscaleNormalizeEnabled)
    if (normalize) {
        IntSlider(stringResource(MR.strings.ai_upscale_shrink_side), prefs.upscaleNormalizeShortSide, 600..1600) { "$it px" }
    }

    UpscalerModelsSection(prefs) // steps 2 and 3

    CheckboxItem(label = stringResource(MR.strings.ai_upscale_final_pass), pref = prefs.upscaleFinalPassEnabled)
    if (finalPass) {
        CheckboxItem(
            label = stringResource(MR.strings.ai_upscale_final_keep_size),
            pref = prefs.upscaleFinalPassKeepSize,
        )
        IntSlider(stringResource(MR.strings.ai_upscale_final_max_mp), prefs.upscaleFinalPassMaxMegapixels, 1..12) { "$it MP" }
    }

    IntSlider(stringResource(MR.strings.ai_upscale_max_mp), prefs.upscaleMaxMegapixels, 1..12) { "$it MP" }
    IntSlider(stringResource(MR.strings.ai_upscale_max_output_mp), prefs.upscaleMaxOutputMegapixels, 2..40) { "$it MP" }
    IntSlider(stringResource(MR.strings.ai_upscale_preload), prefs.upscalePreloadCount, 0..10) { "$it" }
}

/** Settings of the phone, not of a manga: memory, cache, threads and hardware. Shown in the app settings. */
@Composable
internal fun PerformanceSettings(prefs: AiPrefs) {
    AccelerationSection(prefs)
    ScaledSlider(stringResource(MR.strings.ai_memory_budget), prefs.aiMemoryBudgetMb, 128, 2..48)
    ScaledSlider(stringResource(MR.strings.ai_cache_size), prefs.aiCacheSizeMb, 256, 1..32)
    IntSlider(stringResource(MR.strings.ai_page_preload), prefs.pagePreloadCount, 1..16) { "$it" }
}

// endregion

@Composable
private fun IntSlider(label: String, pref: Preference<Int>, range: IntRange, text: (Int) -> String) {
    val value by pref.collectAsState()
    SliderItem(
        label = label,
        value = value,
        valueRange = range,
        valueString = text(value),
        onChange = { pref.set(it) },
    )
}

/** A slider over a value stored in MB, moving in steps of [unit] MB. */
@Composable
private fun ScaledSlider(label: String, pref: Preference<Int>, unit: Int, range: IntRange) {
    val value by pref.collectAsState()
    val steps = (value / unit).coerceIn(range)
    SliderItem(
        label = label,
        value = steps,
        valueRange = range,
        valueString = "${steps * unit} MB",
        onChange = { pref.set(it * unit) },
    )
}

@Composable
private fun ModelChoice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 2.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp))
    }
}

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
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

@Composable
private fun ModelRow(
    title: String,
    installed: Boolean,
    status: String,
    onDownload: () -> Unit,
    onImport: (() -> Unit)?,
) {
    val state = when {
        status.isNotEmpty() -> status
        installed -> stringResource(MR.strings.ai_model_installed)
        else -> stringResource(MR.strings.ai_model_not_installed)
    }
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(text = "$title: $state", style = MaterialTheme.typography.bodyMedium)
        Row {
            TextButton(onClick = onDownload) { Text(stringResource(MR.strings.ai_model_download)) }
            if (onImport != null) {
                TextButton(onClick = onImport) { Text(stringResource(MR.strings.ai_model_import)) }
            }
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
