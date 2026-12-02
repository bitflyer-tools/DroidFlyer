package com.unhappychoice.droidflyer.domain.service

import com.unhappychoice.droidflyer.extension.Variable
import com.unhappychoice.droidflyer.extension.androidMainThreadScheduler
import com.unhappychoice.droidflyer.extension.subscribeNext
import com.unhappychoice.droidflyer.extension.subscribeOnIoObserveOnUI
import com.unhappychoice.droidflyer.infrastructure.bitflyer.CryptoCfdExecutionFeed.Event
import com.unhappychoice.droidflyer.infrastructure.bitflyer.PrivateEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.RealtimeClient
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.*
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Maybe
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.kotlin.addTo
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.CompletableSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CurrentStatusService internal constructor(
    val apiClient: APIClientV1,
    marketPrices: Observable<MarketPrice>,
    boardUpdates: Observable<BoardUpdate>,
    orderEvents: Observable<PrivateEvent<List<ChildOrderEvent>>>,
    privateClient: APIClientV1? = apiClient,
    parentEvents: Observable<PrivateEvent<List<ParentOrderEvent>>> = Observable.empty(),
    privateChannelAvailability: Observable<PrivateEvent<Boolean>> = Observable.empty(),
    submissionGuard: StopSubmissionGuard = StopSubmissionGuard.inMemory(),
    private val publicFeedDisconnects: Observable<Unit> = Observable.never(),
    maximumOrderSize: Variable<Double> = Variable(CryptoCfdOrderSize.INDIVIDUAL_MAXIMUM),
    private val isPublicFeedActive: () -> Boolean = { true },
    private val now: () -> Long = System::currentTimeMillis
) {
    constructor(apiClient: APIClientV1, realtimeClient: RealtimeClient, privateClient: APIClientV1?) :
        this(apiClient, realtimeClient, privateClient, StopSubmissionGuard.inMemory())

    internal constructor(
        apiClient: APIClientV1, realtimeClient: RealtimeClient, privateClient: APIClientV1?,
        submissionGuard: StopSubmissionGuard = StopSubmissionGuard.inMemory(),
        maximumOrderSize: Variable<Double> = Variable(CryptoCfdOrderSize.INDIVIDUAL_MAXIMUM)
    ) : this(
        apiClient,
        realtimeClient.executionEvents.marketPrices(),
        boardUpdates(realtimeClient.boardSnapshot, realtimeClient.board),
        realtimeClient.childOrderEvents,
        privateClient,
        realtimeClient.parentOrderEvents,
        realtimeClient.privateChannelAvailability,
        submissionGuard,
        realtimeClient.publicFeedDisconnects,
        maximumOrderSize,
        isPublicFeedActive = realtimeClient::isPublicFeedActive
    )

    internal val privateState = PrivateTradingState(
        privateClient, submissionGuard = submissionGuard, maximumOrderSize = maximumOrderSize
    )

    internal val currentPrice = Variable(MarketPrice(null))
    val buyPrice = Variable(0L)
    val sellPrice = Variable(0L)
    val position = privateState.position
    internal val positionStatus = privateState.positionStatus
    internal val collateralStatus = privateState.collateralStatus
    internal val tradingHeader = observeTradingHeader(
        currentPrice.asObservable(),
        position.asObservable(),
        privateState.collateral.asObservable(),
        scheduler = androidMainThreadScheduler()
    )
    val tradingTotals = tradingHeader.map { it.totals }.distinctUntilChanged()
    internal val boardView = Variable(OrderBookEvent.View(Board(0.0, emptyList(), emptyList())))
    internal val limitGroupingSize = Variable(1L)
    val limitVisible = Variable(true)
    val orders = privateState.orders

    private val restBoards = PublishSubject.create<BoardUpdate>().toSerialized()
    private val bag = CompositeDisposable()
    private var accountChanged = CompletableSubject.create()
    private var appliedGeneration: Long? = null
    @Volatile private var explicitAccountSwitch = 0L
    private var channelAvailability: PrivateEvent<Boolean>? = null
    private val statusRefresh = StatusRefreshCoordinator(::refreshStatus)
    private val activeOrderRefresh = StatusRefreshCoordinator(privateState::refreshActiveOrders)
    private val boardFallback = OrderBookFallback()
    private val boardRefresh = StatusRefreshCoordinator(::refreshBoard)
    private val fundingStatus = AtomicReference(FundingStatus())

    init {
        marketPrices
            .observeMarketPricesOn(androidMainThreadScheduler())
            .subscribeNext { currentPrice.value = it }
            .addTo(bag)

        val realtimeBoards = Observable.merge(boardUpdates, publicFeedDisconnects.map { BoardUpdate.disconnected() })
        val boards = Observable.merge(realtimeBoards, restBoards).concatMap { update ->
            boardFallback.acceptUpdate(update)?.let { Observable.just(it) } ?: Observable.empty()
        }
        observeOrderBook(
            boards, Schedulers.single(), boardFallback::isCurrent,
            limitVisible.asObservable(), limitGroupingSize.asObservable()
        )
            .observeOn(androidMainThreadScheduler())
            .subscribeNext { event ->
                when (event) {
                    is OrderBookEvent.View -> boardView.value = event
                    is OrderBookEvent.Quotes -> {
                        if (buyPrice.value != event.bestAsk) buyPrice.value = event.bestAsk
                        if (sellPrice.value != event.bestBid) sellPrice.value = event.bestBid
                    }
                }
            }
            .addTo(bag)

        val parentUpdates = parentEvents.forTradingProduct(ParentOrderEvent::productCode)
        val childUpdates = orderEvents.forTradingProduct(ChildOrderEvent::productCode)
        Observable.merge<PrivateEvent<*>>(childUpdates, parentUpdates)
            .debounce(1, TimeUnit.SECONDS)
            .subscribeOnIoObserveOnUI()
            .filter { it.isCurrent() }
            .subscribeNext { updateStatus() }
            .addTo(bag)

        val stopOrders = privateState.stopOrders
        parentUpdates
            .observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .doOnNext { stopOrders.onEvents(it.value) }
            .sample(1, TimeUnit.SECONDS)
            .observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .subscribeNext { stopOrders.onParentUpdates() }
            .addTo(bag)

        childUpdates.filter { batch -> batch.value.any(ChildOrderEvent::affectsStopOrderStatus) }
            .observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .doOnNext { stopOrders.onChildEvents(it.value) }
            .sample(1, TimeUnit.SECONDS, true)
            .observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .subscribeNext { stopOrders.onChildUpdates() }
            .addTo(bag)

        privateChannelAvailability.observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .subscribeNext {
                channelAvailability = it
                stopOrders.onPrivateChannelAvailability(it.value)
            }
            .addTo(bag)

        updateStatus()
    }

    fun dispose() {
        bag.dispose()
        statusRefresh.dispose()
        activeOrderRefresh.dispose()
        boardRefresh.dispose()
        privateState.dispose()
    }

    fun updateStatus() = requestRefresh(followUp = true)

    fun pollStatus() = requestRefresh(followUp = false)

    internal fun updateActiveOrders() = activeOrderRefresh.request(followUp = true)

    private fun requestRefresh(followUp: Boolean) {
        statusRefresh.request(followUp)
        activeOrderRefresh.request(followUp)
        if (isPublicFeedActive()) boardRefresh.request(followUp = false)
    }

    internal fun initializeAccount(
        preference: APITokenPreference,
        loadAccount: (APITokenPreference.Snapshot) -> Pair<APIClientV1, StopSubmissionGuard>?
    ) = loadSavedAccount(preference, loadAccount, clearIfUnconfigured = false)

    internal fun applyAccountChange(
        preference: APITokenPreference,
        loadAccount: (APITokenPreference.Snapshot) -> Pair<APIClientV1, StopSubmissionGuard>?
    ) = loadSavedAccount(preference, loadAccount, clearIfUnconfigured = true)

    private fun loadSavedAccount(
        preference: APITokenPreference,
        loadAccount: (APITokenPreference.Snapshot) -> Pair<APIClientV1, StopSubmissionGuard>?,
        clearIfUnconfigured: Boolean
    ) {
        val explicitSwitch = explicitAccountSwitch
        Observable.fromCallable {
            val snapshot = preference.readSnapshot()
            snapshot.generation to loadAccount(snapshot)
        }
            .subscribeOnIoObserveOnUI()
            .subscribeNext { (generation, account) ->
                if (explicitSwitch != explicitAccountSwitch || generation != preference.credentialsGeneration ||
                    generation == appliedGeneration || (account == null && !clearIfUnconfigured)
                ) return@subscribeNext

                appliedGeneration = generation
                replaceAccount(account?.first, account?.second ?: StopSubmissionGuard.inMemory())
            }
            .addTo(bag)
    }

    internal fun switchAccount(client: APIClientV1?, guard: StopSubmissionGuard = StopSubmissionGuard.inMemory()) {
        explicitAccountSwitch++
        appliedGeneration = null
        replaceAccount(client, guard)
    }

    private fun replaceAccount(client: APIClientV1?, guard: StopSubmissionGuard) {
        if (bag.isDisposed) return

        val previous = accountChanged
        accountChanged = CompletableSubject.create()
        privateState.switchAccount(client, guard) {
            channelAvailability?.takeIf { client != null && it.value && it.isCurrent() }?.let {
                privateState.stopOrders.onPrivateChannelAvailability(true)
            }
            // Queue the new account before ending an in-flight refresh.
            updateStatus()
            previous.onComplete()
        }
    }

    internal fun observeFunding(visibility: Observable<Boolean>): Observable<FundingStatus> =
        Observable.defer {
            visibility.distinctUntilChanged()
                .switchMap { visible ->
                    if (visible) visibleFunding() else Observable.empty()
                }
                .startWithItem(unexpiredFundingStatus())
                .distinctUntilChanged()
        }

    private fun visibleFunding(): Observable<FundingStatus> =
        pollFunding()
            .doOnNext(::updateFundingStatus)
            .map { unexpiredFundingStatus() }
            .startWithItem(unexpiredFundingStatus())
            .publish { statuses -> Observable.merge(fundingExpiry(statuses), statuses) }

    private fun fundingExpiry(statuses: Observable<FundingStatus>): Observable<FundingStatus> =
        statuses
            .distinctUntilChanged { previous, next ->
                previous.funding?.settlementMillis == next.funding?.settlementMillis
            }
            .switchMap { status ->
                val settlement = status.funding?.settlementMillis ?: return@switchMap Observable.empty()
                Observable.timer(settlement - now(), TimeUnit.MILLISECONDS, androidMainThreadScheduler())
                    .map { unexpiredFundingStatus() }
            }

    private fun updateFundingStatus(update: FundingStatus) {
        do {
            val previous = fundingStatus.get()
            val next = if (update.funding != null) update else previous.copy(stale = previous.funding != null)
            if (fundingStatus.compareAndSet(previous, next)) return
        } while (true)
    }

    private fun unexpiredFundingStatus(): FundingStatus {
        val status = fundingStatus.get()
        val funding = status.funding
        return if (funding != null && funding.isExpired(now())) status.copy(funding = null) else status
    }

    private fun pollFunding(): Observable<FundingStatus> =
        Observable.defer { apiClient.getFundingRate("FX_BTC_JPY") }
            .firstOrError()
            .map { FundingStatus(it.toNextFunding()) }
            .onErrorReturnItem(FundingStatus())
            .toObservable()
            .subscribeOnIoObserveOnUI()
            .repeatWhen { it.delay(1, TimeUnit.MINUTES) }

    private fun refreshStatus(): Completable = Completable.ambArray(
        accountChanged,
        privateState.refreshPositionsAndCollateral()
    )

    private fun refreshBoard(): Completable =
        Observable.defer {
            val revision = boardFallback.requestRevision() ?: return@defer Observable.empty<BoardUpdate>()
            if (!isPublicFeedActive()) return@defer Observable.empty<BoardUpdate>()
            apiClient.getBoard("FX_BTC_JPY").map { BoardUpdate(it, BoardSource.REST, revision) }
        }
            .subscribeOnIoObserveOnUI()
            .takeUntil(publicFeedDisconnects)
            .publishStatus(restBoards::onNext)
}

private fun <T> Observable<PrivateEvent<List<T>>>.forTradingProduct(
    productCode: (T) -> String
): Observable<PrivateEvent<List<T>>> =
    map { batch ->
        PrivateEvent(batch.value.filter { productCode(it) == "FX_BTC_JPY" }, batch.isCurrent)
    }.filter { it.value.isNotEmpty() }

private fun Observable<Event>.marketPrices(): Observable<MarketPrice> =
    flatMapMaybe { event ->
        when (event) {
            Event.Disconnected -> Maybe.just(MarketPrice(null))
            is Event.Executions -> Maybe.just(latestMarketPrice(event.batch)).filter { it.yen != null }
        }
    }
