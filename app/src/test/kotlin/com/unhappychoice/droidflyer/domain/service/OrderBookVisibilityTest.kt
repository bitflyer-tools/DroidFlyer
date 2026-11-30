package com.unhappychoice.droidflyer.domain.service

import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Board
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Order
import io.reactivex.rxjava3.schedulers.TestScheduler
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.Assert.assertEquals
import org.junit.Test

class OrderBookVisibilityTest {
    private val scheduler = TestScheduler()
    private val updates = PublishSubject.create<BoardUpdate>()
    private val visibility = PublishSubject.create<Boolean>()
    private val groupingSizes = BehaviorSubject.createDefault(1L)
    private val events = observeOrderBook(
        updates, scheduler, visible = visibility.startWithItem(false), groupingSizes = groupingSizes
    ).test()

    @Test
    fun deepUpdatesStayOutsideSnapshotsUntilDeletionOrRegroupingBringsThemIntoView() {
        val bids = (1000L downTo 1L).map { Order(it, 1.0) }
        val asks = (1001L..2000L).map { Order(it, 1.0) }
        send(Board(1000.5, bids, asks), BoardSource.SNAPSHOT)
        visibility.onNext(true)
        scheduler.triggerActions()

        repeat(3) { index ->
            val size = 2.0 + index
            send(Board(0.0, listOf(Order(900L, size)), listOf(Order(1100L, size))))
            scheduler.advanceTimeBy(300, MILLISECONDS)
        }
        val expected = OrderBookEvent.View(Board(1000.5, bids.take(50), asks.take(50)))
        assertEquals(List(4) { expected }, events.values().filterIsInstance<OrderBookEvent.View>())

        send(Board(0.0, listOf(bids.first().copy(size = 0.0)), listOf(asks.first().copy(size = 0.0))))
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertEquals(
            OrderBookEvent.View(Board(1000.5, bids.drop(1).take(50), asks.drop(1).take(50))),
            events.values().last()
        )
        assertEquals(OrderBookEvent.Quotes(1002, 999), events.values().filterIsInstance<OrderBookEvent.Quotes>().last())

        groupingSizes.onNext(10L)
        scheduler.triggerActions()
        val expandedBids = bids.filter { it.price in 500L..999L }.map {
            if (it.price == 900L) it.copy(size = 4.0) else it
        }
        val expandedAsks = asks.filter { it.price in 1002L..1500L }.map {
            if (it.price == 1100L) it.copy(size = 4.0) else it
        }
        assertEquals(OrderBookEvent.View(Board(1000.5, expandedBids, expandedAsks), 10L), events.values().last())
    }

    @Test
    fun snapshotTraversalStopsAtTheFirstLevelOfTheNextBucket() {
        val levels = (1L..1000L).map { Order(it, 1.0) }
        var reads = 0
        val countedLevels = Iterable { levels.asSequence().onEach { reads++ }.iterator() }

        assertEquals(levels.take(50), countedLevels.visibleLevels { it.price })
        assertEquals(51, reads)
        reads = 0
        assertEquals(levels.take(500), countedLevels.visibleLevels { it.ceiledPrice(10L) })
        assertEquals(501, reads)
    }

    @Test
    fun hiddenLimitSkipsSnapshotsButQuotesTrackDeltasAndDisconnects() {
        val bids = (1L..1000L).map { Order(it, 1.0) }
        val asks = (2000L downTo 1001L).map { Order(it, 1.0) }
        send(Board(1000.5, bids, asks), BoardSource.SNAPSHOT)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        events.assertValue(OrderBookEvent.Quotes(1001, 1000))

        send(Board(0.0, listOf(Order(1000, 2.0)), emptyList()))
        scheduler.advanceTimeBy(600, MILLISECONDS)
        events.assertValueCount(1)

        updates.onNext(BoardUpdate(Board(0.0, emptyList(), emptyList()), BoardSource.DISCONNECT))
        scheduler.triggerActions()
        events.assertValues(OrderBookEvent.Quotes(1001, 1000), OrderBookEvent.Quotes(0, 0))

        visibility.onNext(true)
        scheduler.triggerActions()
        events.assertValueCount(3)
        events.assertValueAt(2, OrderBookEvent.View(Board(0.0, emptyList(), emptyList())))

        send(Board(0.0, listOf(Order(5, 1.0)), listOf(Order(10, 1.0))), BoardSource.SNAPSHOT)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        events.assertValueCount(5)
        events.assertValueAt(3, OrderBookEvent.Quotes(10, 5))
        events.assertValueAt(4, OrderBookEvent.View(Board(0.0, listOf(Order(5, 1.0)), listOf(Order(10, 1.0)))))
    }

    @Test
    fun reselectingLimitAfterHidingAgainResumesSampling() {
        send(Board(100.0, listOf(Order(99, 1.0)), listOf(Order(101, 1.0))), BoardSource.SNAPSHOT)
        visibility.onNext(true)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        events.assertValueAt(1, OrderBookEvent.View(Board(100.0, listOf(Order(99, 1.0)), listOf(Order(101, 1.0)))))

        visibility.onNext(false)
        send(Board(0.0, listOf(Order(98, 1.0)), emptyList()))
        scheduler.advanceTimeBy(600, MILLISECONDS)
        events.assertValueCount(2)

        visibility.onNext(true)
        scheduler.triggerActions()
        events.assertValueAt(
            2,
            OrderBookEvent.View(Board(100.0, listOf(Order(99, 1.0), Order(98, 1.0)), listOf(Order(101, 1.0))))
        )

        send(Board(0.0, listOf(Order(97, 1.0)), emptyList()))
        scheduler.advanceTimeBy(300, MILLISECONDS)
        events.assertValueCount(4)
        events.assertValueAt(
            3,
            OrderBookEvent.View(
                Board(100.0, listOf(Order(99, 1.0), Order(98, 1.0), Order(97, 1.0)), listOf(Order(101, 1.0)))
            )
        )
    }

    private fun send(board: Board, source: BoardSource = BoardSource.DELTA) {
        updates.onNext(BoardUpdate(board, source))
    }
}
