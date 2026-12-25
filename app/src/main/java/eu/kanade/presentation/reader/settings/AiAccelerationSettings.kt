package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.Acceleration
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * Where the colorizer and the upscaler run. NNAPI may use the GPU or NPU, or may be slower or give
 * different colors on some phones, so each model has its own switch. A change applies to the next
 * page that is processed. The threads and the finer options are folded.
 */
@Composable
internal fun AccelerationSection(prefs: AiPrefs) {
    SettingsCard {
        SettingsNote(stringResource(MR.strings.ai_accel_summary))
        AccelerationRow(stringResource(MR.strings.ai_colorize_runs_on), prefs.colorizeAcceleration)
        AccelerationRow(stringResource(MR.strings.ai_upscale_runs_on), prefs.upscaleAcceleration)
        SettingsNote(stringResource(MR.strings.ai_accel_backends_desc))
    }

    val autoLabel = stringResource(MR.strings.label_auto)
    AdvancedSettings(
        changed = accelerationAdvancedPrefs(prefs),
        title = stringResource(MR.strings.ai_accel_advanced_title),
    ) {
        PrefSlider(stringResource(MR.strings.ai_cpu_threads), prefs.aiThreads, 0..8) {
            if (it == 0) autoLabel else "$it"
        }
        CheckboxItem(
            label = stringResource(MR.strings.ai_fast_cores_only),
            pref = prefs.aiFastCoresOnly,
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_thread_spinning),
            pref = prefs.aiThreadSpinning,
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_nnapi_fp16),
            pref = prefs.aiNnapiFp16,
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_nnapi_accelerators_only),
            pref = prefs.aiNnapiAcceleratorsOnly,
        )
        SettingsNote(stringResource(MR.strings.ai_accel_reload_notice))
    }
}

private fun accelerationAdvancedPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.aiThreads,
    prefs.aiFastCoresOnly,
    prefs.aiThreadSpinning,
    prefs.aiNnapiFp16,
    prefs.aiNnapiAcceleratorsOnly,
)

/** The hardware settings that the reset button of the performance screen puts back. */
internal fun accelerationTuningPrefs(prefs: AiPrefs): List<Preference<*>> =
    listOf<Preference<*>>(prefs.colorizeAcceleration, prefs.upscaleAcceleration) + accelerationAdvancedPrefs(prefs)

@Composable
private fun AccelerationRow(label: String, pref: Preference<String>) {
    val current by pref.collectAsState()
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(Acceleration.fromName(current).name) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                Acceleration.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.name) },
                        onClick = {
                            pref.set(option.name)
                            open = false
                        },
                    )
                }
            }
        }
    }
}
