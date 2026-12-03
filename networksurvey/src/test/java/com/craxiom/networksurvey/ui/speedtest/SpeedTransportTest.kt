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
            val result = SpeedTransport(config).use { it.uploadFor(1, 128 * 1024, 1) {} }
            assertTrue(result.bytes > 0)
            assertEquals(1.0, result.seconds, 0.001)
            assertTrue(uploads.get() > 1)
            assertEquals(uploads.get(), deletes.get())
            assertTrue(files.isEmpty())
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
