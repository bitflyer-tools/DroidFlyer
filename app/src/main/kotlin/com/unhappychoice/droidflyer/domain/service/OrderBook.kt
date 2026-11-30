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

internal const val ORDER_BOOK_DISPLAY_DEPTH = 50

internal sealed class OrderBookEvent {
    data class Quotes(val bestAsk: Long, val bestBid: Long) : OrderBookEvent()
    data class View(val board: Board, val groupingSize: Long = 1L) : OrderBookEvent()
}

private sealed class OrderBookSignal {
    data class Update(val update: BoardUpdate) : OrderBookSignal()
    data class Display(val visible: Boolean, val groupingSize: Long) : OrderBookSignal()
}

internal fun observeOrderBook(
    updates: Observable<BoardUpdate>,
    serialScheduler: Scheduler,
    isCurrent: (BoardUpdate) -> Boolean = { true },
    visible: Observable<Boolean> = Observable.just(true),
    groupingSizes: Observable<Long> = Observable.just(1L)
): Observable<OrderBookEvent> = Observable.defer {
    val book = OrderBook()
    val updateSignals: Observable<OrderBookSignal> = updates.map { OrderBookSignal.Update(it) }
    val displaySignals = Observable.combineLatest<Boolean, Long, OrderBookSignal>(visible, groupingSizes) { shown, size ->
        OrderBookSignal.Display(shown, size)
    }.distinctUntilChanged()

    // Updates and display settings are merged into one sequence before observeOn so a display change
    // racing a board update is delivered in the order it was actually published, instead of each
    // being queued on its own observeOn and letting one queue's batch run ahead of the other's.
    Observable.merge(updateSignals, displaySignals)
        .observeOn(serialScheduler)
        .publish { signals ->
            // Shared so the update is applied to the mutable book exactly once, no matter how many
            // of the branches below (quotes, disconnect view, sampled view) subscribe to it.
            val applied = signals.ofType(OrderBookSignal.Update::class.java)
                .map { it.update }
                .filter { isCurrent(it) && book.apply(it) }
                .share()
            val display = signals.ofType(OrderBookSignal.Display::class.java)
            val visibility = display.map { it.visible }.distinctUntilChanged()
            var groupingSize = 1L

            Observable.merge<OrderBookEvent>(
                applied.map { book.quotes() }.distinctUntilChanged(),
                // The first display setting initializes sampling. Later visible changes rebuild immediately.
                display.doOnNext { groupingSize = it.groupingSize }.skip(1).filter { it.visible }
                    .map { book.view(groupingSize) },
                visibility.switchMap { isVisible ->
                    if (!isVisible) return@switchMap Observable.empty<OrderBookEvent>()
                    Observable.merge(
                        applied.filter { it.source == BoardSource.DISCONNECT }
                            .map { book.view(groupingSize) },
                        applied.filter { it.source != BoardSource.DISCONNECT }
                            .sample(300, TimeUnit.MILLISECONDS, serialScheduler, true)
                            .map { book.view(groupingSize) }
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

    fun view(groupingSize: Long) = OrderBookEvent.View(
        Board(
            midPrice,
            bids.values.visibleLevels { it.flooredPrice(groupingSize) },
            asks.values.visibleLevels { it.ceiledPrice(groupingSize) }
        ),
        groupingSize
    )

    private val bids = TreeMap<Long, Order>(reverseOrder())
    private val asks = TreeMap<Long, Order>()
    private var midPrice = 0.0
    private var hasRealtimeSnapshot = false

    private fun TreeMap<Long, Order>.applyLevels(levels: List<Order>) {
        levels.forEach { level ->
            if (level.size == 0.0) remove(level.price) else put(level.price, level)
        }
    }
}

internal inline fun Iterable<Order>.visibleLevels(bucketPrice: (Order) -> Long): List<Order> {
    val result = ArrayList<Order>(ORDER_BOOK_DISPLAY_DEPTH)
    var previousPrice = 0L
    var buckets = 0
    for (level in this) {
        val price = bucketPrice(level)
        if (buckets == 0 || price != previousPrice) {
            if (buckets == ORDER_BOOK_DISPLAY_DEPTH) break
            buckets++
            previousPrice = price
        }
        result.add(level)
    }
    return Collections.unmodifiableList(result)
}
