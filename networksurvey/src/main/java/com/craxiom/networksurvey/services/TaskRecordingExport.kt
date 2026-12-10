package com.craxiom.networksurvey.services

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** Original capture bytes, not a task ZIP or a renamed archive. */
internal object TaskRecordingExport {
    suspend fun export(context: Context, taskId: String, path: String, destination: Uri) = withContext(Dispatchers.IO) {
        val file = TaskDatasetStore.recordingFile(context, taskId, path)
        val output = context.contentResolver.openOutputStream(destination, "wt") ?: throw IOException("无法创建录制文件")
        output.use { copy(file, it) }
    }

    suspend fun copy(file: File, output: OutputStream) {
        val expected = file.length()
        check(expected > 0) { "录制文件没有数据" }
        var copied = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > expected - copied) throw IOException("录制文件仍在变化，请停止录制后重试")
                output.write(buffer, 0, count)
                copied += count
            }
        }
        if (copied != expected) throw IOException("录制文件不完整，请重试")
    }
}
