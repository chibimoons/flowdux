package io.flowdux.remote.ktor

import io.flowdux.remote.ConnectionState
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KtorWebSocketClientConnectionTest {

    @Test
    fun `connect transitions state to CONNECTED`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }
            assertEquals(ConnectionState.CONNECTED, connection.connectionState.value)

            connection.disconnect()
            connectJob.join()
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `disconnect causes connect to return`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            connection.disconnect()

            // Key assertion: connect() MUST return after disconnect()
            withTimeout(5_000) {
                connectJob.join()
            }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `messages are exchanged before disconnect`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            send(Frame.Text("echo:${frame.readText()}"))
                        }
                    }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            connection.send("hello")
            val received = withTimeout(5_000) {
                connection.incoming.first()
            }
            assertEquals("echo:hello", received)

            connection.disconnect()
            connectJob.join()
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `disconnect closes server-side session`() = runBlocking {
        val serverSessionEnded = AtomicBoolean(false)

        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    try {
                        for (frame in incoming) { /* keep alive */ }
                    } finally {
                        serverSessionEnded.set(true)
                    }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }

            // Allow server to process the close frame
            delay(500)

            assertTrue(serverSessionEnded.get(), "Server session should end after client disconnect")
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `concurrent connect calls create only one connection`() = runBlocking {
        val connectionCount = AtomicInteger(0)
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    connectionCount.incrementAndGet()
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            // Launch 10 coroutines that all call connect() concurrently
            val jobs = (1..10).map {
                launch(Dispatchers.Default) { connection.connect() }
            }

            // Wait for connection to be established
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }
            // Allow time for any extra connections to be established
            delay(1_000)

            assertEquals(1, connectionCount.get(), "Only one WebSocket connection should be created")

            connection.disconnect()
            jobs.forEach { it.join() }
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `connect to unreachable server returns to DISCONNECTED`() = runBlocking {
        // Use localhost with a closed port for fast, deterministic failure
        val connection = KtorWebSocketClientConnection("ws://127.0.0.1:1/test")
        assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)

        // connect() should throw or return, but state must return to DISCONNECTED
        try {
            withTimeout(3_000) { connection.connect() }
        } catch (_: Exception) {
            // Expected: connection failure
        } finally {
            connection.disconnect()
        }

        assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
    }

    @Test
    fun `reconnect after disconnect succeeds`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port

            // First connection
            val connection1 = KtorWebSocketClientConnection("ws://localhost:$port/test")
            val job1 = launch(Dispatchers.Default) { connection1.connect() }
            withTimeout(5_000) {
                connection1.connectionState.first { it == ConnectionState.CONNECTED }
            }
            connection1.disconnect()
            withTimeout(5_000) { job1.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection1.connectionState.value)

            // Second connection (new instance, same server)
            val connection2 = KtorWebSocketClientConnection("ws://localhost:$port/test")
            val job2 = launch(Dispatchers.Default) { connection2.connect() }
            withTimeout(5_000) {
                connection2.connectionState.first { it == ConnectionState.CONNECTED }
            }
            assertEquals(ConnectionState.CONNECTED, connection2.connectionState.value)

            connection2.disconnect()
            withTimeout(5_000) { job2.join() }
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `server initiated close allows client to detect and disconnect`() = runBlocking {
        val serverClosed = AtomicBoolean(false)

        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    delay(200)
                    close(CloseReason(CloseReason.Codes.NORMAL, "Server closing"))
                    serverClosed.set(true)
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // Wait for server to close by polling the flag
            withTimeout(5_000) {
                while (!serverClosed.get()) {
                    delay(10)
                }
            }

            // Client calls disconnect to clean up
            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `server initiated close terminates connect without explicit disconnect`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    delay(200)
                    close(CloseReason(CloseReason.Codes.NORMAL, "Server closing"))
                }
            }
        }.start(wait = false)

        var connection: KtorWebSocketClientConnection? = null
        try {
            val port = server.engine.resolvedConnectors().first().port
            connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // connect() should return on its own after the server closes
            withTimeout(5_000) { connectJob.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            connection?.disconnect()
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `disconnect during active message reception completes cleanly`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    // Stream messages continuously to keep the receive loop busy
                    var i = 0
                    while (true) {
                        send(Frame.Text("msg-${i++}"))
                        delay(10)
                    }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // Wait for some messages to flow through
            withTimeout(5_000) { connection.incoming.first() }

            // Disconnect while the receive loop is actively processing frames.
            // This exercises the ClosedSendChannelException race condition path.
            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `incoming burst beyond buffer size delivers all messages without loss`() = runBlocking {
        val messageCount = 100
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    // Send messages as fast as possible to overflow the buffer (64)
                    for (i in 0 until messageCount) {
                        send(Frame.Text("msg-$i"))
                    }
                    // Keep connection alive until client disconnects
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // Collect all messages at once. The server sends 100 messages which exceeds
            // the buffer capacity (64). SUSPEND overflow policy ensures no messages are
            // dropped — the server's send() suspends until buffer space is available.
            val received = withTimeout(10_000) {
                connection.incoming.take(messageCount).toList()
            }

            assertEquals(messageCount, received.size)
            for (i in 0 until messageCount) {
                assertEquals("msg-$i", received[i], "Message $i out of order or missing")
            }

            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `outgoing messages beyond buffer size are all delivered to slow server`() = runBlocking {
        val messageCount = 100
        val serverReceivedMessages = java.util.concurrent.CopyOnWriteArrayList<String>()

        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) {
                        if (frame is Frame.Text) {
                            serverReceivedMessages.add(frame.readText())
                            // Slow server: delays reading to encourage the outgoing buffer to fill up.
                            delay(10)
                        }
                    }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port
            val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // Send more messages than the buffer can hold (64).
            // With the slow server, the outgoing buffer is likely to fill up, causing
            // send() to suspend until messages are drained. No messages should be dropped.
            withTimeout(30_000) {
                for (i in 0 until messageCount) {
                    connection.send("msg-$i")
                }
            }

            // Wait for server to finish processing all messages
            withTimeout(10_000) {
                while (serverReceivedMessages.size < messageCount) {
                    delay(50)
                }
            }

            assertEquals(messageCount, serverReceivedMessages.size)
            for (i in 0 until messageCount) {
                assertEquals("msg-$i", serverReceivedMessages[i], "Message $i out of order or missing")
            }

            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `connect after disconnect throws IllegalStateException`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        var connection: KtorWebSocketClientConnection? = null
        try {
            val port = server.engine.resolvedConnectors().first().port
            connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            connection.disconnect()
            withTimeout(5_000) { connectJob.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)

            // Attempting to connect the same instance again must fail
            val exception = assertFailsWith<IllegalStateException> {
                connection.connect()
            }
            assertTrue(
                exception.message!!.contains("Cannot reconnect"),
                "Expected message about reconnection, got: ${exception.message}",
            )
        } finally {
            connection?.disconnect()
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `concurrent send and disconnect completes without hanging`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) {
                        // Consume incoming frames to drain client's outgoing buffer
                    }
                }
            }
        }.start(wait = false)

        try {
            val port = server.engine.resolvedConnectors().first().port

            // Repeat to increase chance of hitting race window
            repeat(5) {
                val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")
                val sendsStarted = AtomicInteger(0)
                try {
                    val connectJob = launch(Dispatchers.Default) { connection.connect() }
                    withTimeout(5_000) {
                        connection.connectionState.first { it == ConnectionState.CONNECTED }
                    }

                    // Launch sends from multiple coroutines
                    val sendJobs = (1..5).map { threadId ->
                        launch(Dispatchers.Default) {
                            for (i in 0 until 20) {
                                try {
                                    connection.send("t$threadId-msg$i")
                                    sendsStarted.incrementAndGet()
                                } catch (_: IllegalStateException) {
                                    // Expected: disconnect() may close channels concurrently
                                    break
                                }
                            }
                        }
                    }

                    // Wait until at least one send has completed, then disconnect
                    withTimeout(5_000) {
                        while (sendsStarted.get() == 0) {
                            delay(1)
                        }
                    }
                    connection.disconnect()

                    withTimeout(10_000) {
                        sendJobs.forEach { it.join() }
                        connectJob.join()
                    }
                    assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
                } finally {
                    connection.disconnect()
                }
            }
        } finally {
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `send suspended on a full outgoing buffer fails after disconnect`() = runBlocking {
        val serverMayRead = CompletableDeferred<Unit>()
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    // Do not read until told to, so the client's outgoing buffer fills up
                    // and send() suspends.
                    serverMayRead.await()
                    for (frame in incoming) {
                        // Drain so the client's close handshake can complete
                    }
                }
            }
        }.start(wait = false)

        val port = server.engine.resolvedConnectors().first().port
        val connection = KtorWebSocketClientConnection("ws://localhost:$port/test")
        val jobs = mutableListOf<Job>()
        try {
            val connectJob = launch(Dispatchers.Default) { connection.connect() }.also { jobs += it }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            val payload = "x".repeat(256 * 1024)
            val sent = AtomicInteger(0)
            val sendFailure = CompletableDeferred<Throwable?>()
            jobs +=
                launch(Dispatchers.Default) {
                    val failure =
                        runCatching {
                            while (true) {
                                connection.send(payload)
                                sent.incrementAndGet()
                            }
                        }.exceptionOrNull()
                    sendFailure.complete(failure)
                }

            // Wait until the sender stops making progress: it is suspended on the full buffer.
            withTimeout(30_000) {
                var last = -1
                var stablePolls = 0
                while (stablePolls < 50) {
                    delay(10)
                    val current = sent.get()
                    stablePolls = if (current == last && current > 0) stablePolls + 1 else 0
                    last = current
                }
            }

            jobs += launch(Dispatchers.Default) { connection.disconnect() }

            // The suspended send must fail even though the server is still not reading.
            val failure = withTimeout(10_000) { sendFailure.await() }
            assertTrue(failure is IllegalStateException, "send failed with $failure")

            serverMayRead.complete(Unit)
            withTimeout(10_000) { connectJob.join() }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            serverMayRead.complete(Unit)
            jobs.forEach { it.cancel() }
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `multiple concurrent disconnect calls complete safely`() = runBlocking {
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        var connection: KtorWebSocketClientConnection? = null
        try {
            val port = server.engine.resolvedConnectors().first().port
            connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            // Launch multiple concurrent disconnect calls
            val disconnectJobs = (1..10).map {
                launch(Dispatchers.Default) { connection.disconnect() }
            }

            withTimeout(5_000) {
                disconnectJobs.forEach { it.join() }
                connectJob.join()
            }
            assertEquals(ConnectionState.DISCONNECTED, connection.connectionState.value)
        } finally {
            connection?.disconnect()
            server.stop(500, 1_000)
        }
    }

    @Test
    fun `slow consumer receives messages in order under sustained backpressure`() = runBlocking {
        val messageCount = 200 // Well above buffer size of 64
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/test") {
                    for (i in 0 until messageCount) {
                        send(Frame.Text("msg-$i"))
                    }
                    // Keep alive until client disconnects
                    for (frame in incoming) { /* keep alive */ }
                }
            }
        }.start(wait = false)

        var connection: KtorWebSocketClientConnection? = null
        try {
            val port = server.engine.resolvedConnectors().first().port
            connection = KtorWebSocketClientConnection("ws://localhost:$port/test")

            val connectJob = launch(Dispatchers.Default) { connection.connect() }
            withTimeout(5_000) {
                connection.connectionState.first { it == ConnectionState.CONNECTED }
            }

            try {
                // Collect slowly with periodic delays to exercise buffer fill/drain cycles.
                // With BUFFERED (64, SUSPEND), the receive loop suspends when the buffer fills,
                // then resumes as the consumer drains it. No messages should be dropped.
                val consumed = mutableListOf<String>()
                withTimeout(30_000) {
                    connection.incoming.take(messageCount).collect { msg ->
                        consumed.add(msg)
                        if (consumed.size % 10 == 0) delay(50)
                    }
                }

                assertEquals(messageCount, consumed.size)
                for (i in 0 until messageCount) {
                    assertEquals("msg-$i", consumed[i], "Message $i out of order or missing")
                }
            } finally {
                connection.disconnect()
                withTimeout(5_000) { connectJob.join() }
            }
        } finally {
            server.stop(500, 1_000)
        }
    }
}
