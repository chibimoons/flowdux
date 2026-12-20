package io.flowdux

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val DEFAULT_CONCURRENCY = 16
private const val STREAM_BACKLOG = 64

/**
 * Holds state and runs dispatched actions through the middleware chain into the reducer.
 *
 * ## Ordering
 *
 * Actions are queued in the order [dispatch] is called and each one starts its middleware
 * processing in that order. An action whose processing never suspends (no processor, or a
 * processor that only emits) therefore reaches the reducer in dispatch order.
 *
 * A processor that suspends (I/O, `delay`, waiting on a lock) lets later actions overtake it;
 * that is what allows slow work to run concurrently. To keep dispatch order across suspending
 * processors use the [sequential] strategy, which now queues them in dispatch order. The
 * [concurrent] strategy does the opposite: it gives up ordering for that action type so its
 * processors can start in parallel on other threads.
 *
 * ## Concurrency limit
 *
 * `concurrency` is the number of actions that may be in the middleware chain at the same time.
 * When the limit is reached, later actions wait in the queue, including ones that need no
 * processing, until a running one finishes. A [FlowHolderAction] is a stream rather than a unit
 * of work and does not count against the limit, so long-lived streams such as connection
 * listeners cannot exhaust it.
 *
 * ## Queueing
 *
 * [dispatch] never suspends and never drops an action, so the queue is unbounded: a producer
 * that dispatches faster than the store can process grows memory instead of being slowed down.
 * Streams are different: a [FlowHolderAction] with [FlowActionDelivery.Dispatch] can suspend, and
 * does so while too many of its inner actions are still waiting in the queue.
 *
 * ## Lifetime
 *
 * The store closes itself when its scope completes, so a cancelled scope behaves like [close].
 */
@OptIn(ExperimentalAtomicApi::class)
class Store<S : State, A : Action> internal constructor(
    initialState: S,
    private val reducer: Reducer<S, A>,
    private val middlewares: List<Middleware<S, A>>,
    private val errorProcessor: ErrorProcessor<A>,
    private val logger: StoreLogger<S, A>,
    private val scope: CoroutineScope,
    private val concurrency: Int,
) {
    init {
        require(concurrency > 0) { "concurrency must be positive, but was $concurrency" }
    }

    // Unbounded on purpose: dispatch() is a non-suspending function that must neither block the
    // caller nor drop actions, and enqueueing directly from the caller is what preserves order.
    private val actionFlow = Channel<Any>(Channel.UNLIMITED)

    // Inner actions a Dispatch-delivery stream puts back into the queue. A stream can suspend,
    // unlike dispatch(), so it waits here once this many of them are queued.
    private val streamBacklog = Semaphore(STREAM_BACKLOG)
    private val _isClosed = AtomicBoolean(false)
    private val isLoggingEnabled = logger::class != NoOpStoreLogger::class

    val isClosed: Boolean get() = _isClosed.load()

    private val stateFlow =
        channelFlow {
            val slots = Semaphore(concurrency)
            for (queued in actionFlow) {
                val action = unwrap(queued)
                slots.acquire()
                val slot = Slot(slots, levels = middlewares.size + 1, limit = concurrency)
                // UNDISPATCHED: processing starts right here, in queue order, and runs until its
                // first suspension before the next action is taken from the queue.
                if (action is FlowHolderAction) slot.release()
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        processAction(action, this@channelFlow, slot)
                    } finally {
                        slot.release()
                    }
                }
            }
        }.map { reduceAction(state.value, it) }
            .stateIn(scope, SharingStarted.Eagerly, initialState)

    init {
        // A store whose scope is gone has nothing left to read the queue, so close it: later
        // dispatches are rejected instead of piling up. Runs right away for a cancelled scope.
        scope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    private suspend fun processAction(action: A, output: SendChannel<A>, slot: Slot) {
        try {
            coroutineScope { runChain(action, index = 0, output, slot, holdsSlot = true, emitterPermit = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") error: Throwable,
        ) {
            if (isLoggingEnabled) logger.onErrorOccurred(error)
            // The failed work has given its slot back by now; recovery is work too.
            slot.withSlot {
                errorProcessor.process(error).collect { handled ->
                    if (isLoggingEnabled) logger.onErrorHandled(handled)
                    output.send(handled)
                }
            }
        }
    }

    /**
     * Runs [action] through the middlewares from [index] on and sends what comes out of the last
     * one to [output].
     *
     * Every action a middleware emits continues down the chain in its own coroutine, so a slow
     * next step does not hold back the middleware's next emission. For one dispatched action, at
     * most `concurrency` steps are in flight at each position in the chain; beyond that whoever
     * emits into that position suspends. This is the backpressure that keeps a fast producer
     * from piling up work, and it reaches back up the chain when a later position is blocked.
     * [emitterPermit] is this step's share of its position's allowance and is returned when the
     * step itself is done. An emitted [FlowHolderAction] takes no share, since it may never end.
     *
     * [holdsSlot] says whether this part of the work counts against the store's concurrency
     * limit. It is dropped for a [FlowHolderAction] and everything that comes out of it: a stream
     * is not a unit of work. The slot itself is freed once no counted work is left.
     */
    @Suppress("LongParameterList")
    private suspend fun runChain(
        action: A,
        index: Int,
        output: SendChannel<A>,
        slot: Slot,
        holdsSlot: Boolean,
        emitterPermit: Semaphore?,
    ) {
        val counted = holdsSlot && action !is FlowHolderAction
        if (counted) slot.enter()
        var finished = false

        fun finish() {
            if (finished) return
            finished = true
            if (counted) slot.exit()
            emitterPermit?.release()
        }
        try {
            if (index == middlewares.size) {
                if (isLoggingEnabled) logger.onMiddlewaresCompleted(action)
                output.send(action)
                return
            }
            val middleware = middlewares[index]
            if (isLoggingEnabled) logger.onMiddlewareProcessing(middleware.name, action)
            coroutineScope {
                middleware.process(getState = { currentState }, action = action).collect { emitted ->
                    // A stream may never end, so it must not use up the next step's allowance.
                    val permit = if (emitted is FlowHolderAction) {
                        null
                    } else {
                        slot.stepLimit(index + 1).also {
                            it.acquire()
                        }
                    }
                    // UNDISPATCHED keeps emission order, and lets the continuation register its
                    // slot use before this emitter can give up its own.
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        runChain(emitted, index + 1, output, slot, counted, permit)
                    }
                }
                // This step is done; what it emitted accounts for itself from here on.
                finish()
            }
        } finally {
            finish()
        }
    }

    /**
     * One processing slot of the store, plus the per-position limits of the action using it.
     *
     * The slot is taken when an action is picked from the queue and freed when the last piece of
     * counted work for that action finishes, or right away for an action that has none.
     */
    private class Slot(private val slots: Semaphore, levels: Int, private val limit: Int) {
        private val working = AtomicInt(0)
        private val released = AtomicBoolean(false)
        private val stepLimits = AtomicArray<Semaphore?>(arrayOfNulls(levels + 1))

        fun enter() {
            working.incrementAndFetch()
        }

        fun exit() {
            if (working.decrementAndFetch() == 0) release()
        }

        /** Safe to call more than once. */
        fun release() {
            if (released.compareAndSet(expectedValue = false, newValue = true)) slots.release()
        }

        /** Runs [block] holding a slot, taking one again if this one was already given back. */
        suspend fun withSlot(block: suspend () -> Unit) {
            if (!released.load()) {
                block()
                return
            }
            slots.withPermit { block() }
        }

        /** Limit on the steps in flight at chain position [index]; created on first use. */
        fun stepLimit(index: Int): Semaphore {
            stepLimits.loadAt(index)?.let { return it }
            val created = Semaphore(limit)
            return if (stepLimits.compareAndSetAt(index, expectedValue = null, newValue = created)) {
                created
            } else {
                stepLimits.loadAt(index)!!
            }
        }
    }

    val state: StateFlow<S> = stateFlow

    val currentState: S get() = stateFlow.value

    /**
     * Queues [action] for processing. Returns immediately; see the class documentation for the
     * ordering this guarantees. Dispatching to a closed store is ignored and reported to the logger.
     */
    fun dispatch(action: A) {
        if (_isClosed.load()) {
            if (isLoggingEnabled) logger.onDispatchAfterClose(action)
            return
        }
        if (isLoggingEnabled) logger.onActionDispatched(action)
        // Fails only when close() ran between the check above and here.
        if (actionFlow.trySend(action).isFailure && isLoggingEnabled) logger.onDispatchAfterClose(action)
    }

    /**
     * Queues an inner action of a [FlowActionDelivery.Dispatch] stream. Suspends while too many
     * of them are waiting in the queue, so a stream that emits faster than the store processes
     * is slowed down instead of filling the queue.
     */
    internal suspend fun dispatchFromStream(action: A) {
        if (_isClosed.load()) {
            if (isLoggingEnabled) logger.onDispatchAfterClose(action)
            return
        }
        streamBacklog.acquire()
        if (isLoggingEnabled) logger.onActionDispatched(action)
        if (actionFlow.trySend(StreamItem(action)).isFailure) {
            streamBacklog.release()
            if (isLoggingEnabled) logger.onDispatchAfterClose(action)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun unwrap(queued: Any): A = if (queued is StreamItem) {
        streamBacklog.release()
        queued.action as A
    } else {
        queued as A
    }

    fun close() {
        if (!_isClosed.compareAndSet(expectedValue = false, newValue = true)) return
        actionFlow.close()
        scope.cancel()
        // A closed channel keeps what was queued. Nothing will read it anymore, so drop it
        // instead of holding on to the payloads for as long as the store is referenced.
        do {
            val dropped = actionFlow.tryReceive()
        } while (dropped.isSuccess)
    }

    private fun reduceAction(currentState: S, action: A): S {
        if (action is DrainSentinel) {
            action.signal.complete(Unit)
            return currentState
        }
        val newState = reducer.reduce(currentState, action)
        if (isLoggingEnabled) logger.onStateReduced(action, currentState, newState)
        return newState
    }

    /**
     * Gracefully closes the store after all pending actions have been processed.
     *
     * Optionally dispatches cleanup actions (e.g., disconnect, leave room) via [beforeClose],
     * then waits for all queued actions to drain before calling [close].
     *
     * **How it works:** A sentinel action is enqueued after all [beforeClose] dispatches.
     * The sentinel passes through the full middleware pipeline (middlewares pass it through
     * as an unknown action type). When it reaches the reducer, it signals completion without
     * modifying state. This guarantees all previously dispatched actions have been fully
     * processed before [close] is called.
     *
     * **Limitations:**
     * - In-flight [FlowHolderAction]s may still emit actions after the sentinel is processed,
     *   since their flows are collected independently by [FlowHolderMiddleware].
     * - If a middleware filters unknown action types instead of passing them through,
     *   the sentinel will not reach the reducer and the call will fall back to [timeout].
     *
     * @param timeout Maximum time to wait for pending actions to drain. Defaults to 5 seconds.
     * @param beforeClose Optional suspend block invoked before draining.
     *        Use the provided `dispatch` function to enqueue cleanup actions.
     *        Actions are sent directly to the channel (not via [dispatch]) to guarantee
     *        ordering: all cleanup actions will be enqueued before the drain sentinel.
     */
    suspend fun closeGracefully(
        timeout: Duration = 5.seconds,
        beforeClose: (suspend (dispatch: suspend (A) -> Unit) -> Unit)? = null,
    ) {
        if (_isClosed.load()) return
        beforeClose?.invoke {
            if (isLoggingEnabled) logger.onActionDispatched(it)
            actionFlow.send(it)
        }
        val signal = CompletableDeferred<Unit>()
        try {
            actionFlow.send(DrainSentinel(signal))
        } catch (_: ClosedSendChannelException) {
            close()
            return
        }
        try {
            withTimeout(timeout) { signal.await() }
        } catch (_: TimeoutCancellationException) {
            // Timeout expired; close anyway
        }
        close()
    }

    private class DrainSentinel(val signal: CompletableDeferred<Unit>) : Action

    private class StreamItem(val action: Action)
}

/**
 * Creates a [Store].
 *
 * @param middlewares Middlewares an action passes through, in order, before the reducer.
 * @param scope Scope the store's pipeline runs in. Closing the store cancels it.
 * @param concurrency How many actions may be in the middleware chain at the same time; must be
 *        positive. Never-ending [FlowHolderAction] streams do not count. See [Store] for what
 *        happens when the limit is reached.
 * @throws IllegalArgumentException if [concurrency] is not positive.
 */
fun <S : State, A : Action> createStore(
    initialState: S,
    middlewares: List<Middleware<S, A>> = emptyList(),
    reducer: Reducer<S, A>,
    errorProcessor: ErrorProcessor<A> = DefaultErrorProcessor(),
    logger: StoreLogger<S, A> = NoOpStoreLogger(),
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    concurrency: Int = DEFAULT_CONCURRENCY,
): Store<S, A> {
    lateinit var store: Store<S, A>
    val allMiddlewares =
        middlewares +
            FlowHolderMiddleware<S, A>(logger, dispatch = { store.dispatchFromStream(it) })
    store =
        Store(
            initialState = initialState,
            reducer = reducer,
            middlewares = allMiddlewares,
            errorProcessor = errorProcessor,
            logger = logger,
            scope = scope,
            concurrency = concurrency,
        )
    return store
}
