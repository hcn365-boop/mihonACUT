package eu.kanade.presentation.reader.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import eu.kanade.tachiyomi.ui.reader.colorize.Anime4kModels
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.SettingsItemsPaddings
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import kotlin.coroutines.cancellation.CancellationException

/**
 * Which upscaler runs: the built-in ACNet, or the Anime4K models (a restore model first, then an
 * upscale model). A model that is not on the phone yet is downloaded as soon as it is picked.
 */
@Composable
internal fun UpscalerModelsSection(prefs: AiPrefs, showUrl: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val restore by prefs.upscaleRestoreModel.collectAsState()
    val main by prefs.upscaleMainModel.collectAsState()
    var status by remember { mutableStateOf("") }
    // Changes after a download, so the "installed" marks are drawn again.
    var refresh by remember { mutableIntStateOf(0) }

    fun pick(pref: Preference<String>, name: String) {
        pref.set(name)
        if (name.isEmpty() || Anime4kModels.isInstalled(context, name)) return
        scope.launch {
            status = context.getString(MR.strings.ai_downloading_model.resourceId, name)
            try {
                Anime4kModels.download(context, name, prefs.upscaleModelsBaseUrl.get()) { progress ->
                    status = context.getString(
                        MR.strings.ai_downloading_model_progress.resourceId,
                        name,
                        (progress * 100).toInt(),
                    )
                }
                Toast.makeText(
                    context,
                    context.getString(MR.strings.ai_model_installed_toast.resourceId, name),
                    Toast.LENGTH_SHORT,
                ).show()
                // The pages that are open were made without this model: they are made again.
                AiConfig.requestReload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Toast.makeText(
                    context,
                    e.message ?: context.getString(MR.strings.ai_download_failed.resourceId),
                    Toast.LENGTH_LONG,
                ).show()
            }
            status = ""
            refresh++
        }
    }

    // `refresh` is read so the marks below are drawn again after a download.
    val installed = { name: String -> refresh >= 0 && Anime4kModels.isInstalled(context, name) }
    fun label(name: String, list: List<Anime4kModels.Entry>, none: String): String =
        list.firstOrNull { it.name == name }?.label ?: none

    val noneLabel = stringResource(MR.strings.none)

    SettingsCard {
        PickRow(
            label = stringResource(MR.strings.ai_upscale_clean_step),
            current = label(restore, Anime4kModels.restore, noneLabel),
            items = listOf("" to noneLabel) +
                Anime4kModels.restore.map { it.name to (if (installed(it.name)) "✓ " else "") + it.label },
            onPick = { pick(prefs.upscaleRestoreModel, it) },
        )
    }
    SettingsCard {
        PickRow(
            label = stringResource(MR.strings.ai_upscale_step),
            current = label(main, Anime4kModels.upscale, noneLabel),
            items = listOf("" to noneLabel) +
                Anime4kModels.upscale.map { it.name to (if (installed(it.name)) "✓ " else "") + it.label },
            onPick = { pick(prefs.upscaleMainModel, it) },
        )
        val scale = Anime4kModels.scaleOf(restore) * Anime4kModels.scaleOf(main)
        SettingsNote(if (status.isNotEmpty()) status else stringResource(MR.strings.ai_upscale_scale_summary, scale))
    }

    if (showUrl) UpscalerModelsUrlField(prefs)
}

/** The address the Anime4K models are downloaded from. */
@Composable
internal fun UpscalerModelsUrlField(prefs: AiPrefs) {
    val baseUrl by prefs.upscaleModelsBaseUrl.collectAsState()
    OutlinedTextField(
        value = baseUrl,
        onValueChange = { prefs.upscaleModelsBaseUrl.set(it) },
        label = { Text(stringResource(MR.strings.ai_upscale_models_url)) },
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
    )
}

/** A line with a title and a button that opens a list of (key, text) choices. */
@Composable
private fun PickRow(label: String, current: String, items: List<Pair<String, String>>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SettingsItemsPaddings.Horizontal, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(current) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                items.forEach { (key, text) ->
                    DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            onPick(key)
                            open = false
                        },
                    )
                }
            }
        }
    }
}
