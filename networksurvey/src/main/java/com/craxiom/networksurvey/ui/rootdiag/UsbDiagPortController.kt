package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Output of one `su -c` script. A null [exitCode] means the script timed out. */
internal data class RootScriptOutput(val exitCode: Int?, val text: String)

/** Runs a root script; returns null when `su` itself could not be started. */
internal fun interface RootScriptExecutor {
    suspend fun run(script: String, timeoutMs: Long): RootScriptOutput?
}

/** `su -c` with a bounded, non-blocking read, in the same style as the device-info reader. */
internal class ProcessRootScriptExecutor(
    private val startProcess: (String) -> Process = { script ->
        ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
    },
) : RootScriptExecutor {
    override suspend fun run(script: String, timeoutMs: Long): RootScriptOutput? = withContext(Dispatchers.IO) {
        val process = try {
            startProcess(script)
        } catch (_: IOException) {
            return@withContext null
        } catch (_: SecurityException) {
            return@withContext null
        }
        try {
            runCatching { process.outputStream.close() }
            val started = System.nanoTime() / 1_000_000
            val input = process.inputStream
            val output = ByteArrayOutputStream()
            val chunk = ByteArray(1_024)
            while (true) {
                currentCoroutineContext().ensureActive()
                if (System.nanoTime() / 1_000_000 - started >= timeoutMs) {
                    return@withContext RootScriptOutput(null, output.toString(Charsets.UTF_8.name()))
                }
                val available = input.available()
                if (available > 0) {
                    val count = input.read(chunk, 0, minOf(chunk.size, available))
                    if (count > 0) {
                        if (output.size() + count <= MAX_OUTPUT_BYTES) output.write(chunk, 0, count)
                        continue
                    }
                }
                if (!process.isAlive) {
                    if (input.available() > 0) continue
                    break
                }
                delay(25)
            }
            RootScriptOutput(process.exitValue(), output.toString(Charsets.UTF_8.name()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            RootScriptOutput(null, "")
        } finally {
            runCatching { process.destroy() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    private companion object {
        const val MAX_OUTPUT_BYTES = 16_384
    }
}

internal sealed interface UsbDiagSwitch {
    /** `su` is missing or the shell did not run as uid 0. */
    data object NoRoot : UsbDiagSwitch
    /** The gadget now reports the wanted functions. */
    data class Applied(val config: String, val probe: UsbDiagProbe) : UsbDiagSwitch
    /** The device kept its previous functions (or the script timed out). */
    data class NotApplied(val probe: UsbDiagProbe?) : UsbDiagSwitch
    /**
     * Diag was bound, then `sys.usb.config` was changed by something outside
     * the app (#124). The app leaves the system's value in place.
     */
    data class Reverted(val rewrittenTo: String, val probe: UsbDiagProbe) : UsbDiagSwitch
}

/**
 * Opens and closes the Qualcomm USB DIAG port. It only changes USB properties;
 * pausing the app's own DIAG collector is the caller's job (see
 * `RootDiagViewModel.enableUsbDiagPort`).
 */
internal class UsbDiagPortController(
    private val executor: RootScriptExecutor = ProcessRootScriptExecutor(),
    private val xiaomi14: Boolean = false,
) {
    /** Trace of the last enable/disable script, for the diagnostic journal. */
    @Volatile
    var lastTrace: UsbDiagTrace? = null
        private set

    /** Null when `su` could not be started at all. */
    suspend fun probe(): UsbDiagProbe? =
        executor.run(UsbDiagPort.probeScript(), UsbDiagPort.PROBE_TIMEOUT_MS)?.let { UsbDiagPort.parse(it.text) }

    /**
     * Opens the port in a single root session (one Magisk notice): every
     * candidate composition, the watch that makes sure diag stays bound, the
     * restore and the configfs fallback run in [UsbDiagPort.enableScript].
     * Only a script that timed out costs a second session, to put the
     * previous configuration back.
     */
    suspend fun enable(restoreConfig: String, restorePersistConfig: String? = null): UsbDiagSwitch {
        lastTrace = null
        val restore = UsbDiagPort.restoreTarget(restoreConfig, restorePersistConfig)
        val candidates = if (xiaomi14) UsbDiagPort.xiaomiCandidates else UsbDiagPort.enableCandidates
        val script = UsbDiagPort.enableScript(
            candidates, restore,
            // Xiaomi 14: leave persistent USB settings alone (#124).
            persist = !xiaomi14,
            persistRestore = restorePersistConfig?.takeIf { UsbDiagPort.isSafeConfig(it) } ?: restore,
        )
        val output = executor.run(script, UsbDiagPort.enableTimeoutMs(candidates.size)) ?: return UsbDiagSwitch.NoRoot
        lastTrace = UsbDiagPort.trace(output.text, output.exitCode)
        val probe = UsbDiagPort.parse(output.text)
        if (deniedRoot(output, probe)) return UsbDiagSwitch.NoRoot
        return when (output.exitCode) {
            UsbDiagPort.EXIT_APPLIED, UsbDiagPort.EXIT_APPLIED_CONFIGFS ->
                if (UsbDiagPort.enableApplied(probe)) {
                    val applied = lastTrace?.events?.lastOrNull { it.startsWith("applied=") }?.substringAfter('=')
                    UsbDiagSwitch.Applied(applied ?: if (probe.gadgetDiagBound) probe.gadgetFunctions else probe.state, probe)
                } else UsbDiagSwitch.NotApplied(probe)
            UsbDiagPort.EXIT_REVERTED -> UsbDiagSwitch.Reverted(lastTrace?.rewrittenTo.orEmpty(), probe)
            null -> {
                val restored = executor.run(UsbDiagPort.disableScript(restore), UsbDiagPort.SWITCH_TIMEOUT_MS)
                UsbDiagSwitch.NotApplied(restored?.let { UsbDiagPort.parse(it.text) })
            }
            else -> UsbDiagSwitch.NotApplied(probe)
        }
    }

    suspend fun disable(restoreConfig: String, restorePersistConfig: String? = null): UsbDiagSwitch {
        lastTrace = null
        val target = UsbDiagPort.restoreTarget(restoreConfig, null)
        val persist = if (xiaomi14) null else restorePersistConfig?.takeIf { UsbDiagPort.isSafeConfig(it) } ?: target
        val output = executor.run(UsbDiagPort.disableScript(target, persist), UsbDiagPort.SWITCH_TIMEOUT_MS)
            ?: return UsbDiagSwitch.NoRoot
        lastTrace = UsbDiagPort.trace(output.text, output.exitCode)
        val probe = UsbDiagPort.parse(output.text)
        if (deniedRoot(output, probe)) return UsbDiagSwitch.NoRoot
        return if (UsbDiagPort.disableApplied(probe)) UsbDiagSwitch.Applied(target, probe)
        else UsbDiagSwitch.NotApplied(probe)
    }

    /** A shell that ran as another uid, or a `su` that exited without printing one (denied). */
    private fun deniedRoot(output: RootScriptOutput, probe: UsbDiagProbe): Boolean =
        (probe.uid != null && probe.uid != 0) || (probe.uid == null && output.exitCode != null)
}

internal enum class UsbDiagOutcome { Enabled, Disabled, NoRoot, NotQualcomm, CollectorBusy, NotApplied, RevertedBySystem, DisableFailed, Failed }

internal data class UsbDiagUiState(
    val busy: Boolean = false,
    /** A root probe finished (successfully or not) since the screen asked. */
    val checked: Boolean = false,
    val probe: UsbDiagProbe? = null,
    /** The app holds its own DIAG collector stopped for the USB port. */
    val held: Boolean = false,
    val outcome: UsbDiagOutcome? = null,
)

internal data class DiagRouterRestartUiState(
    val busy: Boolean = false,
    val outcome: DiagRouterRestart.Outcome? = null,
)
