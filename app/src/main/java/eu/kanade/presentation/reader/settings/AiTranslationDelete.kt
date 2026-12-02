package eu.kanade.presentation.reader.settings

import android.widget.Toast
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
import dev.icerock.moko.resources.StringResource
import eu.kanade.translation.MangaTranslationContext
import eu.kanade.translation.TranslationCleaner
import eu.kanade.translation.TranslationStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

private enum class DeleteAction(val buttonRes: StringResource, val questionRes: StringResource) {
    CHAPTER(
        MR.strings.ai_translate_delete_chapter,
        MR.strings.ai_translate_delete_chapter_desc,
    ),
    MANGA(
        MR.strings.ai_translate_delete_manga,
        MR.strings.ai_translate_delete_manga_desc,
    ),
    ALL(
        MR.strings.ai_translate_delete_all,
        MR.strings.ai_translate_delete_all_desc,
    ),
}

/**
 * The delete buttons follow where the user is: inside a manga (the reader) there are two, for the chapter and
 * for the whole manga; in the general settings there is only one, for everything.
 */
@Composable
internal fun TranslationDeleteButtons(inReader: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var size by remember { mutableStateOf(TranslationStore.sizeBytes(context)) }
    var pending by remember { mutableStateOf<DeleteAction?>(null) }
    val inManga = inReader && MangaTranslationContext.mangaId >= 0

    if (inManga) {
        TextButton(onClick = { pending = DeleteAction.CHAPTER }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(DeleteAction.CHAPTER.buttonRes))
        }
        TextButton(onClick = { pending = DeleteAction.MANGA }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(DeleteAction.MANGA.buttonRes))
        }
    } else {
        TextButton(onClick = { pending = DeleteAction.ALL }, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(
                stringResource(
                    MR.strings.ai_translate_delete_all_with_size,
                    stringResource(DeleteAction.ALL.buttonRes),
                    size / 1024,
                ),
            )
        }
    }

    pending?.let { action ->
        val actionTitle = stringResource(action.buttonRes)
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(MR.strings.ai_translate_delete_confirm_title, actionTitle)) },
            text = { Text(stringResource(action.questionRes)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pending = null
                        scope.launch {
                            // Files on shared storage can be slow to delete, so this is not done on the main thread.
                            val deleted = withContext(Dispatchers.IO) {
                                when (action) {
                                    DeleteAction.CHAPTER -> TranslationCleaner.deleteChapter(context)
                                    DeleteAction.MANGA -> TranslationCleaner.deleteManga(context)
                                    DeleteAction.ALL -> {
                                        TranslationCleaner.deleteAll(context)
                                        -1
                                    }
                                }
                            }
                            size = TranslationStore.sizeBytes(context)
                            val message = if (deleted >= 0) {
                                context.getString(MR.strings.ai_translate_deleted_count.resourceId, deleted)
                            } else {
                                context.getString(MR.strings.ai_translate_deleted_done.resourceId)
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    },
                ) { Text(stringResource(MR.strings.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}
