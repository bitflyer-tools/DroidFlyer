package com.unhappychoice.droidflyer.domain.service

import com.unhappychoice.droidflyer.domain.service.PrivateTradingState.ActiveOrdersStatus
import com.unhappychoice.droidflyer.infrastructure.bitflyer.PrivateEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.CancelChildOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Board
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrder
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrderEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Execution
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.FundingRate
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Order
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Position
import com.unhappychoice.droidflyer.presentation.presenter.OrderPresenter
import com.unhappychoice.droidflyer.presentation.presenter.OrdersPresenter
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.android.plugins.RxAndroidPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import io.reactivex.rxjava3.subjects.PublishSubject
import java.io.IOException
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.MILLISECONDS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class CurrentStatusServiceTest {
    private val scheduler = TestScheduler()
    private val orderBookScheduler = TestScheduler()
    private val mainTimers = mutableListOf<Pair<Long, Disposable>>()
    private var mainWorkerTasks = 0
    private val mainScheduler = object : Scheduler() {
        override fun createWorker(): Worker {
            val worker = scheduler.createWorker()
            return object : Worker() {
                override fun schedule(run: Runnable, delay: Long, unit: TimeUnit): Disposable {
                    mainWorkerTasks++
                    return worker.schedule(run, delay, unit)
                }

                override fun dispose() = worker.dispose()

                override fun isDisposed(): Boolean = worker.isDisposed
            }
        }

        override fun scheduleDirect(run: Runnable, delay: Long, unit: TimeUnit): Disposable =
            scheduler.scheduleDirect(run, delay, unit).also { task ->
                if (delay > 0) mainTimers.add(scheduler.now(MILLISECONDS) + unit.toMillis(delay) to task)
            }
    }
    private val responses = PublishSubject.create<Board>()
    private val snapshots = PublishSubject.create<Board>()
    private val deltas = PublishSubject.create<Board>()
    private val executions = PublishSubject.create<List<Execution>>()
    private val disconnects = PublishSubject.create<Unit>()
    private val orderEvents = PublishSubject.create<PrivateEvent<List<ChildOrderEvent>>>()
    private val initialBook = Board(100.0, emptyList(), listOf(Order(100, 1.0), Order(110, 1.0)))
    private val updatedBook = initialBook.copy(asks = listOf(Order(110, 1.0)))
    private val activeOrder = ChildOrder(
        1, "order", "FX_BTC_JPY", "SELL", "LIMIT", 110, 0, 0.5, "ACTIVE",
        "acceptance", 0.5, 0.0, 0.0, 0.0
    )
    private val api = mock(APIClientV1::class.java)
    private lateinit var service: CurrentStatusService
    private var boardRequests = 0
    private val now: Long
        get() = 1713186000000L - TimeUnit.HOURS.toMillis(1) + scheduler.now(MILLISECONDS)

    @Before
    fun setUp() {
        RxJavaPlugins.setIoSchedulerHandler { scheduler }
        RxJavaPlugins.setComputationSchedulerHandler { scheduler }
        RxJavaPlugins.setSingleSchedulerHandler { scheduler }
        RxAndroidPlugins.setInitMainThreadSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { mainScheduler }

        `when`(api.getBoard("FX_BTC_JPY"))
            .thenReturn(responses.take(1).doOnSubscribe { boardRequests++ })
        `when`(api.getPositions()).thenReturn(Observable.empty())
        `when`(api.getCollateral()).thenReturn(Observable.empty())
        `when`(api.getChildOrders("FX_BTC_JPY", count = 500)).thenReturn(Observable.empty())
        service = createService()
        scheduler.triggerActions()
    }

    private fun createService(): CurrentStatusService {
        val marketPrices = Observable.merge(
            executions.map(::latestMarketPrice).filter { it.yen != null },
            disconnects.map { MarketPrice(null) }
        )
        return CurrentStatusService(
            api, marketPrices, boardUpdates(snapshots, deltas), orderEvents,
            publicFeedDisconnects = disconnects, now = { now }
        )
    }

    private fun settlementDate(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(millis))

    @After
    fun tearDown() {
        if (::service.isInitialized) service.dispose()
        RxAndroidPlugins.reset()
        RxJavaPlugins.reset()
    }

    @Test
    fun stalledMainSchedulerDeliversOnlyTheLatestValidPriceInABurst() {
        val prices = service.currentPrice.asObservable().test()

        repeat(200) { publishPrice(100.0 + it) }
        publishPrice(Double.NaN)
        publishPrice(0.0)
        prices.assertValue(MarketPrice(null))

        scheduler.triggerActions()
        prices.assertValues(MarketPrice(null), MarketPrice(299.0))
    }

    @Test
    fun disconnectClearsTheDisplayedPriceWhenAPriceIsPending() {
        val totals = service.tradingTotals.test()
        publishPrice(100.0)
        scheduler.triggerActions()

        publishPrice(110.0)
        disconnects.onNext(Unit)
        scheduler.triggerActions()
        totals.assertValues(
            TradingTotals(null, null, null, null),
            TradingTotals(0L, 100L, null, 100L),
            TradingTotals(null, null, null, null)
        )

        publishPrice(120.0)
        scheduler.triggerActions()
        totals.assertValueAt(3, TradingTotals(0L, 120L, null, 120L)).assertValueCount(4)
    }

    @Test
    fun disconnectRemainsOrderedWhenTheFeedReconnectsBeforeMainDrains() {
        val prices = service.currentPrice.asObservable().test()

        publishPrice(100.0)
        publishPrice(110.0)
        disconnects.onNext(Unit)
        publishPrice(120.0)
        publishPrice(130.0)
        scheduler.triggerActions()

        prices.assertValues(MarketPrice(null), MarketPrice(110.0), MarketPrice(null), MarketPrice(130.0))
    }

    @Test
    fun accountUpdateUsesTheCoalescedPriceBeforeTheNextWindow() {
        val totals = service.tradingTotals.test()
        publishPrice(100.0)
        scheduler.triggerActions()

        publishPrice(110.0)
        publishPrice(120.0)
        scheduler.triggerActions()
        totals.assertValueCount(2)

        service.privateState.collateral.value = Collateral(1000.0)
        totals.assertValueAt(2, TradingTotals(0L, 120L, 1000L, 120L)).assertValueCount(3)
    }

    @Test
    fun queuedRestBaselineIsAppliedBeforeALaterDelta() {
        RxJavaPlugins.setSingleSchedulerHandler { orderBookScheduler }
        service.dispose()
        service = createService()
        scheduler.triggerActions()

        val addedAsk = Order(120, 1.0)
        responses.onNext(initialBook)
        scheduler.triggerActions()
        deltas.onNext(initialBook.copy(asks = listOf(addedAsk)))
        assertEquals(0L, service.buyPrice.value)

        orderBookScheduler.advanceTimeBy(300, MILLISECONDS)
        scheduler.triggerActions()
        assertBook(initialBook.copy(asks = initialBook.asks + addedAsk), 100)
    }

    @Test
    fun delayedRefreshDoesNotRestoreAnAskDeletedByRealtimeBeforeTheFirstSnapshot() {
        responses.onNext(initialBook)
        scheduler.triggerActions()
        service.updateStatus()
        scheduler.triggerActions()

        deltas.onNext(initialBook.copy(asks = listOf(Order(100, 0.0))))
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(updatedBook, 110)

        responses.onNext(initialBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(updatedBook, 110)
    }

    @Test
    fun deltaBeforeAnyBaselineLeavesQuotesUnavailableAndDoesNotInvalidateTheFallback() {
        deltas.onNext(Board(0.0, emptyList(), listOf(Order(120, 1.0))))
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(Board(0.0, emptyList(), emptyList()), 0)
        assertEquals(0L, service.sellPrice.value)

        responses.onNext(initialBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(initialBook, 100)

        deltas.onNext(initialBook.copy(asks = listOf(Order(100, 0.0))))
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(updatedBook, 110)
    }

    @Test
    fun delayedRefreshDoesNotReplaceARealtimeSnapshot() {
        snapshots.onNext(updatedBook)
        scheduler.triggerActions()

        responses.onNext(initialBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(updatedBook, 110)
    }

    @Test
    fun disconnectRejectsEarlierFallbackAndWaitsForASnapshotBeforeApplyingDeltas() {
        snapshots.onNext(initialBook)
        disconnects.onNext(Unit)
        responses.onNext(initialBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(Board(0.0, emptyList(), emptyList()), 0)

        service.pollStatus()
        scheduler.triggerActions()
        deltas.onNext(initialBook.copy(asks = listOf(Order(90, 1.0))))
        scheduler.triggerActions()
        assertEquals(0L, service.buyPrice.value)

        responses.onNext(updatedBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(updatedBook, 110)
        assertEquals(2, boardRequests)
    }

    @Test
    fun refreshPopulatesBookWhenNoRealtimeUpdatesArrive() {
        responses.onNext(initialBook)
        scheduler.triggerActions()
        assertEquals(100L, service.buyPrice.value)
        assertEquals(emptyList<Order>(), service.boardView.value.board.asks)

        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertBook(initialBook, 100)
    }

    @Test
    fun fundingRefreshesWhileVisibleAndRetainsTheLastQuoteAfterFailure() {
        val settlement = "2024-04-15T13:00:00"
        val zero = FundingRate(BigDecimal.ZERO, settlement)
        val negative = FundingRate(BigDecimal("-0.00375"), settlement)
        val failure = Observable.error<FundingRate>(IOException("Offline"))
        `when`(api.getFundingRate("FX_BTC_JPY")).thenReturn(
            failure, Observable.just(zero), Observable.just(zero.copy(ratio = null)), Observable.just(negative)
        )
        val visible = PublishSubject.create<Boolean>()
        val funding = service.observeFunding(visible).test()
        val zeroQuote = NextFunding(BigDecimal.ZERO, 1713186000000L)
        val negativeQuote = zeroQuote.copy(ratio = BigDecimal("-0.00375"))

        visible.onNext(true)
        scheduler.triggerActions()
        funding.assertValues(FundingStatus())

        scheduler.advanceTimeBy(59, TimeUnit.SECONDS)
        verify(api).getFundingRate("FX_BTC_JPY")
        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
        funding.assertValues(FundingStatus(), FundingStatus(zeroQuote))

        scheduler.advanceTimeBy(1, TimeUnit.MINUTES)
        visible.onNext(false)
        scheduler.advanceTimeBy(5, TimeUnit.MINUTES)
        verify(api, times(3)).getFundingRate("FX_BTC_JPY")
        funding.assertValues(FundingStatus(), FundingStatus(zeroQuote), FundingStatus(zeroQuote, stale = true))
        service.observeFunding(Observable.just(false)).test()
            .assertValue(FundingStatus(zeroQuote, stale = true))
            .dispose()

        visible.onNext(true)
        scheduler.triggerActions()
        funding.assertValues(
            FundingStatus(), FundingStatus(zeroQuote), FundingStatus(zeroQuote, stale = true), FundingStatus(negativeQuote)
        )
        funding.dispose()
    }

    @Test
    fun fundingSchedulesNoExpiryWithoutAQuoteAndExpiresOnceAtSettlement() {
        val settlementDelay = TimeUnit.SECONDS.toMillis(90)
        val settlementMillis = now + settlementDelay
        val quote = FundingRate(BigDecimal.ZERO, settlementDate(settlementMillis))
        `when`(api.getFundingRate("FX_BTC_JPY")).thenReturn(Observable.error(IOException("Offline")), Observable.just(quote))
        val visible = PublishSubject.create<Boolean>()
        val funding = service.observeFunding(visible).test()

        visible.onNext(true)
        scheduler.triggerActions()
        val tasksWhileAbsent = mainWorkerTasks
        scheduler.advanceTimeBy(59, TimeUnit.SECONDS)
        funding.assertValue(FundingStatus())
        assertTrue(mainTimers.isEmpty())
        assertEquals(tasksWhileAbsent, mainWorkerTasks)

        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
        val available = FundingStatus(NextFunding(BigDecimal.ZERO, settlementMillis))
        assertEquals(settlementDelay, mainTimers.single().first)
        val tasksWithQuote = mainWorkerTasks
        scheduler.advanceTimeTo(settlementDelay - 1, MILLISECONDS)
        funding.assertValues(FundingStatus(), available)
        assertEquals(tasksWithQuote, mainWorkerTasks)

        scheduler.advanceTimeBy(1, MILLISECONDS)
        funding.assertValues(FundingStatus(), available, FundingStatus())
        assertEquals(1, mainTimers.size)
        verify(api, times(2)).getFundingRate("FX_BTC_JPY")
        funding.dispose()
    }

    @Test
    fun fundingKeepsTheTimerForTheSameSettlementAndCancelsItForAReplacement() {
        val originalDelay = TimeUnit.SECONDS.toMillis(150)
        val updatedDelay = TimeUnit.SECONDS.toMillis(165)
        val original = FundingRate(BigDecimal.ZERO, settlementDate(now + originalDelay))
        val updated = FundingRate(BigDecimal.ONE, settlementDate(now + updatedDelay))
        `when`(api.getFundingRate("FX_BTC_JPY")).thenReturn(
            Observable.just(original), Observable.just(original.copy(ratio = BigDecimal.ONE)), Observable.just(updated)
        )
        val funding = service.observeFunding(Observable.just(true)).test()
        scheduler.triggerActions()
        val originalTimer = mainTimers.single().second

        scheduler.advanceTimeBy(1, TimeUnit.MINUTES)
        assertEquals(1, mainTimers.size)
        assertFalse(originalTimer.isDisposed)
        scheduler.advanceTimeBy(1, TimeUnit.MINUTES)
        assertTrue(originalTimer.isDisposed)
        assertEquals(listOf(originalDelay, updatedDelay), mainTimers.map { it.first })

        scheduler.advanceTimeTo(originalDelay, MILLISECONDS)
        funding.assertValueAt(3, FundingStatus(updated.toNextFunding())).assertValueCount(4)
        scheduler.advanceTimeTo(updatedDelay, MILLISECONDS)
        funding.assertValueAt(4, FundingStatus()).assertValueCount(5)
        funding.dispose()
    }

    @Test
    fun returningAfterSettlementShowsUnavailableBeforeAFreshQuoteArrives() {
        val settlementMillis = now + TimeUnit.MINUTES.toMillis(10)
        val expiringQuote = FundingRate(BigDecimal.ZERO, settlementDate(settlementMillis))
        val pendingPoll = PublishSubject.create<FundingRate>()
        `when`(api.getFundingRate("FX_BTC_JPY")).thenReturn(Observable.just(expiringQuote), pendingPoll)
        val visible = PublishSubject.create<Boolean>()
        val funding = service.observeFunding(visible).test()

        visible.onNext(true)
        scheduler.triggerActions()
        funding.assertValueAt(funding.values().lastIndex, FundingStatus(NextFunding(BigDecimal.ZERO, settlementMillis)))

        visible.onNext(false)
        assertTrue(mainTimers.single().second.isDisposed)
        scheduler.advanceTimeBy(10, TimeUnit.MINUTES)
        funding.assertValueCount(2)
        visible.onNext(true)
        funding.assertValueAt(2, FundingStatus()).assertValueCount(3)
        scheduler.triggerActions()
        assertTrue(pendingPoll.hasObservers())
        funding.dispose()
    }

    @Test
    fun completedRefreshesReleaseBoardRequestsAndKeepRealtimeSubscribed() {
        repeat(10) {
            assertTrue(responses.hasObservers())
            responses.onNext(initialBook)
            scheduler.triggerActions()
            assertFalse(responses.hasObservers())
            assertTrue(snapshots.hasObservers())

            service.updateStatus()
            scheduler.triggerActions()
        }

        assertTrue(responses.hasObservers())
        service.dispose()
        assertFalse(responses.hasObservers())
        assertFalse(snapshots.hasObservers())
    }

    @Test
    fun spotChildEventsDoNotRefreshTradingStatus() {
        emitChildEvents("BTC_JPY")
        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)

        verify(api).getPositions()
        verify(api).getChildOrders("FX_BTC_JPY", count = 500)
    }

    @Test
    fun spotChildEventsDoNotDelayOrRepeatACryptoCfdRefresh() {
        emitChildEvents("BTC_JPY", "FX_BTC_JPY")
        scheduler.advanceTimeBy(400, MILLISECONDS)
        emitChildEvents("BTC_JPY")
        scheduler.advanceTimeBy(400, MILLISECONDS)
        emitChildEvents("BTC_JPY")
        scheduler.advanceTimeBy(199, MILLISECONDS)
        verify(api).getPositions()

        scheduler.advanceTimeBy(1, MILLISECONDS)
        verify(api, times(2)).getPositions()
        verify(api, times(2)).getChildOrders("FX_BTC_JPY", count = 500)

        emitChildEvents("BTC_JPY")
        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
        verify(api, times(2)).getPositions()
        verify(api, times(2)).getChildOrders("FX_BTC_JPY", count = 500)
    }

    @Test
    fun orderScreenPollingAndReopeningRetryStaleChildOrders() {
        val refreshedOrder = activeOrder.copy(price = 120)
        val failure = Observable.error<List<ChildOrder>>(IOException("Offline"))
        `when`(api.getChildOrders("FX_BTC_JPY", count = 500))
            .thenReturn(Observable.just(listOf(activeOrder)), failure, failure, Observable.just(listOf(refreshedOrder)))
        val presenter = OrderPresenter(service)

        presenter.startPolling()
        try {
            scheduler.triggerActions()
            assertEquals(listOf(activeOrder), service.orders.value)
            scheduler.advanceTimeBy(6, TimeUnit.SECONDS)
            assertEquals(ActiveOrdersStatus.STALE, service.privateState.activeOrdersStatus.value)
            scheduler.advanceTimeBy(6, TimeUnit.SECONDS)
            verify(api, times(4)).getChildOrders("FX_BTC_JPY", count = 500)
            assertEquals(ActiveOrdersStatus.STALE, service.privateState.activeOrdersStatus.value)
            assertEquals(listOf(activeOrder), service.orders.value)

            presenter.stopPolling()
            presenter.startPolling()
            scheduler.triggerActions()
            assertEquals(ActiveOrdersStatus.AVAILABLE, service.privateState.activeOrdersStatus.value)
            assertEquals(listOf(refreshedOrder), service.orders.value)
        } finally {
            presenter.stopPolling()
        }
    }

    @Test
    fun orderEventQueuesAccountRefreshWhileBoardResponseIsHeld() {
        val orderResponses = PublishSubject.create<List<ChildOrder>>()
        `when`(api.getChildOrders("FX_BTC_JPY", count = 500))
            .thenReturn(orderResponses.take(1))
        snapshots.onNext(updatedBook)
        service.updateStatus()
        scheduler.triggerActions()

        emitChildEvents("FX_BTC_JPY")
        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
        verify(api, times(2)).getChildOrders("FX_BTC_JPY", count = 500)

        orderResponses.onNext(emptyList())
        scheduler.triggerActions()
        verify(api, times(3)).getChildOrders("FX_BTC_JPY", count = 500)
        assertTrue(responses.hasObservers())
        assertEquals(1, boardRequests)
    }

    @Test
    fun cancellationQueuesOneOrderReadWhilePositionsAndCollateralAreHeld() {
        val positions = PublishSubject.create<List<Position>>()
        val collateral = PublishSubject.create<Map<String, Any>>()
        val orderResponses = PublishSubject.create<List<ChildOrder>>()
        `when`(api.getPositions()).thenReturn(positions.take(1))
        `when`(api.getCollateral()).thenReturn(collateral.take(1))
        `when`(api.getChildOrders("FX_BTC_JPY", count = 500)).thenReturn(orderResponses.take(1))
        val cancellation = CancelChildOrderRequest(activeOrder.productCode, activeOrder.childOrderAcceptanceId)
        `when`(api.cancelChildOrder(cancellation)).thenReturn(Completable.complete())
        val presenter = OrdersPresenter(service)
        val rows = presenter.orders.test()

        service.updateStatus()
        scheduler.triggerActions()
        orderResponses.onNext(listOf(activeOrder))
        scheduler.triggerActions()
        val row = rows.values().last().single()

        service.pollStatus()
        scheduler.triggerActions()
        repeat(2) { presenter.cancelOrder(row) }
        scheduler.triggerActions()
        verify(api, times(3)).getChildOrders("FX_BTC_JPY", count = 500)

        orderResponses.onNext(listOf(activeOrder))
        scheduler.triggerActions()
        verify(api, times(4)).getChildOrders("FX_BTC_JPY", count = 500)
        orderResponses.onNext(emptyList())
        scheduler.triggerActions()

        rows.assertValues(emptyList(), listOf(row), listOf(row.copy(isCancelling = true)), listOf(row), emptyList())
        verify(api).cancelChildOrder(cancellation)
        assertTrue(positions.hasObservers())
        assertTrue(collateral.hasObservers())
        verify(api, times(2)).getPositions()
        verify(api, times(2)).getCollateral()
        verify(api, times(4)).getChildOrders("FX_BTC_JPY", count = 500)
    }

    @Test
    fun accountSwitchDropsAnOrderResponseQueuedForDelivery() {
        val oldOrders = PublishSubject.create<List<ChildOrder>>()
        val newOrder = activeOrder.copy(childOrderAcceptanceId = "new-acceptance")
        val newAccount = mock(APIClientV1::class.java)
        `when`(api.getChildOrders("FX_BTC_JPY", count = 500)).thenReturn(oldOrders.take(1))
        `when`(newAccount.getPositions()).thenReturn(Observable.empty())
        `when`(newAccount.getCollateral()).thenReturn(Observable.empty())
        `when`(newAccount.getChildOrders("FX_BTC_JPY", count = 500)).thenReturn(Observable.just(listOf(newOrder)))
        val orders = service.orders.asObservable().test()

        service.updateActiveOrders()
        scheduler.triggerActions()
        oldOrders.onNext(listOf(activeOrder))
        service.switchAccount(newAccount)
        scheduler.triggerActions()

        orders.assertValueAt(orders.values().lastIndex, listOf(newOrder))
        assertFalse(listOf(activeOrder) in orders.values())
        assertFalse(oldOrders.hasObservers())
    }

    @Test
    fun refreshesAndAccountSwitchShareAnInFlightFallback() {
        service.pollStatus()
        service.updateStatus()
        service.switchAccount(null)
        scheduler.triggerActions()
        assertEquals(1, boardRequests)
        assertTrue(responses.hasObservers())

        responses.onNext(updatedBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)
        assertFalse(responses.hasObservers())
        assertEquals(1, boardRequests)
        assertBook(updatedBook, 110)
    }

    @Test
    fun realtimeSnapshotStopsNewFallbackRequests() {
        snapshots.onNext(updatedBook)
        responses.onNext(initialBook)
        scheduler.advanceTimeBy(300, MILLISECONDS)

        service.pollStatus()
        service.updateStatus()
        scheduler.advanceTimeBy(300, MILLISECONDS)
        verify(api).getBoard("FX_BTC_JPY")
        verify(api, times(3)).getChildOrders("FX_BTC_JPY", count = 500)
        assertBook(updatedBook, 110)
    }

    private fun emitChildEvents(vararg productCodes: String) {
        val events = productCodes.map {
            ChildOrderEvent(
                it, "order", "acceptance", "2024-04-15T13:00:00", "EXECUTION", "LIMIT",
                null, null, 1L, "BUY", BigDecimal("100"), 0.5, null, null
            )
        }
        orderEvents.onNext(PrivateEvent(events) { true })
    }

    private fun publishPrice(price: Double) {
        executions.onNext(listOf(Execution(0L, "BUY", price, 1.0, Date(0L), "", "")))
    }

    private fun assertBook(expected: Board, bestAsk: Long) {
        assertEquals(expected, service.boardView.value.board)
        assertEquals(bestAsk, service.buyPrice.value)
    }
}
