package eu.kanade.tachiyomi.ui.reader.colorize

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.os.SystemClock
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.util.EnumSet

/**
 * Where an ONNX model runs. Every choice ends on the plain CPU if what it asks for is not available.
 *
 * - [CPU]: ONNX Runtime's default CPU kernels.
 * - [XNNPACK]: the same CPU, but the convolution layers run in XNNPACK, a library tuned for phone processors.
 *   Often faster than [CPU] on models made of convolutions (the colorizer and the upscalers) when they are
 *   float32; the layers it cannot run stay on the default kernels.
 * - [NNAPI]: lets Android hand the work to the phone's NPU, GPU or DSP when the maker provided a driver for it
 *   (the driver chooses which one; ONNX Runtime cannot name it). Operations it cannot run still run on the CPU.
 *   NNAPI is deprecated since Android 15 and on many recent phones it is not faster than [CPU].
 * - [AUTO]: tries [NNAPI], then [XNNPACK], then [CPU], and keeps the first that can be started.
 */
enum class Acceleration {
    CPU,
    XNNPACK,
    NNAPI,
    AUTO,
    ;

    companion object {
        /** An unknown or removed name becomes [CPU]. */
        fun fromName(name: String?): Acceleration =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CPU
    }
}

internal object OrtSessions {

    /** A core counts as fast when its top frequency is at least this part of the fastest core's. */
    private const val FAST_CORE_FREQUENCY_RATIO = 0.75

    /**
     * Part of the key of a model engine: when a setting that changes how sessions are made changes,
     * the engine is made again instead of being reused.
     */
    fun optionsSignature(): String =
        "fc${flag(AiConfig.aiFastCoresOnly)}_sp${flag(AiConfig.aiThreadSpinning)}" +
            "_fp${flag(AiConfig.aiNnapiFp16)}_ao${flag(AiConfig.aiNnapiAcceleratorsOnly)}"

    private fun flag(value: Boolean) = if (value) 1 else 0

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

        // The first that starts wins; the plain CPU session below is the last resort.
        for (step in chainOf(acceleration)) {
            if (step == Acceleration.CPU) break
            try {
                val session = create(optionsFor(step, resolved))
                logCreated(step.name, model, resolved, startMs)
                return session
            } catch (e: Throwable) {
                logcat(LogPriority.WARN, e) { "[Perf] $step is not available for $model, trying the next one" }
            }
        }

        val session = create(options(resolved))
        val label = if (acceleration == Acceleration.CPU) "CPU" else "CPU (fallback from $acceleration)"
        logCreated(label, model, resolved, startMs)
        return session
    }

    private fun chainOf(acceleration: Acceleration): List<Acceleration> = when (acceleration) {
        Acceleration.CPU -> listOf(Acceleration.CPU)
        Acceleration.XNNPACK -> listOf(Acceleration.XNNPACK, Acceleration.CPU)
        Acceleration.NNAPI -> listOf(Acceleration.NNAPI, Acceleration.CPU)
        Acceleration.AUTO -> listOf(Acceleration.NNAPI, Acceleration.XNNPACK, Acceleration.CPU)
    }

    private fun optionsFor(step: Acceleration, threads: Int): OrtSession.SessionOptions = when (step) {
        Acceleration.NNAPI -> options(threads).apply { addNnapi(nnapiFlags()) }
        Acceleration.XNNPACK -> xnnpackOptions(threads)
        else -> options(threads)
    }

    /**
     * USE_FP16: the accelerator may compute in half precision (faster, the colors can change a little).
     * CPU_DISABLED: NNAPI does not use its own processor emulation; only real accelerators.
     */
    private fun nnapiFlags(): EnumSet<NNAPIFlags> {
        val flags = EnumSet.noneOf(NNAPIFlags::class.java)
        if (AiConfig.aiNnapiFp16) flags.add(NNAPIFlags.USE_FP16)
        if (AiConfig.aiNnapiAcceleratorsOnly) flags.add(NNAPIFlags.CPU_DISABLED)
        return flags
    }

    /** The options of a plain CPU session. */
    fun cpuOptions(threads: Int): OrtSession.SessionOptions = options(resolveThreads(threads))

    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        if (threads > 0) setIntraOpNumThreads(threads)
        // Threads that sleep between two steps: a little slower, but the processor heats up less.
        if (!AiConfig.aiThreadSpinning) {
            runCatching { addConfigEntry("session.intra_op.allow_spinning", "0") }
        }
    }

    /**
     * XNNPACK has its own thread pool, so the one of ONNX Runtime is reduced to a single thread: two pools of
     * full size would compete for the same cores. The call goes through reflection because not every version of
     * the ONNX Runtime library has it; when it is missing this throws and the caller tries the next choice.
     */
    private fun xnnpackOptions(threads: Int): OrtSession.SessionOptions {
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(1)
        if (!AiConfig.aiThreadSpinning) {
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
        AiConfig.aiFastCoresOnly -> fastCoreCount()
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
