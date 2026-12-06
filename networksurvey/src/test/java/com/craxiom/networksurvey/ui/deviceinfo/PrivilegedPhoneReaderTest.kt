package com.craxiom.networksurvey.ui.deviceinfo

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

class PrivilegedPhoneReaderTest {
    @Test fun readsRootOutputAndClosesAllResources() = runBlocking {
        val process = TestProcess("uid=0\nsim.1.imei=12345\n")
        val (result, output) = PrivilegedPhoneReader({ process }).read("test")
        assertEquals(RootRead.Ok, result)
        assertEquals("12345", output?.slots?.get(1)?.get("imei"))
        assertTrue(process.destroyed && process.input.closed && process.error.closed && process.stdinClosed)
    }

    @Test fun nonRootOrMissingUidNeverReturnsIdentifiers() = runBlocking {
        for (uid in listOf("uid=2000\n", "")) {
            val (result, output) = PrivilegedPhoneReader({ TestProcess(uid + "sim.0.imsi=private\n") }).read("test")
            assertTrue(result is RootRead.Failed)
            assertNull(output)
        }
    }

    @Test fun nonZeroExitIsNotRootSuccess() = runBlocking {
        val (result, output) = PrivilegedPhoneReader({ TestProcess("uid=0\n", code = 1) }).read("test")
        assertTrue(result is RootRead.Failed)
        assertNull(output)
    }

    @Test fun timeoutDoesNotWaitForProcessOrPipeEof() = runBlocking {
        val process = TestProcess("", running = true)
        var clock = 0L
        val (result, output) = PrivilegedPhoneReader({ process }, { clock.also { clock += 25 } }).read("test", 50)
        assertTrue(result is RootRead.Failed && result.reason.contains("超时"))
        assertNull(output)
        assertTrue(process.forced && process.input.closed && process.stdinClosed)
    }

    @Test fun cancellationTerminatesOwnedProcessAndClosesStreams() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val process = TestProcess("", running = true)
        val job = launch { PrivilegedPhoneReader({ started.complete(Unit); process }).read("test") }
        withTimeout(3_000) { started.await(); job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertTrue(process.forced && process.input.closed && process.error.closed && process.stdinClosed)
    }

    @Test fun inheritedPipeIsNeverReadUntilEof() = runBlocking {
        val process = TestProcess("uid=0\n")
        val (result, _) = PrivilegedPhoneReader({ process }).read("test", 100)
        assertEquals(RootRead.Ok, result)
        assertFalse(process.forced)
    }

    @Test fun outputBudgetAndIoFailuresAreRejectedAndCleanedUp() = runBlocking {
        val large = TestProcess("uid=0\n" + "x".repeat(17_000))
        val (largeResult, output) = PrivilegedPhoneReader({ large }).read("test")
        assertTrue(largeResult is RootRead.Failed)
        assertNull(output)
        assertTrue(large.input.closed && large.destroyed)
        val broken = TestProcess("", broken = true)
        assertTrue(PrivilegedPhoneReader({ broken }).read("test").first is RootRead.Failed)
        assertTrue(broken.destroyed && broken.input.closed)
        assertTrue(PrivilegedPhoneReader({ throw IOException("no su") }).read("test").first is RootRead.Failed)
        assertTrue(PrivilegedPhoneReader({ throw SecurityException("denied") }).read("test").first is RootRead.Failed)
    }
}

private class TestProcess(text: String, private val code: Int = 0, running: Boolean = false, broken: Boolean = false) : Process() {
    val input = TrackedInput(text, broken)
    val error = TrackedInput("")
    var destroyed = false
    var forced = false
    private var running = running
    var stdinClosed = false
    private val stdin = object : ByteArrayOutputStream() {
        override fun close() { stdinClosed = true; super.close() }
    }
    override fun getInputStream(): InputStream = input
    override fun getErrorStream(): InputStream = error
    override fun getOutputStream() = stdin
    override fun isAlive() = running
    override fun exitValue(): Int { check(!running); return code }
    override fun waitFor(): Int = throw AssertionError("Reader must not wait for process exit")
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw AssertionError("Reader must not wait for process exit")
    override fun destroy() { destroyed = true }
    override fun destroyForcibly(): Process { forced = true; running = false; return this }
}

private class TrackedInput(text: String, private val broken: Boolean = false) : ByteArrayInputStream(text.toByteArray()) {
    var closed = false
    override fun available(): Int { if (broken) throw IOException("broken pipe"); return super.available() }
    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        check(super.available() > 0) { "Reader waited for EOF on an inherited pipe" }
        return super.read(bytes, offset, count)
    }
    override fun close() { closed = true; super.close() }
}
