package com.craxiom.networksurvey.ui.deviceinfo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Single owner for a process pipe: only read available bytes, never wait for EOF. */
internal class PrivilegedPhoneReader(
    private val startProcess: (String) -> Process = { command ->
        ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
    },
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    suspend fun read(command: String, timeoutMs: Long = 10_000): Pair<RootRead, PrivilegedOutput?> =
        withContext(Dispatchers.IO) {
            require(timeoutMs > 0)
            currentCoroutineContext().ensureActive()
            val process = try {
                startProcess(command)
            } catch (_: IOException) {
                return@withContext RootRead.Failed("没有 root") to null
            } catch (_: SecurityException) {
                return@withContext RootRead.Failed("root 被拒绝") to null
            }
            try {
                val started = elapsedMs()
                val input = process.inputStream
                val output = ByteArrayOutputStream()
                val chunk = ByteArray(1_024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (elapsedMs() - started >= timeoutMs) {
                        return@withContext RootRead.Failed("root 读取超时") to null
                    }
                    val available = input.available()
                    if (available > 0) {
                        val count = input.read(chunk, 0, minOf(chunk.size, available))
                        if (count > 0) {
                            if (output.size() + count > 16_384) {
                                return@withContext RootRead.Failed("root 输出超出限制") to null
                            }
                            output.write(chunk, 0, count)
                            continue
                        }
                    }
                    if (!process.isAlive) {
                        // The child can flush between available() and isAlive().
                        if (input.available() > 0) continue
                        break
                    }
                    delay(25)
                }
                val exit = process.exitValue()
                if (exit != 0) return@withContext RootRead.Failed("root 读取失败（退出码 $exit）") to null
                val decoded = PrivilegedOutputParser.parse(output.toString(Charsets.UTF_8.name()))
                if (decoded.uid != 0) return@withContext RootRead.Failed("未获得 root 权限") to null
                RootRead.Ok to decoded
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                RootRead.Failed("root 输出读取失败") to null
            } finally {
                runCatching { process.destroy() }
                runCatching { if (process.isAlive) process.destroyForcibly() }
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
            }
        }
}
