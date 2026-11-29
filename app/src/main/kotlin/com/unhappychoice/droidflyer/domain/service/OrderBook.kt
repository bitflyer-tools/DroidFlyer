package com.unhappychoice.droidflyer.domain.service

import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Board
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Order
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import java.util.Collections
import java.util.TreeMap
import java.util.concurrent.TimeUnit

internal enum class BoardSource { SNAPSHOT, DELTA, REST, DISCONNECT }

internal data class BoardUpdate(val board: Board, val source: BoardSource, val requestRevision: Long? = null) {
    companion object {
        fun disconnected() = BoardUpdate(Board(0.0, emptyList(), emptyList()), BoardSource.DISCONNECT)
    }
}

internal fun boardUpdates(snapshots: Observable<Board>, deltas: Observable<Board>): Observable<BoardUpdate> =
    Observable.merge(
        snapshots.map { BoardUpdate(it, BoardSource.SNAPSHOT) },
        deltas.map { BoardUpdate(it, BoardSource.DELTA) }
    )

internal class OrderBookFallback {
    private var revisionCounter = 0L
    // Cold start has no full book yet, so deltas must wait until a REST or realtime snapshot seeds one.
    private var awaitingBaseline = true
    @Volatile private var revision: Long? = 0L

    // Calls arrive through the serialized merged board stream.
    fun acceptUpdate(update: BoardUpdate): BoardUpdate? {
        when (update.source) {
            BoardSource.SNAPSHOT -> {
                awaitingBaseline = false
                revision = null
            }
            BoardSource.DISCONNECT -> {
                awaitingBaseline = true
                revision = ++revisionCounter
            }
            BoardSource.DELTA -> {
                if (awaitingBaseline) return null
                if (revision != null) revision = ++revisionCounter
            }
            BoardSource.REST -> {
                if (!isCurrent(update)) return null
                if (awaitingBaseline) {
                    awaitingBaseline = false
                    // Later deltas depend on this baseline and follow it through the queue.
                    return update.copy(requestRevision = null)
                }
            }
        }
        return update
    }

    fun requestRevision(): Long? = revision

    fun isCurrent(update: BoardUpdate): Boolean =
        update.requestRevision?.let { it == revision } ?: true
}

internal sealed class OrderBookEvent {
    data class Quotes(val bestAsk: Long, val bestBid: Long) : OrderBookEvent()
    data class View(val board: Board) : OrderBookEvent()
}

private sealed class OrderBookSignal {
    data class Update(val update: BoardUpdate) : OrderBookSignal()
    data class Visibility(val visible: Boolean) : OrderBookSignal()
}

internal fun observeOrderBook(
    updates: Observable<BoardUpdate>,
    serialScheduler: Scheduler,
    isCurrent: (BoardUpdate) -> Boolean = { true },
    visible: Observable<Boolean> = Observable.just(true)
): Observable<OrderBookEvent> = Observable.defer {
    val book = OrderBook()
    val updateSignals: Observable<OrderBookSignal> = updates.map { OrderBookSignal.Update(it) }
    val visibilitySignals: Observable<OrderBookSignal> =
        visible.distinctUntilChanged().map { OrderBookSignal.Visibility(it) }

    // Updates and visibility are merged into one sequence before observeOn so a visibility change
    // racing a board update is delivered in the order it was actually published, instead of each
    // being queued on its own observeOn and letting one queue's batch run ahead of the other's.
    Observable.merge(updateSignals, visibilitySignals)
        .observeOn(serialScheduler)
        .publish { signals ->
            // Shared so the update is applied to the mutable book exactly once, no matter how many
            // of the branches below (quotes, disconnect view, sampled view) subscribe to it.
            val applied = signals.ofType(OrderBookSignal.Update::class.java)
                .map { it.update }
                .filter { isCurrent(it) && book.apply(it) }
                .share()
            val visibility = signals.ofType(OrderBookSignal.Visibility::class.java).map { it.visible }

            Observable.merge<OrderBookEvent>(
                applied.map { book.quotes() }.distinctUntilChanged(),
                // The first visibility value reflects the starting state, not a transition into view.
                visibility.skip(1).filter { it }.map { OrderBookEvent.View(book.view()) },
                visibility.switchMap { isVisible ->
                    if (!isVisible) return@switchMap Observable.empty<OrderBookEvent>()
                    Observable.merge(
                        applied.filter { it.source == BoardSource.DISCONNECT }
                            .map { OrderBookEvent.View(book.view()) },
                        applied.filter { it.source != BoardSource.DISCONNECT }
                            .sample(300, TimeUnit.MILLISECONDS, serialScheduler, true)
                            .map { OrderBookEvent.View(book.view()) }
                    )
                }
            )
        }
}

private class OrderBook {
    fun apply(update: BoardUpdate): Boolean {
        if (update.source == BoardSource.REST && hasRealtimeSnapshot) return false
        if (update.source == BoardSource.SNAPSHOT) hasRealtimeSnapshot = true
        if (update.source == BoardSource.DISCONNECT) hasRealtimeSnapshot = false
        if (update.source != BoardSource.DELTA) {
            midPrice = update.board.midPrice
            bids.clear()
            asks.clear()
        }
        bids.applyLevels(update.board.bids)
        asks.applyLevels(update.board.asks)
        return true
    }

    fun quotes() = OrderBookEvent.Quotes(
        asks.firstEntry()?.key ?: 0L,
        bids.firstEntry()?.key ?: 0L
    )

    fun view() = Board(midPrice, bids.immutableLevels(), asks.immutableLevels())

    private val bids = TreeMap<Long, Order>(reverseOrder())
    private val asks = TreeMap<Long, Order>()
    private var midPrice = 0.0
    private var hasRealtimeSnapshot = false

    private fun TreeMap<Long, Order>.applyLevels(levels: List<Order>) {
        levels.forEach { level ->
            if (level.size == 0.0) remove(level.price) else put(level.price, level)
        }
    }

    private fun TreeMap<Long, Order>.immutableLevels(): List<Order> =
        Collections.unmodifiableList(ArrayList(values))
}
