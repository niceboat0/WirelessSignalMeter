package com.craxiom.networksurvey.ui.speedtest

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class SpeedTransportTest {
    @Test(timeout = 15_000)
    fun timedUploadDeletesSegmentsAndExcludesCleanupFromDuration() = runBlocking {
        val files = ConcurrentHashMap.newKeySet<String>()
        val uploads = AtomicInteger()
        val deletes = AtomicInteger()
        val executor = Executors.newCachedThreadPool()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = executor
        http.createContext("/") { exchange ->
            try {
                when (exchange.requestMethod) {
                    "PUT" -> {
                        exchange.requestBody.use { input ->
                            val buffer = ByteArray(8192)
                            while (input.read(buffer) >= 0) Thread.sleep(2)
                        }
                        files.add(exchange.requestURI.path)
                        uploads.incrementAndGet()
                        exchange.sendResponseHeaders(201, -1)
                    }
                    "DELETE" -> {
                        Thread.sleep(50)
                        files.remove(exchange.requestURI.path)
                        deletes.incrementAndGet()
                        exchange.sendResponseHeaders(204, -1)
                    }
                    else -> exchange.sendResponseHeaders(405, -1)
                }
            } finally {
                exchange.close()
            }
        }
        http.start()
        try {
            val config = SpeedServer(SpeedProtocol.WebDAV, "http://127.0.0.1:${http.address.port}", timeoutSeconds = 10)
            val result = SpeedTransport(config).use { it.uploadFor(2, 1, 128 * 1024, 1) {} }
            assertTrue(result.bytes > 0)
            assertTrue(result.totalBytes > result.bytes)
            assertEquals(1.0, result.seconds, 0.001)
            assertTrue(uploads.get() > 1)
            assertEquals(uploads.get(), deletes.get())
            assertTrue(files.isEmpty())
        } finally {
            http.stop(0)
            executor.shutdownNow()
        }
    }

    @Test(timeout = 15_000)
    fun httpAndWebDavDownloadsSendCacheBypassHeaders() = runBlocking {
        val requests = ConcurrentHashMap.newKeySet<String>()
        val executor = Executors.newCachedThreadPool()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = executor
        http.createContext("/file") { exchange ->
            try {
                exchange.responseHeaders.add("Cache-Control", "public, max-age=3600")
                exchange.responseHeaders.add("Content-Length", "4096")
                requests.add("${exchange.requestURI.rawQuery.orEmpty()}|${exchange.requestHeaders.getFirst("Cache-Control")}|${exchange.requestHeaders.getFirst("Pragma")}|${exchange.requestHeaders.getFirst("Accept-Encoding")}")
                exchange.sendResponseHeaders(200, 4096)
                exchange.responseBody.use { out -> out.write(ByteArray(4096)) }
            } finally { exchange.close() }
        }
        http.start()
        try {
            for (protocol in listOf(SpeedProtocol.HTTP, SpeedProtocol.WebDAV)) {
                val config = SpeedServer(protocol, "http://127.0.0.1:${http.address.port}/file")
                SpeedTransport(config).use { transport -> transport.download(3, 1) {} }
            }
        } finally {
            http.stop(0)
            executor.shutdownNow()
        }
        assertTrue(requests.isNotEmpty())
        assertTrue(requests.all { it.startsWith("wsm_speed_run=") &&
            it.contains("|no-cache, no-store, max-age=0|no-cache|identity") })
    }

    @Test(timeout = 15_000)
    fun timedDownloadExcludesInitialTrafficFromStatistics() = runBlocking {
        val executor = Executors.newCachedThreadPool()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = executor
        http.createContext("/") { exchange ->
            try {
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { output ->
                    val block = ByteArray(8192)
                    repeat(1000) {
                        output.write(block)
                        output.flush()
                        Thread.sleep(10)
                    }
                }
            } catch (_: Exception) {
                // The client closes its transfer at the measurement deadline.
            } finally { exchange.close() }
        }
        http.start()
        try {
            val config = SpeedServer(SpeedProtocol.HTTP, "http://127.0.0.1:${http.address.port}/file")
            val result = SpeedTransport(config).use { it.download(3, 1, 2) {} }
            assertEquals(2.0, result.seconds, 0.001)
            assertTrue(result.bytes > 0)
            assertTrue(result.totalBytes > result.bytes)
            assertEquals(speedRate(result.bytes, 2.0), result.average)
        } finally {
            http.stop(0)
            executor.shutdownNow()
        }
    }

    @Test(timeout = 10_000)
    fun cancellingTimedUploadClosesWithoutWaitingForServerTimeout() = runBlocking {
        val receiving = CompletableDeferred<Unit>()
        val executor = Executors.newCachedThreadPool()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = executor
        http.createContext("/") { exchange ->
            try {
                receiving.complete(Unit)
                Thread.sleep(5_000)
                exchange.sendResponseHeaders(201, -1)
            } catch (_: Exception) {
                // Cancellation can close the socket before the simulated server replies.
            } finally {
                exchange.close()
            }
        }
        http.start()
        try {
            val config = SpeedServer(SpeedProtocol.WebDAV, "http://127.0.0.1:${http.address.port}", timeoutSeconds = 10)
            val operation = launch {
                SpeedTransport(config).use { it.uploadFor(300, 500_000_000, 1) {} }
            }
            withTimeout(3_000) { receiving.await() }
            delay(50)
            withTimeout(2_000) { operation.cancelAndJoin() }
        } finally {
            http.stop(0)
            executor.shutdownNow()
        }
    }
}
