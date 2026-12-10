package com.craxiom.networksurvey.ui.rootdiag

import kotlinx.coroutines.delay

/**
 * Checks free space while a QMDL/DLF recording runs. Recordings are no longer
 * split into volumes, so the 8 MB check made when the file opens is the only
 * other guard; without this one a long recording fills the partition and ends
 * with ENOSPC and a truncated file.
 */
internal class RecordingSpaceMonitor(
    private val freeBytes: suspend () -> Long?,
    private val onLowSpace: suspend (freeBytes: Long) -> Unit,
    private val intervalMs: Long = INTERVAL_MS,
    private val thresholdBytes: Long = THRESHOLD_BYTES,
) {
    /** Runs until cancelled or until low space is reported once. An unreadable value is skipped. */
    suspend fun run() {
        while (true) {
            val free = freeBytes()
            if (isLow(free, thresholdBytes)) {
                onLowSpace(free!!)
                return
            }
            delay(intervalMs)
        }
    }

    companion object {
        const val INTERVAL_MS = 10_000L
        const val THRESHOLD_BYTES = 500L * 1024 * 1024

        fun isLow(freeBytes: Long?, thresholdBytes: Long = THRESHOLD_BYTES): Boolean =
            freeBytes != null && freeBytes >= 0 && freeBytes < thresholdBytes
    }
}
