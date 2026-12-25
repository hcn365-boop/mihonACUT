package eu.kanade.presentation.reader.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ExpandLess
import mihon.icons.materialsymbols.rounded.ExpandMore
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.BaseSliderItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.theme.header
import tachiyomi.presentation.core.util.collectAsState
import tachiyomi.presentation.core.util.secondaryItemAlpha

// Building blocks of the AI settings pages: notes, a folded "advanced" part, a reset button and sliders that
// show their own hint and mark a value that is not the default one.

/** A short explanation under a setting or a group of settings. */
@Composable
internal fun SettingsNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp)
            .secondaryItemAlpha(),
    )
}

/**
 * A group of related settings inside a thin border, so that groups are told apart by the border and not by
 * empty space.
 */
@Composable
internal fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = Color.Transparent),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp), content = content)
    }
}

/**
 * The settings that are rarely changed, folded until the header is tapped. The header says how many of
 * [changed] differ from their default value, so a changed setting is not forgotten inside a folded part.
 */
@Composable
internal fun AdvancedSettings(
    changed: List<Preference<*>>,
    title: String = stringResource(MR.strings.ai_advanced_settings),
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val changedCount = changedCount(changed)

    Column {
        HorizontalDivider(modifier = Modifier.padding(top = 8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.header)
                Text(
                    text = if (changedCount > 0) {
                        stringResource(MR.strings.ai_advanced_changed, changedCount)
                    } else {
                        stringResource(MR.strings.ai_advanced_all_default)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.secondaryItemAlpha(),
                )
            }
            Icon(
                imageVector = if (expanded) MaterialSymbols.Rounded.ExpandLess else MaterialSymbols.Rounded.ExpandMore,
                contentDescription = null,
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(content = content)
        }
    }
}

/**
 * Puts every setting of [prefs] back to its default value, after the user confirms. The button is dimmed when
 * nothing differs from the defaults.
 */
@Composable
internal fun ResetToDefaultsButton(prefs: List<Preference<*>>) {
    var confirm by remember { mutableStateOf(false) }
    val changedCount = changedCount(prefs)

    TextButton(
        onClick = { confirm = true },
        enabled = changedCount > 0,
        modifier = Modifier.padding(horizontal = 8.dp),
    ) {
        Text(stringResource(MR.strings.ai_reset_defaults))
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(MR.strings.ai_reset_defaults_title)) },
            text = { Text(stringResource(MR.strings.ai_reset_defaults_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        prefs.forEach { it.resetToDefault() }
                        confirm = false
                    },
                ) {
                    Text(stringResource(MR.strings.action_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

/** How many of [prefs] hold a value other than their default. Recomposes when one of them changes. */
@Composable
internal fun changedCount(prefs: List<Preference<*>>): Int {
    var count = 0
    prefs.forEach { pref ->
        val value = pref.collectAsState().value
        if (value != pref.defaultValue()) count++
    }
    return count
}

private fun <T> Preference<T>.resetToDefault() = set(defaultValue())

/** A slider over a whole-number setting. The value is shown on a colored pill when it is not the default. */
@Composable
internal fun PrefSlider(
    label: String,
    pref: Preference<Int>,
    range: IntRange,
    hint: String? = null,
    text: (Int) -> String = { "$it" },
) {
    val value by pref.collectAsState()
    BaseSliderItem(
        value = value,
        valueRange = range,
        title = label,
        onChange = { pref.set(it) },
        modifier = Modifier.padding(
            horizontal = SettingsItemsPaddings.Horizontal,
            vertical = SettingsItemsPaddings.Vertical,
        ),
        subtitle = hint,
        valueString = text(value),
        titleStyle = MaterialTheme.typography.bodyMedium,
        pillColor = pillColor(changed = value != pref.defaultValue()),
    )
}

/** A slider over a setting that is kept in real units but moves in steps of [unit] (MB, characters...). */
@Composable
internal fun ScaledPrefSlider(
    label: String,
    pref: Preference<Int>,
    unit: Int,
    range: IntRange,
    hint: String? = null,
    text: (Int) -> String = { "$it" },
) {
    val value by pref.collectAsState()
    val position = (value / unit).coerceIn(range)
    BaseSliderItem(
        value = position,
        valueRange = range,
        title = label,
        onChange = { pref.set(it * unit) },
        modifier = Modifier.padding(
            horizontal = SettingsItemsPaddings.Horizontal,
            vertical = SettingsItemsPaddings.Vertical,
        ),
        subtitle = hint,
        valueString = text(position * unit),
        titleStyle = MaterialTheme.typography.bodyMedium,
        pillColor = pillColor(changed = value != pref.defaultValue()),
    )
}

@Composable
private fun pillColor(changed: Boolean): Color =
    if (changed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
