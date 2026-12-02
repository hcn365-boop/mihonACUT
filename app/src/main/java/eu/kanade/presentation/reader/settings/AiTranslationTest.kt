package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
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
import eu.kanade.tachiyomi.ui.reader.colorize.AiConfig
import eu.kanade.tachiyomi.ui.reader.colorize.AiPrefs
import eu.kanade.translation.model.PageTranslation
import eu.kanade.translation.model.TranslationBlock
import eu.kanade.translation.recognizer.TextRecognizerLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import kotlin.coroutines.cancellation.CancellationException

/**
 * Translates one short sentence with the engine and settings currently chosen, so a wrong key,
 * model name or server address shows up here instead of silently on a page.
 */
@Composable
internal fun TranslationTestButton(prefs: AiPrefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }

    TextButton(
        enabled = !running,
        modifier = Modifier.padding(horizontal = 8.dp),
        onClick = {
            // The settings of the tab that is open (real-time or batch), not only the real-time ones.
            val settings = AiConfig.translationFor(prefs)?.settings
            if (settings == null) {
                result = context.getString(MR.strings.ai_translate_test_disabled.resourceId)
                return@TextButton
            }
            running = true
            scope.launch {
                result = withContext(Dispatchers.IO) {
                    try {
                        val page = PageTranslation(imgWidth = 100f, imgHeight = 100f)
                        page.blocks = mutableListOf(
                            TranslationBlock(
                                text = sampleText(settings.from),
                                width = 50f,
                                height = 20f,
                                symWidth = 10f,
                                symHeight = 10f,
                                angle = 0f,
                                x = 0f,
                                y = 0f,
                            ),
                        )
                        settings.engine.build(settings).use { it.translate(mutableMapOf("test" to page)) }
                        val translated = page.blocks.first().translation
                        "${settings.engine.label}\n\n${
                            translated.ifBlank { context.getString(MR.strings.ai_translate_test_empty.resourceId) }
                        }"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        context.getString(
                            MR.strings.ai_translate_test_error.resourceId,
                            e.message ?: e::class.java.simpleName,
                        )
                    }
                }
                running = false
            }
        },
    ) {
        Text(
            stringResource(
                if (running) MR.strings.ai_translate_testing else MR.strings.ai_translate_test_button,
            ),
        )
    }

    result?.let { text ->
        AlertDialog(
            onDismissRequest = { result = null },
            title = { Text(stringResource(MR.strings.ai_translate_test_title)) },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { result = null }) {
                    Text(stringResource(MR.strings.action_ok))
                }
            },
        )
    }
}

private fun sampleText(language: TextRecognizerLanguage): String = when (language) {
    TextRecognizerLanguage.JAPANESE -> "こんにちは、お元気ですか？"
    TextRecognizerLanguage.CHINESE -> "你好，你好吗？"
    TextRecognizerLanguage.KOREAN -> "안녕하세요, 잘 지내세요?"
    else -> "Hello, how are you?"
}
