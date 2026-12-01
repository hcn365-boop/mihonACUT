package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.SystemClock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Where an ONNX model runs.
 *
 * - [CPU]: ONNX Runtime's default CPU kernels.
 * - [NNAPI]: lets Android hand the work to the phone's GPU, NPU or DSP when the maker provided a driver for it;
 *   operations it cannot run still fall back to the CPU. NNAPI is deprecated since Android 15 and on many recent
 *   phones it is not faster than [CPU].
 */
enum class Acceleration {
    CPU,
    NNAPI,
    ;

    companion object {
        /** An unknown or removed name (for example an old saved "XNNPACK") becomes [CPU]. */
        fun fromName(name: String?): Acceleration =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CPU
    }
}

internal object OrtSessions {

    /**
     * @param threads CPU threads for the parts that run on the CPU; 0 lets ONNX Runtime decide
     * @return a session using [acceleration], or a plain CPU session if the accelerator is not available
     */
    fun create(env: OrtEnvironment, path: String, acceleration: Acceleration, threads: Int): OrtSession {
        val startMs = SystemClock.elapsedRealtime()
        val model = path.substringAfterLast('/')

        if (acceleration == Acceleration.NNAPI) {
            try {
                val session = env.createSession(path, options(threads).apply { addNnapi() })
                logCreated("NNAPI", model, threads, startMs)
                return session
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e)
            }
        }

        val session = env.createSession(path, options(threads))
        val label = if (acceleration == Acceleration.CPU) "CPU" else "CPU (fallback from $acceleration)"
        logCreated(label, model, threads, startMs)
        return session
    }

    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        if (threads > 0) setIntraOpNumThreads(threads)
    }

    private fun logCreated(label: String, model: String, threads: Int, startMs: Long) {
        logcat(LogPriority.DEBUG) {
            "[Perf] ORT session created: provider=$label, model=$model, threads=$threads, " +
                "took ${SystemClock.elapsedRealtime() - startMs}ms"
        }
    }
}
