package io.flowdux

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Ordering and slot-accounting guarantees of the store pipeline.
 *
 * These run on [Dispatchers.Default]: a single-threaded test scheduler executes launched
 * coroutines in FIFO order and hides every ordering problem this file is about.
 */
@OptIn(ExperimentalAtomicApi::class)
class DispatchOrderTest {
    private data class OrderState(val items: List<Int> = emptyList()) : State

    private sealed interface OrderAction : Action {
        data class Append(val value: Int) : OrderAction

        data class Slow(val value: Int) : OrderAction

        data class Parallel(val value: Int) : OrderAction

        data class Blocked(val gate: CompletableDeferred<Unit>) : OrderAction

        data class Spawn(val gate: CompletableDeferred<Unit>?) : OrderAction

        object Noise : OrderAction

        /** A stream that emits as fast as it can and never suspends on its own. */
        object Flood :
            OrderAction,
            FlowHolderAction {
            override fun toFlowAction(): Flow<Action> = flow { while (true) emit(Noise) }
        }

        object Fail : OrderAction

        object Produce : OrderAction

        object Work : OrderAction

        /** Like [Flood], but its inner actions go back through the whole pipeline. */
        object FloodDispatch :
            OrderAction,
            FlowHolderAction {
            override val delivery = FlowActionDelivery.Dispatch

            override fun toFlowAction(): Flow<Action> = flow { while (true) emit(Noise) }
        }

        /** A stream that never completes, like a connection listener. */
        data class Listen(val id: Int) :
            OrderAction,
            FlowHolderAction {
            override val strategy: ExecutionStrategy = sharedConcurrent

            override fun toFlowAction(): Flow<Action> = flow { awaitCancellation() }
        }

        data class Replay(val count: Int) :
            OrderAction,
            FlowHolderAction {
            override val delivery = FlowActionDelivery.Dispatch

            override fun toFlowAction(): Flow<Action> = (0 until count).asFlow().let { values ->
                flow { values.collect { emit(Append(it)) } }
            }
        }
    }

    private companion object {
        val sharedConcurrent = concurrent()
        const val TIMEOUT_MS = 10_000L
    }

    private val reducer =
        Reducer<OrderState, OrderAction> { state, action ->
            when (action) {
                is OrderAction.Append -> state.copy(items = state.items + action.value)
                is OrderAction.Slow -> state.copy(items = state.items + action.value)
                is OrderAction.Parallel -> state.copy(items = state.items + action.value)
                else -> state
            }
        }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun middleware(block: Middleware.ActionProcessorBuilder<OrderState, OrderAction>.() -> Unit) =
        object : Middleware<OrderState, OrderAction> {
            override val processors = buildProcessors(block)
        }

    private suspend fun Store<OrderState, OrderAction>.awaitItems(count: Int) {
        withTimeout(TIMEOUT_MS) { while (currentState.items.size < count) delay(10) }
    }

    @Test
    fun `actions without processors reach the reducer in dispatch order`() = runBlocking {
        repeat(20) {
            val store = createStore(initialState = OrderState(), reducer = reducer, scope = newScope())
            try {
                val count = 500
                for (i in 0 until count) store.dispatch(OrderAction.Append(i))

                store.awaitItems(count)

                assertEquals((0 until count).toList(), store.currentState.items)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun `actions passing through a non-suspending processor keep dispatch order`() = runBlocking {
        repeat(20) {
            val store =
                createStore(
                    initialState = OrderState(),
                    middlewares = listOf(middleware { on<OrderAction.Append> { _, action -> emit(action) } }),
                    reducer = reducer,
                    scope = newScope(),
                )
            try {
                val count = 500
                for (i in 0 until count) store.dispatch(OrderAction.Append(i))

                store.awaitItems(count)

                assertEquals((0 until count).toList(), store.currentState.items)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun `sequential keeps dispatch order for a suspending processor`() = runBlocking {
        repeat(20) {
            val store =
                createStore(
                    initialState = OrderState(),
                    middlewares =
                    listOf(
                        middleware {
                            on<OrderAction.Slow>(sequential()) { _, action ->
                                yield()
                                emit(action)
                            }
                        },
                    ),
                    reducer = reducer,
                    scope = newScope(),
                )
            try {
                val count = 200
                for (i in 0 until count) store.dispatch(OrderAction.Slow(i))

                store.awaitItems(count)

                assertEquals((0 until count).toList(), store.currentState.items)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun `inner actions of a Dispatch delivery stream keep emission order`() = runBlocking {
        repeat(20) {
            val store = createStore(initialState = OrderState(), reducer = reducer, scope = newScope())
            try {
                val count = 300
                store.dispatch(OrderAction.Replay(count))

                store.awaitItems(count)

                assertEquals((0 until count).toList(), store.currentState.items)
            } finally {
                store.close()
            }
        }
    }

    @Test
    fun `never-ending FlowHolderActions do not use up processing slots`() = runBlocking {
        val store = createStore(initialState = OrderState(), reducer = reducer, scope = newScope(), concurrency = 2)
        try {
            repeat(50) { store.dispatch(OrderAction.Listen(it)) }
            store.dispatch(OrderAction.Append(1))

            store.awaitItems(1)

            assertEquals(listOf(1), store.currentState.items)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a running processor holds its slot until it completes`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = AtomicInt(0)
        val store =
            createStore(
                initialState = OrderState(),
                middlewares =
                listOf(
                    middleware {
                        on<OrderAction.Blocked>(concurrent()) { _, action ->
                            started.incrementAndFetch()
                            action.gate.await()
                        }
                    },
                ),
                reducer = reducer,
                scope = newScope(),
                concurrency = 2,
            )
        try {
            repeat(5) { store.dispatch(OrderAction.Blocked(gate)) }
            store.dispatch(OrderAction.Append(1))

            withTimeout(TIMEOUT_MS) { while (started.load() < 2) delay(10) }
            // Both slots are taken, so the remaining three must not start and Append must wait.
            repeat(20) { delay(10) }
            assertEquals(2, started.load())
            assertEquals(emptyList(), store.currentState.items)

            gate.complete(Unit)
            store.awaitItems(1)
            withTimeout(TIMEOUT_MS) { while (started.load() < 5) delay(10) }
        } finally {
            gate.complete(Unit)
            store.close()
        }
    }

    @Test
    fun `a processor that emitted a stream keeps its slot while it is still working`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val working = CompletableDeferred<Unit>()
        val store =
            createStore(
                initialState = OrderState(),
                middlewares =
                listOf(
                    middleware {
                        on<OrderAction.Spawn> { _, action ->
                            emit(OrderAction.Listen(0))
                            working.complete(Unit)
                            action.gate?.await()
                        }
                    },
                ),
                reducer = reducer,
                scope = newScope(),
                concurrency = 1,
            )
        try {
            store.dispatch(OrderAction.Spawn(gate))
            store.dispatch(OrderAction.Append(1))

            withTimeout(TIMEOUT_MS) { working.await() }
            // The only slot belongs to the processor until it returns, whatever it emitted.
            repeat(20) { delay(10) }
            assertEquals(emptyList(), store.currentState.items)

            gate.complete(Unit)
            store.awaitItems(1)
        } finally {
            gate.complete(Unit)
            store.close()
        }
    }

    @Test
    fun `a stream emitted by a finished processor does not keep the slot`() = runBlocking {
        val store =
            createStore(
                initialState = OrderState(),
                middlewares =
                listOf(
                    middleware {
                        on<OrderAction.Spawn> { _, _ ->
                            emit(OrderAction.Listen(0))
                            emit(OrderAction.Append(7))
                            emit(OrderAction.Listen(1))
                        }
                    },
                ),
                reducer = reducer,
                scope = newScope(),
                concurrency = 1,
            )
        try {
            store.dispatch(OrderAction.Spawn(gate = null))
            store.dispatch(OrderAction.Append(1))

            store.awaitItems(2)

            assertEquals(listOf(7, 1), store.currentState.items)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a stream that emits without suspending does not block later dispatches`() = runBlocking {
        val store = createStore(initialState = OrderState(), reducer = reducer, scope = newScope())
        try {
            store.dispatch(OrderAction.Flood)
            store.dispatch(OrderAction.Append(1))

            store.awaitItems(1)

            assertEquals(listOf(1), store.currentState.items)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a Dispatch delivery stream that emits without suspending does not block later dispatches`() = runBlocking {
        val store = createStore(initialState = OrderState(), reducer = reducer, scope = newScope())
        try {
            store.dispatch(OrderAction.FloodDispatch)
            store.dispatch(OrderAction.Append(1))

            store.awaitItems(1)

            assertEquals(listOf(1), store.currentState.items)
        } finally {
            store.close()
        }
    }

    @Test
    fun `cancelling the scope closes the store`() = runBlocking {
        val scope = newScope()
        val store = createStore(initialState = OrderState(), reducer = reducer, scope = scope)
        try {
            scope.cancel()

            withTimeout(TIMEOUT_MS) { while (!store.isClosed) delay(10) }
        } finally {
            store.close()
        }
    }

    @Test
    fun `a store created with a cancelled scope is closed`() {
        val scope = newScope().also { it.cancel() }

        val store = createStore(initialState = OrderState(), reducer = reducer, scope = scope)

        assertEquals(true, store.isClosed)
    }

    @Test
    fun `error recovery counts against the concurrency limit`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val recovering = AtomicInt(0)
        val store =
            createStore(
                initialState = OrderState(),
                middlewares = listOf(middleware { on<OrderAction.Fail> { _, _ -> error("boom") } }),
                reducer = reducer,
                errorProcessor =
                object : ErrorProcessor<OrderAction> {
                    override fun process(throwable: Throwable): Flow<OrderAction> = flow {
                        recovering.incrementAndFetch()
                        gate.await()
                        emit(OrderAction.Append(-1))
                    }
                },
                scope = newScope(),
                concurrency = 1,
            )
        try {
            repeat(5) { store.dispatch(OrderAction.Fail) }

            withTimeout(TIMEOUT_MS) { while (recovering.load() < 1) delay(10) }
            // One slot: the other failures must wait for the first recovery to finish.
            repeat(20) { delay(10) }
            assertEquals(1, recovering.load())

            gate.complete(Unit)
            store.awaitItems(5)
        } finally {
            gate.complete(Unit)
            store.close()
        }
    }

    @Test
    fun `an endless producer is slowed down when work further down the chain is blocked`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val store =
            createStore(
                initialState = OrderState(),
                middlewares =
                listOf(
                    middleware { on<OrderAction.Produce> { _, _ -> while (true) emit(OrderAction.Work) } },
                    middleware { },
                    middleware { on<OrderAction.Work>(concurrent()) { _, _ -> gate.await() } },
                ),
                reducer = reducer,
                scope = newScope(),
                concurrency = 2,
            )
        try {
            store.dispatch(OrderAction.Produce)
            store.dispatch(OrderAction.Append(1))

            // Only possible if the producer suspends instead of spinning on the pipeline's thread.
            store.awaitItems(1)

            assertEquals(listOf(1), store.currentState.items)
        } finally {
            gate.complete(Unit)
            store.close()
        }
    }

    @Test
    fun `concurrent processors run in parallel and all results are applied`() = runBlocking {
        val parallelism = 8
        val running = AtomicInt(0)
        val allRunning = CompletableDeferred<Unit>()
        val store =
            createStore(
                initialState = OrderState(),
                middlewares =
                listOf(
                    middleware {
                        on<OrderAction.Parallel>(concurrent()) { _, action ->
                            if (running.incrementAndFetch() == parallelism) allRunning.complete(Unit)
                            // Completes only if all processors are in flight at the same time.
                            allRunning.await()
                            emit(action)
                        }
                    },
                ),
                reducer = reducer,
                scope = newScope(),
            )
        try {
            for (i in 0 until parallelism) store.dispatch(OrderAction.Parallel(i))

            store.awaitItems(parallelism)

            assertEquals((0 until parallelism).toSet(), store.currentState.items.toSet())
        } finally {
            allRunning.complete(Unit)
            store.close()
        }
    }

    @Test
    fun `createStore rejects a non-positive concurrency`() {
        assertFailsWith<IllegalArgumentException> {
            createStore(initialState = OrderState(), reducer = reducer, scope = newScope(), concurrency = 0)
        }
    }
}
