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
    /** Null when `su` could not be started at all. */
    suspend fun probe(): UsbDiagProbe? =
        executor.run(UsbDiagPort.probeScript(), UsbDiagPort.PROBE_TIMEOUT_MS)?.let { UsbDiagPort.parse(it.text) }

    /**
     * Tries the full QXDM combination first, then `diag,adb`. When neither
     * binds diag, the configuration read before opening ([restoreConfig]) is
     * put back so a half-applied gadget does not leave the phone without adb.
     */
    suspend fun enable(restoreConfig: String, restorePersistConfig: String? = null): UsbDiagSwitch {
        if (xiaomi14) {
            val restore = UsbDiagPort.restoreTarget(restoreConfig, restorePersistConfig)
            val output = executor.run(UsbDiagPort.xiaomiSwitch(restore), 55_000L) ?: return UsbDiagSwitch.NoRoot
            val probe = UsbDiagPort.parse(output.text)
            if (deniedRoot(output, probe)) return UsbDiagSwitch.NoRoot
            if (output.exitCode == 0 && UsbDiagPort.enableApplied(probe)) {
                return UsbDiagSwitch.Applied(probe.state, probe)
            }
            if (output.exitCode != 2) {
                val restored = executor.run(UsbDiagPort.switchScript(restore, false), UsbDiagPort.SWITCH_TIMEOUT_MS)
                return UsbDiagSwitch.NotApplied(restored?.let { UsbDiagPort.parse(it.text) })
            }
            return UsbDiagSwitch.NotApplied(probe)
        }
        var last: UsbDiagProbe? = null
        for (candidate in UsbDiagPort.enableCandidates) {
            val output = executor.run(UsbDiagPort.switchScript(candidate, enable = true, persistTarget = candidate), UsbDiagPort.SWITCH_TIMEOUT_MS)
                ?: return UsbDiagSwitch.NoRoot
            val probe = UsbDiagPort.parse(output.text)
            if (deniedRoot(output, probe)) return UsbDiagSwitch.NoRoot
            last = probe
            if (UsbDiagPort.enableApplied(probe)) return UsbDiagSwitch.Applied(candidate, probe)
        }
        val restore = UsbDiagPort.restoreTarget(restoreConfig, last?.persistConfig)
        executor.run(UsbDiagPort.switchScript(restore, enable = false, persistTarget = restorePersistConfig ?: restore), UsbDiagPort.SWITCH_TIMEOUT_MS)
        return UsbDiagSwitch.NotApplied(last)
    }

    suspend fun disable(restoreConfig: String, restorePersistConfig: String? = null): UsbDiagSwitch {
        val target = UsbDiagPort.restoreTarget(restoreConfig, null)
        val output = executor.run(UsbDiagPort.switchScript(target, enable = false, persistTarget = if (xiaomi14) null else restorePersistConfig ?: target), UsbDiagPort.SWITCH_TIMEOUT_MS)
            ?: return UsbDiagSwitch.NoRoot
        val probe = UsbDiagPort.parse(output.text)
        if (deniedRoot(output, probe)) return UsbDiagSwitch.NoRoot
        return if (UsbDiagPort.disableApplied(probe)) UsbDiagSwitch.Applied(target, probe)
        else UsbDiagSwitch.NotApplied(probe)
    }

    /** A shell that ran as another uid, or a `su` that exited without printing one (denied). */
    private fun deniedRoot(output: RootScriptOutput, probe: UsbDiagProbe): Boolean =
        (probe.uid != null && probe.uid != 0) || (probe.uid == null && output.exitCode != null)
}

internal enum class UsbDiagOutcome { Enabled, Disabled, NoRoot, NotQualcomm, CollectorBusy, NotApplied, DisableFailed, Failed }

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
