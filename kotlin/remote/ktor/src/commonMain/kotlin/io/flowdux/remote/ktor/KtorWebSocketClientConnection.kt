package io.flowdux.remote.ktor

import io.flowdux.remote.ClientConnection
import io.flowdux.remote.ConnectionState
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * Ktor-based WebSocket client implementation of [ClientConnection].
 *
 * This class provides a multiplatform WebSocket connection using Ktor client.
 * It handles connection lifecycle, message sending/receiving, and exposes
 * connection state as a reactive flow.
 *
 * [connect] suspends until the connection is closed — the caller is responsible
 * for launching it in an appropriate coroutine scope.
 *
 * ## Single-use lifecycle
 *
 * Each instance supports a single connection lifecycle. Once the connection terminates —
 * whether by calling [disconnect], a server-initiated close, or a connection failure —
 * the internal channels are closed and cannot be reopened. Calling [connect] again on the
 * same instance throws [IllegalStateException]. Create a new instance to reconnect:
 *
 * ```kotlin
 * val conn1 = KtorWebSocketClientConnection(url)
 * conn1.connect()   // suspends until disconnected
 * conn1.disconnect()
 *
 * // Create a new instance for reconnection
 * val conn2 = KtorWebSocketClientConnection(url)
 * conn2.connect()
 * ```
 *
 * ## Concurrency & Thread Safety
 *
 * - [send] is thread-safe: multiple coroutines may call it concurrently. If the connection
 *   closes while a send is in progress, [ClosedSendChannelException] is caught internally
 *   and converted to [IllegalStateException].
 * - [connect] is guarded by an internal [Mutex]; concurrent calls are serialized and only
 *   the first one establishes a WebSocket session.
 * - [disconnect] may be called concurrently or multiple times. This is safe in practice
 *   because close operations on the underlying Ktor channels, WebSocket session, and
 *   [HttpClient] are idempotent by contract. The `@Volatile` fields in this class are
 *   used to ensure visibility across threads, but they do not make compound operations
 *   (such as checking a field and then closing) atomic or provide additional locking.
 *
 * ## Backpressure
 *
 * Both incoming and outgoing channels use [Channel.BUFFERED] (64 elements, SUSPEND overflow):
 *
 * - **Incoming**: When the buffer fills up, the WebSocket receive loop suspends until the
 *   consumer collects messages from [incoming]. Consumers should collect promptly to avoid
 *   blocking WebSocket frame processing, which applies backpressure to the server.
 * - **Outgoing**: [send] suspends when the outgoing buffer is full, applying backpressure
 *   to the caller until the WebSocket can transmit buffered messages.
 *
 * @param url WebSocket URL to connect to (e.g., "ws://localhost:8080/path" or "wss://example.com/path")
 * @param httpClient Optional pre-configured HttpClient. If not provided, a dedicated HttpClient
 *   is created and closed on [disconnect]. If provided, the caller manages its lifecycle.
 */
class KtorWebSocketClientConnection(private val url: String, httpClient: HttpClient? = null) : ClientConnection {
    private val httpClient: HttpClient
    private val isClientOwned: Boolean

    init {
        if (httpClient != null) {
            this.httpClient = httpClient
            this.isClientOwned = false
        } else {
            this.httpClient = createDefaultHttpClient()
            this.isClientOwned = true
        }
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    override val connectionState: StateFlow<ConnectionState> = _connectionState

    private val incomingChannel = Channel<String>(Channel.BUFFERED)
    override val incoming: Flow<String> = incomingChannel.receiveAsFlow()

    private val outgoingChannel = Channel<String>(Channel.BUFFERED)

    @Volatile
    private var session: WebSocketSession? = null

    @Volatile
    private var terminated = false
    private val connectMutex = Mutex()

    override suspend fun send(message: String) {
        // Best-effort fast-fail guard. The authoritative safety net is the
        // ClosedSendChannelException catch below, which handles the race between
        // this check and a concurrent disconnect() closing the channel.
        if (_connectionState.value != ConnectionState.CONNECTED) {
            throw IllegalStateException("Cannot send message: WebSocket is not connected")
        }
        try {
            outgoingChannel.send(message)
        } catch (_: ClosedSendChannelException) {
            throw IllegalStateException("Cannot send message: WebSocket connection was closed")
        } catch (e: CancellationException) {
            // Either the caller was cancelled (rethrow), or the connection closed while this
            // call was suspended on a full buffer and closeOutgoing() woke it up.
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Cannot send message: WebSocket connection was closed", e)
        }
    }

    /**
     * Stops accepting outgoing messages and wakes up senders suspended on a full buffer.
     *
     * [Channel.close] alone leaves already-suspended senders waiting for a receiver. Once the
     * connection is gone nothing receives anymore, so those [send] calls would never return.
     * Messages still in the buffer are dropped; they could not be delivered anyway.
     */
    private fun closeOutgoing() {
        outgoingChannel.close()
        outgoingChannel.cancel()
    }

    override suspend fun connect() {
        connectMutex.withLock {
            if (_connectionState.value != ConnectionState.DISCONNECTED) return
            if (terminated) {
                throw IllegalStateException(
                    "Cannot reconnect: this instance has already been used. " +
                        "Create a new KtorWebSocketClientConnection instance to reconnect.",
                )
            }
            _connectionState.value = ConnectionState.CONNECTING
        }

        try {
            httpClient.webSocket(url) {
                session = this
                _connectionState.value = ConnectionState.CONNECTED
                try {
                    coroutineScope {
                        launch {
                            try {
                                for (frame in incoming) {
                                    if (frame is Frame.Text) {
                                        try {
                                            incomingChannel.send(frame.readText())
                                        } catch (_: ClosedSendChannelException) {
                                            // disconnect() closed incomingChannel concurrently.
                                            // This is expected — break and let connect() terminate.
                                            break
                                        }
                                    }
                                }
                            } finally {
                                // Close outgoingChannel so the outgoing loop terminates
                                // and any blocked senders fail fast. This is consistent
                                // with disconnect() which also closes channels.
                                outgoingChannel.close()
                            }
                        }
                        launch {
                            for (message in outgoingChannel) {
                                send(Frame.Text(message))
                            }
                        }
                    }
                } finally {
                    session = null
                }
            }
        } finally {
            terminated = true
            _connectionState.value = ConnectionState.DISCONNECTED
            closeOutgoing()
        }
    }

    override suspend fun disconnect() {
        terminated = true
        _connectionState.value = ConnectionState.DISCONNECTED
        // Before closing the session: session.close() can suspend while the peer is not reading,
        // and suspended senders must not have to wait for it.
        closeOutgoing()
        session?.close()
        session = null
        incomingChannel.close()
        if (isClientOwned) {
            httpClient.close()
        }
    }

    companion object {
        /**
         * Create a [KtorWebSocketClientConnection] with host, port, and path components.
         *
         * @param host Server hostname (default: "localhost")
         * @param port Server port (default: 8080)
         * @param path WebSocket path (default: "/")
         * @param secure Whether to use WSS (default: false)
         */
        fun create(
            host: String = "localhost",
            port: Int = 8080,
            path: String = "/",
            secure: Boolean = false,
        ): KtorWebSocketClientConnection {
            val scheme = if (secure) "wss" else "ws"
            val url = "$scheme://$host:$port$path"
            return KtorWebSocketClientConnection(url)
        }
    }
}

/**
 * Platform-specific factory for creating default HttpClient with WebSocket support.
 */
internal expect fun createDefaultHttpClient(): HttpClient
