package eu.kanade.tachiyomi.ui.reader.colorize

import android.content.Context
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.translation.PageTranslationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.Buffer

/**
 * Processes the pages after the one being read, in the background, so they are already done
 * (and cached) when the reader gets to them.
 *
 * One page at a time, nearest first, so a page the user opens never waits behind more than one job.
 * Only pages that are already downloaded are processed. Distances come from [AiConfig]:
 * a page `d` pages ahead is colorized if d <= colorizePreload and upscaled if d <= upscalePreload.
 * Its text is read and queued for translation if d <= the translation preload (see [TranslationConfig]).
 *
 * A page gets the translation work only together with the full treatment, so the translation preload
 * should not be larger than the colorize and upscale preloads that are switched on.
 * A page that gets only part of the work is not finished here: only the colorizer result is
 * stored (cheap to reuse later), because a half-processed image would not be shown.
 *
 * A page is marked done only after its work has finished. If the work is cancelled (the reader jumped
 * away) the page stays eligible and is picked up again when it is back in range.
 * If the reader opens the page that is being prefetched, [PageColorizer] lets the display wait for
 * that job instead of repeating it. If the reader opens a page that still needs the models while another page
 * is being prefetched, [PageColorizer] calls [cancelRunning] and the prefetch stops after the tile it is on.
 *
 * The first pages of the next chapter are prefetched too, once that chapter is loaded
 * (see [nextChapterProvider]), so a new chapter does not start cold.
 */
object AiPrefetcher {

    private class Target(val page: ReaderPage, val full: Boolean, val translate: Boolean)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var appContext: Context? = null
    private var current: ReaderPage? = null
    private var worker: Job? = null
    private var running: Target? = null
    private var doneSignature = ""
    private val done = HashSet<ReaderPage>()

    /** The chapter that follows the one being read, or null. Set by the reader's view model. */
    @Volatile
    var nextChapterProvider: (() -> ReaderChapter?)? = null

    /** Stops the page being prefetched (if any). Used when the page on screen needs the models right now. */
    fun cancelRunning() {
        synchronized(lock) {
            if (running != null) worker?.cancel()
        }
    }

    /** Called by the page holders once a page has been shown/loaded. */
    fun onPageShown(context: Context, page: ReaderPage) {
        synchronized(lock) {
            appContext = context.applicationContext
            current = page
            // Stop a job the reader has already passed or left far behind, so it stops holding the models.
            // (A model call that is already running cannot be interrupted; the cancel takes effect after it.)
            val target = running
            if (target != null && isStale(target.page, page)) {
                worker?.cancel()
            }
        }
        kick()
    }

    /** Wakes the worker, e.g. when a page finishes downloading. Safe to call from any thread. */
    fun kick() {
        synchronized(lock) {
            val context = appContext ?: return
            if (!AiConfig.anyEnabled) return
            if (worker?.isActive == true) return
            worker = scope.launch { work(context) }
        }
    }

    private suspend fun work(context: Context) {
        while (true) {
            val target = nextTarget() ?: break
            try {
                val open = target.page.stream
                val source = if (open == null) {
                    null
                } else {
                    try {
                        open().use { Buffer().readFrom(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
                if (source != null) {
                    PageColorizer.prefetch(context, source, target.full, target.translate)
                }
                // Reached only when the job was not cancelled. A page that could not be read is also marked,
                // otherwise this loop would pick it again forever.
                synchronized(lock) { done.add(target.page) }
            } finally {
                synchronized(lock) {
                    if (running === target) running = null
                }
            }
        }
        // The queue ran out, so the batch of translations will not grow: send it now instead of waiting for the
        // timer. (Not reached when the job was cancelled.)
        AiConfig.translation?.let { PageTranslationService.flushNow(it.limits) }
    }

    private fun lookahead(): Int {
        val colorAhead = if (AiConfig.colorizeEnabled) AiConfig.colorizePreload else 0
        val upscaleAhead = if (AiConfig.upscaleEnabled) AiConfig.upscalePreload else 0
        val translateAhead = AiConfig.translation?.preload ?: 0
        return maxOf(colorAhead, upscaleAhead, translateAhead)
    }

    /**
     * A running job is stale when it is in another chapter, behind the page being read, or further ahead
     * than the preload reaches. The page being read itself is not stale: the display waits for it.
     */
    private fun isStale(target: ReaderPage, page: ReaderPage): Boolean {
        val distance = distanceBetween(target, page) ?: return true
        return distance < 0 || distance > lookahead()
    }

    /** How many pages [target] is after [from], also across into the next chapter; null if unrelated. */
    private fun distanceBetween(target: ReaderPage, from: ReaderPage): Int? {
        if (target.chapter === from.chapter) return target.index - from.index
        val next = nextChapterProvider?.invoke() ?: return null
        if (target.chapter !== next) return null
        val size = from.chapter.pages?.size ?: return null
        return (size - 1 - from.index) + target.index + 1
    }

    /** The nearest downloaded page that still needs work, and what kind of work it gets. */
    private fun nextTarget(): Target? {
        synchronized(lock) {
            val page = current ?: return null
            val pages = page.chapter.pages ?: return null
            val translation = AiConfig.translation

            // Everything that changes what a processed page looks like must be in here, or pages
            // prefetched with the old settings would be considered done.
            val signature = "${AiConfig.colorizeEnabled}${AiConfig.colorizeIntensity}${AiConfig.upscaleEnabled}" +
                "${AiConfig.upscaleFinalPassEnabled}${AiConfig.normalizeSide}${AiConfig.saturation}" +
                "${translation != null}${translation?.ocrMode}"
            if (signature != doneSignature || done.size > 64) {
                done.clear()
                doneSignature = signature
            }

            val colorAhead = if (AiConfig.colorizeEnabled) AiConfig.colorizePreload else 0
            val upscaleAhead = if (AiConfig.upscaleEnabled) AiConfig.upscalePreload else 0
            val translateAhead = translation?.preload ?: 0
            val remaining = pages.size - 1 - page.index
            val nextPages by lazy { nextChapterProvider?.invoke()?.pages }
            for (distance in 1..maxOf(colorAhead, upscaleAhead, translateAhead)) {
                val candidate = (
                    if (distance <= remaining) {
                        pages.getOrNull(page.index + distance)
                    } else {
                        nextPages?.getOrNull(distance - remaining - 1)
                    }
                    ) ?: break
                if (candidate.stream == null || candidate in done) continue

                val color = AiConfig.colorizeEnabled && distance <= colorAhead
                val upscale = AiConfig.upscaleEnabled && distance <= upscaleAhead
                val translate = translation != null && distance <= translateAhead
                val full = color == AiConfig.colorizeEnabled && upscale == AiConfig.upscaleEnabled
                val target = when {
                    full -> Target(candidate, full = true, translate = translate)
                    color -> Target(candidate, full = false, translate = false)
                    // Upscale without the colorizer result would be thrown away, so it is skipped.
                    else -> null
                }
                if (target != null) {
                    running = target
                    return target
                }
            }
            return null
        }
    }
}
