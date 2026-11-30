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
 * - [XNNPACK]: optimized ARM CPU kernels (Conv, ConvTranspose, pooling, bilinear Resize, Gemm, MatMul).
 *   Operations it does not support run on the default CPU kernels.
 */
enum class Acceleration {
    CPU,
    NNAPI,
    XNNPACK,
    ;

    companion object {
        fun fromName(name: String?): Acceleration =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CPU
    }
}

internal object OrtSessions {

    /** XNNPACK threads when the user left the thread setting at 0 (automatic). */
    private const val DEFAULT_XNNPACK_THREADS = 4

    /**
     * @param threads CPU threads; 0 lets ONNX Runtime decide (for [Acceleration.XNNPACK] it means
     * [DEFAULT_XNNPACK_THREADS])
     * @return a session using [acceleration], or a plain CPU session if the accelerator is not available
     */
    fun create(env: OrtEnvironment, path: String, acceleration: Acceleration, threads: Int): OrtSession {
        val startMs = SystemClock.elapsedRealtime()
        val model = path.substringAfterLast('/')

        when (acceleration) {
            Acceleration.NNAPI -> {
                try {
                    val session = env.createSession(path, cpuOptions(threads).apply { addNnapi() })
                    logCreated("NNAPI", model, threads, startMs)
                    return session
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e)
                }
            }
            Acceleration.XNNPACK -> {
                try {
                    val xnnpackThreads = if (threads > 0) threads else DEFAULT_XNNPACK_THREADS
                    val options = OrtSession.SessionOptions().apply {
                        // Setup recommended by the ONNX Runtime docs for XNNPACK: it has its own thread pool, so
                        // the session pool is kept at one thread without spinning to avoid the two fighting.
                        setIntraOpNumThreads(1)
                        addConfigEntry("session.intra_op.allow_spinning", "0")
                        addXnnpack(mapOf("intra_op_num_threads" to xnnpackThreads.toString()))
                    }
                    val session = env.createSession(path, options)
                    logCreated("XNNPACK", model, xnnpackThreads, startMs)
                    return session
                } catch (e: Throwable) {
                    logcat(LogPriority.WARN, e)
                }
            }
            Acceleration.CPU -> Unit
        }

        val session = env.createSession(path, cpuOptions(threads))
        val label = if (acceleration == Acceleration.CPU) "CPU" else "CPU (fallback from $acceleration)"
        logCreated(label, model, threads, startMs)
        return session
    }

    private fun cpuOptions(threads: Int) = OrtSession.SessionOptions().apply {
        if (threads > 0) setIntraOpNumThreads(threads)
    }

    private fun logCreated(label: String, model: String, threads: Int, startMs: Long) {
        logcat(LogPriority.DEBUG) {
            "[Perf] ORT session created: provider=$label, model=$model, threads=$threads, " +
                "took ${SystemClock.elapsedRealtime() - startMs}ms"
        }
    }
}
