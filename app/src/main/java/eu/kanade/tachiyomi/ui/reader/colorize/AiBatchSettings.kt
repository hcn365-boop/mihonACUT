package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * Settings of the batch processing: what the button next to a downloaded chapter does. They are kept
 * apart from the real-time settings (colorize, upscale and translate while reading), so the two can
 * differ, for example a heavier upscaler for chapters processed in advance.
 */
@Composable
internal fun BatchSettings(base: ReaderPreferences) {
    val prefs = remember { AiPrefs(base, null, "_post") }
    var open by remember { mutableIntStateOf(-1) }

    CheckboxItem(label = stringResource(MR.strings.ai_batch_auto_process), pref = base.postProcessAuto)
    CheckboxItem(label = stringResource(MR.strings.ai_batch_use_processed), pref = base.postUseProcessed)

    // Three independent options. The last one only matters when the translation is not drawn into the images.
    val keepOriginals by base.postKeepOriginals.collectAsState()
    val inImages by base.postTranslationInImages.collectAsState()
    CheckboxItem(label = stringResource(MR.strings.ai_batch_keep_originals), pref = base.postKeepOriginals)
    if (!keepOriginals) {
        Text(
            text = stringResource(MR.strings.ai_batch_replace_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
    }
    CheckboxItem(label = stringResource(MR.strings.ai_batch_draw_translation), pref = base.postTranslationInImages)
    if (inImages) {
        Text(
            text = stringResource(MR.strings.ai_batch_draw_translation_desc),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
    } else {
        CheckboxItem(
            label = stringResource(MR.strings.ai_batch_keep_translation_json),
            pref = base.postTranslationInFolder,
        )
    }
    Text(
        text = stringResource(MR.strings.ai_batch_processed_folder_info),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )
    TextButton(
        onClick = { prefs.applyBatchDefaults() },
        modifier = Modifier.padding(horizontal = 8.dp),
    ) {
        Text(stringResource(MR.strings.ai_batch_recommended_values))
    }
    Text(
        text = stringResource(MR.strings.ai_batch_recommended_desc),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )
    TextButton(
        onClick = { prefs.copyGeneralSettings() },
        modifier = Modifier.padding(horizontal = 8.dp),
    ) {
        Text(stringResource(MR.strings.ai_batch_copy_realtime))
    }

    Section(
        stringResource(MR.strings.ai_batch_section_colorize),
        open == 0,
        { open = if (open == 0) -1 else 0 },
    ) { ColorizeSettings(prefs) }
    Section(
        stringResource(MR.strings.ai_batch_section_upscale),
        open == 1,
        { open = if (open == 1) -1 else 1 },
    ) { UpscaleSettings(prefs) }
    Section(
        stringResource(MR.strings.ai_batch_section_translate),
        open == 2,
        { open = if (open == 2) -1 else 2 },
    ) {
        TranslationSection(prefs, inReader = false)
        OcrAdvancedSection(prefs)
    }
}

/** A title that opens and closes its settings. */
@Composable
private fun Section(title: String, expanded: Boolean, onToggle: () -> Unit, content: @Composable () -> Unit) {
    TextButton(
        onClick = onToggle,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        Text(
            text = (if (expanded) "▾  " else "▸  ") + title,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (expanded) {
        Column { content() }
    }
}
