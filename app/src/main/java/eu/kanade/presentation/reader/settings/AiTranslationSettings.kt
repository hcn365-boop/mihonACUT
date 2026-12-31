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
import tachiyomi.presentation.core.components.HeadingItem
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/** Translation part of the AI tab: what is used every day first, the rarely changed settings folded below. */
@Composable
internal fun TranslationSection(prefs: AiPrefs, inReader: Boolean = false) {
    val enabled by prefs.translateEnabled.collectAsState()
    SettingsCard {
        CheckboxItem(label = stringResource(MR.strings.ai_translate_enabled), pref = prefs.translateEnabled)
        if (enabled && inReader) {
            CheckboxItem(
                label = stringResource(MR.strings.ai_translate_show_original),
                pref = prefs.translateShowOriginal,
            )
        }
    }
    if (!enabled) return

    val readable = { name: String -> name.lowercase().replaceFirstChar { it.uppercase() } }
    val ocrModeName by prefs.translationOcrMode.collectAsState()

    SettingsCard {
        HeadingItem(MR.strings.ai_section_languages)
        LanguageChoiceRow(stringResource(MR.strings.ai_translate_source_lang), prefs.translateFrom, ocrModeName)
        ChoiceRow(
            label = stringResource(MR.strings.ai_translate_to),
            pref = prefs.translateTo,
            options = TextTranslatorLanguage.entries.map { it.name to readable(it.name) },
        )
    }

    SettingsCard {
        ReadingAndTranslationSettings(prefs, readable, ocrModeName)
    }

    SettingsCard {
        TranslationTestButton(prefs = prefs)
        TranslationDeleteButtons(inReader)
    }

    AdvancedSettings(changed = translationTuningPrefs(prefs)) {
        SettingsCard { TranslationFiltersSettings(prefs, inReader) }
        SettingsCard { TranslationRequestSettings(prefs) }
    }
}

/** The reading mode, the translation engine with its fields, and the font. */
@Composable
private fun ReadingAndTranslationSettings(prefs: AiPrefs, readable: (String) -> String, ocrModeName: String) {
    HeadingItem(MR.strings.ai_section_reading_translation)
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
    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_engine),
        pref = prefs.translationEngine,
        options = TextTranslators.entries.map { it.name to it.label },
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
    ChoiceRow(
        label = stringResource(MR.strings.ai_translate_font),
        pref = prefs.translationFont,
        options = TranslationFont.entries.map { it.name to it.label },
    )
}

/** How the language of a page is found, and which pieces of text are left out. */
@Composable
private fun TranslationFiltersSettings(prefs: AiPrefs, inReader: Boolean) {
    HeadingItem(MR.strings.ai_section_translation_filters)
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
    val pinnedMangaId = MangaTranslationContext.mangaId
    if (inReader && pinnedMangaId >= 0) {
        val pinPref = remember(pinnedMangaId) { prefs.pinLanguage(pinnedMangaId) }
        CheckboxItem(
            label = stringResource(MR.strings.ai_translate_pin_language),
            pref = pinPref,
        )
    }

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
        PrefSlider(stringResource(MR.strings.ai_translate_latin_min_letters), prefs.translateLatinMinLetters, 1..6)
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
}

/** How pages are grouped into requests to the translator, and how many are prepared ahead. */
@Composable
private fun TranslationRequestSettings(prefs: AiPrefs) {
    HeadingItem(MR.strings.ai_section_translation_requests)
    PrefSlider(
        label = stringResource(MR.strings.ai_translate_pages_per_request),
        pref = prefs.translatePagesPerRequest,
        range = 1..10,
        hint = stringResource(MR.strings.ai_translate_pages_per_request_hint),
    )
    ScaledPrefSlider(
        label = stringResource(MR.strings.ai_translate_max_chars),
        pref = prefs.translateMaxChars,
        unit = 100,
        range = 5..80,
        hint = stringResource(MR.strings.ai_translate_max_chars_hint),
    )
    PrefSlider(
        label = stringResource(MR.strings.ai_translate_max_wait),
        pref = prefs.translateMaxWaitSeconds,
        range = 1..30,
        hint = stringResource(MR.strings.ai_translate_max_wait_hint),
    ) { "$it s" }
    PrefSlider(
        label = stringResource(MR.strings.ai_translate_preload),
        pref = prefs.translatePreloadCount,
        range = 0..10,
        hint = stringResource(MR.strings.ai_translate_preload_hint),
    )
}

/** The options and sliders of the translation settings that the reset button puts back. */
internal fun translationTuningPrefs(prefs: AiPrefs): List<Preference<*>> = listOf(
    prefs.translateAutoLanguage,
    prefs.translateAutoFromTitle,
    prefs.translateAutoFromSource,
    prefs.translateConfirmLanguage,
    prefs.translateFilterWordsEnabled,
    prefs.translateLatinFilterEnabled,
    prefs.translateLatinMinLetters,
    prefs.translateLatinKeepCommon,
    prefs.translateSkipSameLanguage,
    prefs.translatePagesPerRequest,
    prefs.translateMaxChars,
    prefs.translateMaxWaitSeconds,
    prefs.translatePreloadCount,
)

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
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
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
            modifier = Modifier.padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 2.dp),
        )
    }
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
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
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
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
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
