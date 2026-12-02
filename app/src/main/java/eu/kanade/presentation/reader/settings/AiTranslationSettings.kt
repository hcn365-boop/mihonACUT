package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import eu.kanade.translation.MangaTranslationContext
import eu.kanade.translation.OcrLanguages
import eu.kanade.translation.OcrMode
import eu.kanade.translation.TranslationFont
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import eu.kanade.translation.translator.TextTranslatorLanguage
import eu.kanade.translation.translator.TextTranslators
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/** Translation part of the AI tab. */
@Composable
internal fun TranslationSection(prefs: AiPrefs, inReader: Boolean = false) {
    val enabled by prefs.translateEnabled.collectAsState()
    CheckboxItem(label = stringResource(MR.strings.ai_translate_enabled), pref = prefs.translateEnabled)
    if (!enabled) return

    val readable = { name: String -> name.lowercase().replaceFirstChar { it.uppercase() } }

    val ocrModeName by prefs.translationOcrMode.collectAsState()
    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_ocr_mode),
        pref = prefs.translationOcrMode,
        options = OcrMode.entries.map { it.name to readable(it.name) },
    )
    if (ocrModeName.equals("HYBRID", ignoreCase = true)) {
        CheckboxItem(
            label = stringResource(MR.strings.ai_translate_hybrid_paddle),
            pref = prefs.translateHybridPaddleBox,
        )
    }
    LanguageChoiceRow(stringResource(MR.strings.ai_translate_source_lang), prefs.translateFrom, ocrModeName)

    CheckboxItem(
        label = stringResource(MR.strings.ai_translate_auto_lang),
        pref = prefs.translateAutoLanguage,
    )
    val autoLanguage by prefs.translateAutoLanguage.collectAsState()
    if (autoLanguage) {
        CheckboxItem(
            label = stringResource(MR.strings.ai_translate_auto_from_title),
            pref = prefs.translateAutoFromTitle,
        )
        CheckboxItem(
            label = stringResource(MR.strings.ai_translate_auto_from_source),
            pref = prefs.translateAutoFromSource,
        )
    }
    CheckboxItem(
        label = stringResource(MR.strings.ai_translate_confirm_lang),
        pref = prefs.translateConfirmLanguage,
    )

    CheckboxItem(
        label = stringResource(MR.strings.ai_translate_filter_words_enabled),
        pref = prefs.translateFilterWordsEnabled,
    )
    val filterWords by prefs.translateFilterWordsEnabled.collectAsState()
    if (filterWords) {
        TextSetting(stringResource(MR.strings.ai_translate_filter_words), prefs.translateFilterWords)
    }
    CheckboxItem(
        label = stringResource(MR.strings.ai_translate_latin_filter_enabled),
        pref = prefs.translateLatinFilterEnabled,
    )
    val latinFilter by prefs.translateLatinFilterEnabled.collectAsState()
    if (latinFilter) {
        TSlider(stringResource(MR.strings.ai_translate_latin_min_letters), prefs.translateLatinMinLetters, 1..6) { "$it" }
        CheckboxItem(
            label = stringResource(MR.strings.ai_translate_latin_keep_common),
            pref = prefs.translateLatinKeepCommon,
        )
        TextSetting(stringResource(MR.strings.ai_translate_latin_keep_words), prefs.translateLatinKeepWords)
    }
    CheckboxItem(
        label = stringResource(MR.strings.ai_translate_skip_same_lang),
        pref = prefs.translateSkipSameLanguage,
    )
    val skipSame by prefs.translateSkipSameLanguage.collectAsState()
    val mangaId = MangaTranslationContext.mangaId
    if (skipSame && inReader && mangaId >= 0) {
        val forcePref = remember(mangaId) { prefs.forceTranslate(mangaId) }
        val forced by forcePref.collectAsState()
        TextButton(onClick = { forcePref.set(!forced) }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(
                stringResource(
                    if (forced) {
                        MR.strings.ai_translate_force_manga_stop
                    } else {
                        MR.strings.ai_translate_force_manga_start
                    },
                ),
            )
        }
    }

    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_to),
        pref = prefs.translateTo,
        options = TextTranslatorLanguage.entries.map { it.name to readable(it.name) },
    )
    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_engine),
        pref = prefs.translationEngine,
        options = TextTranslators.entries.map { it.name to it.label },
    )
    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_font),
        pref = prefs.translationFont,
        options = TranslationFont.entries.map { it.name to it.label },
    )

    val engineName by prefs.translationEngine.collectAsState()
    val engine = TextTranslators.fromName(engineName)
    if (engine == TextTranslators.GEMINI || engine == TextTranslators.OPENROUTER) {
        TextSetting(stringResource(MR.strings.ai_translate_model_name), prefs.translationModel)
        TextSetting(stringResource(MR.strings.ai_translate_api_key), prefs.translationApiKey, secret = true)
        TextSetting(stringResource(MR.strings.ai_translate_temperature), prefs.translationTemperature)
        TextSetting(stringResource(MR.strings.ai_translate_max_tokens), prefs.translationMaxTokens)
    }
    if (engine == TextTranslators.LIBRETRANSLATE || engine == TextTranslators.LMSTUDIO) {
        TextSetting(stringResource(MR.strings.ai_translate_server_url), prefs.translationServerUrl)
    }

    TSlider(stringResource(MR.strings.ai_translate_collision_padding), prefs.translateCollisionPadding, 100..200) { "$it%" }

    TSlider(stringResource(MR.strings.ai_translate_pages_per_request), prefs.translatePagesPerRequest, 1..10) { "$it" }
    ScaledChars(stringResource(MR.strings.ai_translate_max_chars), prefs.translateMaxChars)
    TSlider(stringResource(MR.strings.ai_translate_max_wait), prefs.translateMaxWaitSeconds, 1..30) { "$it s" }
    TSlider(stringResource(MR.strings.ai_translate_preload), prefs.translatePreloadCount, 0..10) { "$it" }

    TranslationTestButton(prefs = prefs)

    TranslationDeleteButtons(inReader)
}

/** Page language list for the chosen OCR engine: the main languages first, then the others. */
@Composable
private fun LanguageChoiceRow(label: String, pref: Preference<String>, ocrModeName: String) {
    val context = LocalContext.current
    val current by pref.collectAsState()
    val mode = OcrMode.entries.firstOrNull { it.name.equals(ocrModeName, ignoreCase = true) } ?: OcrMode.MLKIT
    val languages = remember(mode) { OcrLanguages.available(context, mode) }
    val selected = TextRecognizerLanguage.entries.firstOrNull { it.name.equals(current, ignoreCase = true) }
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(selected?.label ?: current) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                val main = languages.filter { it.primary }
                val others = languages.filter { !it.primary }
                main.forEach { language ->
                    DropdownMenuItem(
                        text = { Text(language.label) },
                        onClick = {
                            pref.set(language.name)
                            open = false
                        },
                    )
                }
                if (others.isNotEmpty()) HorizontalDivider()
                others.forEach { language ->
                    DropdownMenuItem(
                        text = { Text(language.label) },
                        onClick = {
                            pref.set(language.name)
                            open = false
                        },
                    )
                }
            }
        }
    }
    if (selected != null && selected !in languages) {
        Text(
            text = stringResource(MR.strings.ai_translate_ocr_fallback, selected.label),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun TSlider(label: String, pref: Preference<Int>, range: IntRange, text: (Int) -> String) {
    val value by pref.collectAsState()
    SliderItem(
        label = label,
        value = value,
        valueRange = range,
        valueString = text(value),
        onChange = { pref.set(it) },
    )
}

/** Characters per request, in steps of 100. */
@Composable
private fun ScaledChars(label: String, pref: Preference<Int>) {
    val value by pref.collectAsState()
    val steps = (value / 100).coerceIn(5..80)
    SliderItem(
        label = label,
        value = steps,
        valueRange = 5..80,
        valueString = "${steps * 100}",
        onChange = { pref.set(it * 100) },
    )
}

@Composable
private fun TextSetting(label: String, pref: Preference<String>, secret: Boolean = false) {
    val value by pref.collectAsState()
    OutlinedTextField(
        value = value,
        onValueChange = { pref.set(it) },
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/** A setting stored as a name, chosen from a drop-down list of (name, label) options. */
@Composable
private fun ChoiceRow(label: String, pref: Preference<String>, options: List<Pair<String, String>>) {
    val current by pref.collectAsState()
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) {
                Text(options.firstOrNull { it.first.equals(current, ignoreCase = true) }?.second ?: current)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (name, text) ->
                    DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            pref.set(name)
                            open = false
                        },
                    )
                }
            }
        }
    }
}
