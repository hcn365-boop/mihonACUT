package eu.kanade.translation

import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Times every step of the page pipeline (decode, detector, ML Kit, Paddle, merge, translation, drawing) and
 * writes one block of lines for each page when it is done.
 *
 * The lines are written with the priority [priority] (ERROR), because the crash log of the app is made with
 * `logcat *:E -d` and only lines of that priority end up in `mihon_crash_logs.txt`. Look for the tag
 * `PipelineTrace`. Set [enabled] to false (or [priority] to DEBUG) to quiet it.
 *
 * Inside a [page] every [step] and [note] belongs to that page, also in the coroutines started inside it, so
 * the code that does the work does not need to know which page it works for.
 */
object PipelineTrace {

    @Volatile
    var enabled: Boolean = true

    private val priority = LogPriority.ERROR

    private class PageTrace(val id: String, val title: String) {
        private class Entry(val name: String, val startMs: Long, val durationMs: Long, val detail: String)

        private val startNs = System.nanoTime()
        private val entries = ConcurrentLinkedQueue<Entry>()

        fun record(name: String, fromNs: Long, toNs: Long, detail: String) {
            entries.add(Entry(name, (fromNs - startNs) / NS_PER_MS, (toNs - fromNs) / NS_PER_MS, detail))
        }

        fun render(): String {
            val totalMs = (System.nanoTime() - startNs) / NS_PER_MS
            val header = "page $id total=${totalMs}ms${if (title.isNotEmpty()) "  $title" else ""}"
            val body = entries.sortedBy { it.startMs }.joinToString("\n") {
                String.format(Locale.ROOT, "  +%-6d %-30s %6d ms  %s", it.startMs, it.name, it.durationMs, it.detail)
            }
            return if (body.isEmpty()) header else "$header\n$body"
        }
    }

    private class TraceElement(val trace: PageTrace) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<TraceElement>
    }

    private const val NS_PER_MS = 1_000_000L

    /** Runs [block] as the work of one page; all the steps inside are written together when it ends. */
    suspend fun <T> page(id: String, title: String = "", block: suspend () -> T): T {
        if (!enabled) return block()
        val trace = PageTrace(id, title)
        try {
            return withContext(TraceElement(trace)) { block() }
        } finally {
            write(trace.render())
        }
    }

    /** Runs [block] and records how long it took. [detail] makes a short remark from its result. */
    suspend fun <T> step(name: String, detail: (T) -> String = { "" }, block: suspend () -> T): T {
        if (!enabled) return block()
        val trace = currentCoroutineContext()[TraceElement]?.trace
        val start = System.nanoTime()
        var info = ""
        try {
            val result = block()
            info = runCatching { detail(result) }.getOrDefault("")
            return result
        } catch (e: CancellationException) {
            info = "cancelled"
            throw e
        } catch (e: Throwable) {
            info = "FAILED ${e.javaClass.simpleName}"
            throw e
        } finally {
            record(trace, name, start, System.nanoTime(), info)
        }
    }

    /** A remark in the lines of the page, with no duration (or one that was measured elsewhere). */
    suspend fun note(name: String, detail: String, durationMs: Long = 0L) {
        if (!enabled) return
        val trace = currentCoroutineContext()[TraceElement]?.trace
        val now = System.nanoTime()
        record(trace, name, now - durationMs * NS_PER_MS, now, detail)
    }

    /** A line on its own, for work that does not belong to one page (a request for several pages, drawing). */
    fun event(text: String) {
        if (enabled) write(text)
    }

    /** Measures a part of a block that is repeated many times, for [summary]. */
    class Timed<T>(val value: T, val ms: Long)

    suspend inline fun <T> timed(block: suspend () -> T): Timed<T> {
        val start = System.nanoTime()
        val value = block()
        return Timed(value, (System.nanoTime() - start) / 1_000_000L)
    }

    /** Elapsed time between calls of [lap], for code that is not a coroutine. */
    class Stopwatch {
        private var last = System.nanoTime()

        fun lap(): Long {
            val now = System.nanoTime()
            val ms = (now - last) / NS_PER_MS
            last = now
            return ms
        }
    }

    fun stopwatch() = Stopwatch()

    /** "n=14 sum=820ms max=190ms" for the times of many small jobs. */
    fun summary(times: List<Long>): String =
        if (times.isEmpty()) "n=0" else "n=${times.size} sum=${times.sum()}ms max=${times.max()}ms"

    private fun record(trace: PageTrace?, name: String, fromNs: Long, toNs: Long, detail: String) {
        if (trace != null) {
            trace.record(name, fromNs, toNs, detail)
        } else {
            write("$name ${(toNs - fromNs) / NS_PER_MS} ms  $detail")
        }
    }

    private fun write(text: String) {
        logcat(priority) { text }
    }
}
