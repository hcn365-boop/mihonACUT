package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.SystemClock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * Where an ONNX model runs.
 *
 * - [CPU]: ONNX Runtime's default CPU kernels.
 * - [XNNPACK]: the same CPU, but the convolution layers run in XNNPACK, a library tuned for phone processors.
 *   Often faster than [CPU] on models made of convolutions (the colorizer and the upscalers) when they are
 *   float32; the layers it cannot run stay on the default kernels. Falls back to [CPU] if this build of
 *   ONNX Runtime does not include it.
 * - [NNAPI]: lets Android hand the work to the phone's GPU, NPU or DSP when the maker provided a driver for it;
 *   operations it cannot run still fall back to the CPU. NNAPI is deprecated since Android 15 and on many recent
 *   phones it is not faster than [CPU].
 */
enum class Acceleration {
    CPU,
    XNNPACK,
    NNAPI,
    ;

    companion object {
        /** An unknown or removed name becomes [CPU]. */
        fun fromName(name: String?): Acceleration =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CPU
    }
}

internal object OrtSessions {

    /**
     * true: when the number of threads is left at 0 ("automatic"), only the fast cores of the phone are used.
     * ONNX Runtime would use all of them, and the slow cores then make every step wait for them.
     * false: leave it to ONNX Runtime.
     */
    private const val AUTOMATIC_THREADS_USE_FAST_CORES = true

    /**
     * true: the threads of ONNX Runtime sleep between two steps instead of waiting actively. A little slower per
     * step, but the processor heats up less (a hot phone slows itself down).
     */
    private const val DISABLE_THREAD_SPINNING = false

    /** A core counts as fast when its top frequency is at least this part of the fastest core's. */
    private const val FAST_CORE_FREQUENCY_RATIO = 0.75

    /**
     * @param threads CPU threads for the parts that run on the CPU; 0 means automatic
     * @return a session using [acceleration], or a plain CPU session if the accelerator is not available
     */
    fun create(env: OrtEnvironment, path: String, acceleration: Acceleration, threads: Int): OrtSession =
        open(path.substringAfterLast('/'), acceleration, threads) { env.createSession(path, it) }

    /** Same, for a model that is already in memory (for example one read from the assets). */
    fun createFromBytes(
        env: OrtEnvironment,
        bytes: ByteArray,
        name: String,
        acceleration: Acceleration,
        threads: Int,
    ): OrtSession = open(name, acceleration, threads) { env.createSession(bytes, it) }

    private inline fun open(
        model: String,
        acceleration: Acceleration,
        threads: Int,
        create: (OrtSession.SessionOptions) -> OrtSession,
    ): OrtSession {
        val startMs = SystemClock.elapsedRealtime()
        val resolved = resolveThreads(threads)

        when (acceleration) {
            Acceleration.NNAPI -> try {
                val session = create(options(resolved).apply { addNnapi() })
                logCreated("NNAPI", model, resolved, startMs)
                return session
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e)
            }
            Acceleration.XNNPACK -> try {
                val session = create(xnnpackOptions(resolved))
                logCreated("XNNPACK", model, resolved, startMs)
                return session
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e)
            }
            Acceleration.CPU -> Unit
        }

        val session = create(options(resolved))
        val label = if (acceleration == Acceleration.CPU) "CPU" else "CPU (fallback from $acceleration)"
        logCreated(label, model, resolved, startMs)
        return session
    }

    /** The options of a plain CPU session. */
    fun cpuOptions(threads: Int): OrtSession.SessionOptions = options(resolveThreads(threads))

    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        if (threads > 0) setIntraOpNumThreads(threads)
        if (DISABLE_THREAD_SPINNING) {
            runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
        }
    }

    /**
     * XNNPACK has its own thread pool, so the one of ONNX Runtime is reduced to a single thread: two pools of
     * full size would compete for the same cores. The call goes through reflection because not every version of
     * the ONNX Runtime library has it; when it is missing this throws and the caller falls back to the CPU.
     */
    private fun xnnpackOptions(threads: Int): OrtSession.SessionOptions {
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(1)
        if (DISABLE_THREAD_SPINNING) {
            runCatching { options.addConfigEntry("session.intra_op.allow_spinning", "0") }
        }
        val method = options.javaClass.methods.firstOrNull { it.name == "addXnnpack" && it.parameterTypes.size == 1 }
            ?: error("This ONNX Runtime build has no XNNPACK")
        val xnnpackThreads = if (threads > 0) threads else fastCoreCount()
        method.invoke(options, mapOf("intra_op_num_threads" to xnnpackThreads.toString()))
        return options
    }

    private fun resolveThreads(threads: Int): Int = when {
        threads > 0 -> threads
        AUTOMATIC_THREADS_USE_FAST_CORES -> fastCoreCount()
        else -> 0
    }

    private val fastCores: Int by lazy { detectFastCores() }

    private fun fastCoreCount(): Int = fastCores

    /**
     * Counts the cores whose top frequency is close to the fastest one's (a phone has fast and slow cores).
     * If the frequencies cannot be read, half of the cores (at least 2, at most 4) is used.
     */
    private fun detectFastCores(): Int {
        val total = Runtime.getRuntime().availableProcessors()
        val fallback = (total / 2).coerceIn(2, 4)
        val count = try {
            val frequencies = (0 until total).mapNotNull { index ->
                File("/sys/devices/system/cpu/cpu$index/cpufreq/cpuinfo_max_freq")
                    .takeIf { it.canRead() }
                    ?.readText()?.trim()?.toLongOrNull()
            }
            if (frequencies.size < total) {
                fallback
            } else {
                val top = frequencies.max()
                frequencies.count { it >= top * FAST_CORE_FREQUENCY_RATIO }.coerceIn(2, 8)
            }
        } catch (e: Throwable) {
            fallback
        }
        logcat(LogPriority.DEBUG) { "[Perf] ORT automatic threads: $count fast cores of $total" }
        return count
    }

    private fun logCreated(label: String, model: String, threads: Int, startMs: Long) {
        logcat(LogPriority.DEBUG) {
            "[Perf] ORT session created: provider=$label, model=$model, threads=$threads, " +
                "took ${SystemClock.elapsedRealtime() - startMs}ms"
        }
    }
}
