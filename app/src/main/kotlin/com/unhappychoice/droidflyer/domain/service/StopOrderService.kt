package com.unhappychoice.droidflyer.domain.service

import com.unhappychoice.droidflyer.extension.Variable
import com.unhappychoice.droidflyer.extension.subscribeNext
import com.unhappychoice.droidflyer.extension.toEventInstantNanos
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.CancelParentOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.SendParentOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.StopOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrderEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ParentOrder
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ParentOrderEvent
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.SerialDisposable
import io.reactivex.rxjava3.kotlin.addTo
import io.reactivex.rxjava3.subjects.CompletableSubject
import retrofit2.HttpException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class StopOrderService(
    client: APIClientV1?,
    private val io: Scheduler,
    private val main: Scheduler,
    guard: StopSubmissionGuard = StopSubmissionGuard.inMemory(),
    maximumOrderSize: Variable<Double> = Variable(CryptoCfdOrderSize.INDIVIDUAL_MAXIMUM)
) {
    class SubmissionRejected(cause: HttpException) : RuntimeException("bitFlyer rejected the stop order", cause)

    class ReservationFailed : RuntimeException("Could not reserve the stop order submission")

    val orders = Variable<List<StopOrder>>(emptyList())
    val loadFailed = Variable(false)
    val submitting = Variable(false)
    val reconcilingSubmission = Variable(guard.pending() != null)
    val cancelling = Variable<Set<String>>(emptySet())

    val maximumOrderSize: Double get() = accountMaximumOrderSize.value
    val orderEventsReady: Boolean get() = !privateChannelsUnavailable

    private val accountMaximumOrderSize = maximumOrderSize
    private var account = Account(client, guard)
    private val requests = CompositeDisposable()
    private var enabled = false
    private var activeOrdersVisible = false
    private var activeRefresh: Scan? = null
    private var pendingRefresh: Refresh? = null
    private var recoverOnRefresh = false
    private var privateChannelsUnavailable = true
    private var channelGapOpen = false
    private var channelGapCount = 0
    private val refreshRequest = SerialDisposable().apply { addTo(requests) }
    private val submissionState = SerialDisposable().apply { addTo(requests) }
    private val fallbackRefresh = SerialDisposable().apply { addTo(requests) }
    private val refreshReads = StopOrderFallbackReads(io)
    private val waitingOrUnknown = setOf(StopOrderStatus.WAITING, StopOrderStatus.UNKNOWN)
    private val events = LinkedHashMap<String, ParentOrderEvent>()
    private var childEventEvictionCount = 0L
    private val childEvents = LinkedHashMap<String, ChildEventEvidence>()
    private val childTerminations = LinkedHashMap<String, ChildOrderEvent>()

    init {
        observeSubmissionState(account)
    }

    fun switchAccount(client: APIClientV1?, guard: StopSubmissionGuard = StopSubmissionGuard.inMemory()) {
        val previous = account
        account = Account(client, guard)
        previous.ended.onComplete()
        refreshRequest.set(null)
        fallbackRefresh.set(null)
        activeRefresh = null
        pendingRefresh = null
        recoverOnRefresh = false
        privateChannelsUnavailable = true
        channelGapOpen = false
        channelGapCount = 0
        events.clear()
        childEvents.clear()
        childEventEvictionCount = 0L
        childTerminations.clear()
        observeSubmissionState(account)
        orders.value = emptyList()
        loadFailed.value = false
        if (enabled) refresh(recoverTriggers = true)
    }

    fun dispose() {
        account.ended.onComplete()
        requests.dispose()
    }

    fun confirmation(order: StopOrderRequest): Confirmation = Confirmation(account, order)

    fun confirmSubmissionRecovery(): (() -> Boolean)? {
        val current = account
        val pending = current.guard.pending() ?: return null
        return { recoverSubmission(current, pending) }
    }

    fun submit(confirmation: Confirmation, result: (Result<String>) -> Unit): Boolean {
        val current = account
        if (confirmation.account !== current || !orderEventsReady || submitting.value ||
            reconcilingSubmission.value || requests.isDisposed ||
            !CryptoCfdOrderSize.isValid(confirmation.order.size, maximumOrderSize)
        ) return false
        val client = current.client ?: return false
        val id = UUID.randomUUID().toString()
        submitting.value = true
        activeSubmissions.add(id)
        // Let durable cleanup finish even if the account ends while a write is in progress.
        Observable.defer { submitReserved(current, client, confirmation.order, id) }
            .subscribeOn(io)
            .first(SubmissionOutcome(null))
            .observeOn(io)
            .map { outcome ->
                val response = outcome.result
                if (response != null && (response.isSuccess || response.exceptionOrNull() is SubmissionRejected)) {
                    current.guard.release(id)
                }
                outcome
            }
            .doOnEvent { _, _ -> activeSubmissions.remove(id) }
            .observeOn(main)
            .subscribe({ outcome ->
                finishSubmissionOperation()
                if (current === account && !requests.isDisposed) {
                    outcome.result?.let { response ->
                        result(response)
                        if (current === account && response.exceptionOrNull() !is ReservationFailed) {
                            requestRefresh(Refresh.REGULAR, requiresNewScan = true)
                        }
                    }
                }
            }, { error ->
                finishSubmissionOperation()
                if (current === account && !requests.isDisposed) result(Result.failure(error))
            })
        return true
    }

    fun cancellationConfirmation(order: StopOrder): CancellationConfirmation =
        CancellationConfirmation(account, order.acceptanceId, channelGapCount.takeIf { order.canConfirmRecovery })

    fun cancel(confirmation: CancellationConfirmation, failed: (CancellationFailure) -> Unit) {
        val current = account
        val id = confirmation.acceptanceId
        val order = orders.value.firstOrNull { it.acceptanceId == id }
        val rejection = when {
            confirmation.account !== current -> CancellationFailure.ACCOUNT_CHANGED
            requests.isDisposed || current.client == null || order == null -> CancellationFailure.UNAVAILABLE
            id in cancelling.value -> CancellationFailure.IN_PROGRESS
            !isCancellationEligible(order, confirmation) -> CancellationFailure.INELIGIBLE
            else -> null
        }
        if (rejection != null) return failed(rejection)

        val client = requireNotNull(current.client)
        cancelling.value = cancelling.value + id
        val cancellation = Completable.defer {
            client.cancelParentOrder(CancelParentOrderRequest(id))
        }.subscribeOn(io)
        var verificationSucceeded = false
        verifyCancellation(client, requireNotNull(order), confirmation)
            .doOnComplete { verificationSucceeded = true }
            .andThen(cancellation)
            .observeOn(main)
            .toObservable<Unit>().takeUntil(current.ended.toObservable<Unit>())
            .doFinally { cancelling.value = cancelling.value - id }
            .subscribe({}, {
                if (current === account) {
                    if (!verificationSucceeded) invalidateCancellation(id)
                    if (current !== account) return@subscribe
                    requestRefresh(Refresh.RECOVERY, requiresNewScan = true)
                    val failure = if (it is IneligibleCancellation) {
                        CancellationFailure.INELIGIBLE
                    } else CancellationFailure.REQUEST_FAILED
                    failed(failure)
                }
            }, { if (current === account) requestRefresh(Refresh.REGULAR, requiresNewScan = true) })
            .addTo(requests)
    }

    fun onEvents(batch: List<ParentOrderEvent>) {
        if (account.client == null) return

        val updates = batch.filter { it.productCode == "FX_BTC_JPY" && (it.eventType != "ORDER" || !privateChannelsUnavailable) }
        updates.forEach { event ->
            val id = event.parentOrderAcceptanceId
            val previous = events[id]
            if (previous == null ||
                (event.eventType != "ORDER" && event.eventDate.toEventInstantNanos() >= previous.eventDate.toEventInstantNanos())
            ) {
                events[id] = event
            }
        }
        while (events.size > 200) events.remove(events.keys.first())
        if (updates.isNotEmpty()) orders.value = orders.value.map(::applyEvent)
    }

    fun onChildEvents(batch: List<ChildOrderEvent>) {
        if (account.client == null) return

        val updates = batch.filter {
            it.productCode == "FX_BTC_JPY" && it.affectsStopOrderStatus() &&
                !it.childOrderAcceptanceId.isNullOrBlank()
        }
        updates.forEach { event ->
            val id = event.childOrderAcceptanceId
            childEvents[id] = childEvents[id]?.record(event) ?: ChildEventEvidence(event)
            if (event.terminationStatus() == null) return@forEach
            val previous = childTerminations[id]
            if (previous == null || event.eventDate.toEventInstantNanos() >= previous.eventDate.toEventInstantNanos()) {
                childTerminations[id] = event
            }
        }
        while (childEvents.size > 200) {
            childEvents.remove(childEvents.keys.first())
            childEventEvictionCount++
        }
        while (childTerminations.size > 200) childTerminations.remove(childTerminations.keys.first())
        if (updates.any { it.terminationStatus() != null }) orders.value = orders.value.map(::applyEvent)
    }

    fun onPrivateChannelAvailability(ready: Boolean) {
        if (!ready && channelGapOpen) return
        if (!ready && orderEventsReady) channelGapCount++
        val becameReady = ready && privateChannelsUnavailable
        if ((!ready && !privateChannelsUnavailable) || (ready && channelGapOpen)) {
            events.values.removeAll { it.eventType == "ORDER" }
        }
        privateChannelsUnavailable = !ready
        channelGapOpen = !ready
        if (!enabled || requests.isDisposed) return
        if (becameReady) {
            activeRefresh = null
            pendingRefresh = null
            refreshRequest.set(null)
            requestRefresh(Refresh.RECOVERY)
        } else {
            if (activeRefresh != null) invalidateWaitingOrders()
            requestRefresh(Refresh.RECOVERY, requiresNewScan = true)
        }
    }

    fun onParentUpdates() = requestRealtimeRefresh(Refresh.PARENT)

    fun onChildUpdates() = requestRealtimeRefresh(Refresh.CHILD)

    fun setActiveOrdersVisible(visible: Boolean) {
        if (activeOrdersVisible == visible) return
        activeOrdersVisible = visible
        if (visible) {
            refresh(recoverTriggers = true)
        } else {
            fallbackRefresh.set(null)
            if (activeRefresh?.fallbackOnly == true) {
                activeRefresh = null
                refreshRequest.set(null)
                finishRefresh()
            }
        }
    }

    fun refresh(recoverTriggers: Boolean = false) =
        requestRefresh(if (recoverTriggers) Refresh.RECOVERY else Refresh.REGULAR)

    private fun recoverSubmission(current: Account, pending: String): Boolean {
        if (current !== account || submitting.value || !reconcilingSubmission.value ||
            pending in activeSubmissions || requests.isDisposed
        ) return false
        submitting.value = true
        Single.fromCallable {
            !current.ended.hasComplete() && pending !in activeSubmissions && current.guard.release(pending)
        }.subscribeOn(io).observeOn(main)
            .subscribe({ finishSubmissionOperation() }, { finishSubmissionOperation() })
        return true
    }

    private fun submitReserved(
        current: Account,
        client: APIClientV1,
        order: StopOrderRequest,
        id: String
    ): Observable<SubmissionOutcome> {
        if (current.ended.hasComplete()) return Observable.empty()
        if (!current.guard.reserve(id)) return Observable.just(SubmissionOutcome(Result.failure(ReservationFailed())))
        val dispatchClaimed = AtomicBoolean()
        return Observable.defer {
            if (current.ended.hasComplete() || !dispatchClaimed.compareAndSet(false, true)) Observable.empty()
            else client.sendParentOrder(SendParentOrderRequest(order))
        }.map { response -> requireNotNull(response.parentOrderAcceptanceId?.takeIf(String::isNotBlank)) }
            .map { SubmissionOutcome(Result.success(it)) }
            .onErrorReturn { error ->
                val failure = if (error is HttpException && error.code() in 400..499 && error.code() != 408) {
                    SubmissionRejected(error)
                } else {
                    error
                }
                SubmissionOutcome(Result.failure(failure))
            }
            .takeUntil(current.ended.toObservable<Unit>())
            .switchIfEmpty(Observable.defer<SubmissionOutcome> {
                // Claim cleanup before releasing so a concurrent subscription cannot send afterward.
                if (dispatchClaimed.compareAndSet(false, true)) current.guard.release(id)
                Observable.empty()
            }.subscribeOn(io))
    }

    private fun finishSubmissionOperation() {
        if (requests.isDisposed) return
        updateSubmissionState(account.guard.pending() != null)
        submitting.value = false
    }

    private fun observeSubmissionState(current: Account) {
        updateSubmissionState(current.guard.pending() != null)
        submissionState.set(
            current.guard.hasPendingSubmission.distinctUntilChanged().observeOn(main).subscribeNext { pending ->
                if (current === account) updateSubmissionState(pending)
            }
        )
    }

    private fun updateSubmissionState(pending: Boolean) {
        if (reconcilingSubmission.value != pending) reconcilingSubmission.value = pending
    }

    private fun requestRealtimeRefresh(update: Refresh) {
        if (enabled && orderEventsReady) requestRefresh(update, requiresNewScan = true)
    }

    private fun requestRefresh(
        update: Refresh,
        requiresNewScan: Boolean = false,
        fromFallback: Boolean = false
    ) {
        if (requests.isDisposed) return
        enabled = true
        val running = activeRefresh
        if (running == null) {
            startRefresh(update, fromFallback)
        } else if (!fromFallback && (requiresNewScan || update > running.update)) {
            pendingRefresh = maxOf(pendingRefresh ?: update, update)
        } else if (!fromFallback) {
            running.fallbackOnly = false
        }
    }

    private fun startRefresh(update: Refresh, fromFallback: Boolean) {
        val current = account
        val client = current.client ?: return
        val scan = Scan(update, fromFallback)
        activeRefresh = scan
        fun isCurrentScan() =
            current === account && activeRefresh === scan && !requests.isDisposed

        fallbackRefresh.set(null)
        if (update == Refresh.RECOVERY) invalidateWaitingOrders()
        if (!isCurrentScan()) return
        val recover = recoverOnRefresh || privateChannelsUnavailable || update >= Refresh.CHILD
        val previous = orders.value.associateBy { it.acceptanceId }
        val knownEvents = events.toMap()
        val childEventRevisions = childEvents.mapValues { (_, evidence) -> evidence.revision }
        val verificationEvictionCount = childEventEvictionCount
        val verificationGapCount = channelGapCount.takeIf { orderEventsReady }
        val canConfirmWaitingFromRest = canUseRestWaitingEvidence
        val canOfferRecovery = orderEventsReady && channelGapCount > 0
        val gapAtStart = channelGapCount
        val readyAtStart = orderEventsReady
        fun currentWaitingEvidence(row: StopOrder): StopOrder = when {
            row.acceptanceId in scan.invalidatedCancellations -> withoutCancellationEvidence(row)
            gapAtStart != channelGapCount || readyAtStart != orderEventsReady -> invalidateWaitingOrder(row)
            else -> row
        }

        val failedHistoryStates = mutableSetOf<String>()
        val parents = loadActiveParents(client, reads = refreshReads).filter(::isCryptoCfdStop).toList()
            .flatMapObservable { active ->
                val activeIds = active.map { it.parentOrderAcceptanceId }.toSet()
                val missing = previous.values.filter {
                    it.parent.parentOrderState == "ACTIVE" && it.acceptanceId !in activeIds &&
                        (recover || it.status != StopOrderStatus.WAITING)
                }
                Observable.fromIterable(active.map { it to it.isFullyOutstanding() } +
                    missing.map { it.parent to false })
            }
        val history = loadRecentParents(client, failedHistoryStates).map { it to false }
        val refreshed = LinkedHashMap<String, StopOrder>()
        val request = Observable.just(parents, history).concatMap { source ->
            source.concatMap { (row, activeAndOutstanding) ->
                val cached = refreshed[row.parentOrderAcceptanceId] ?: previous[row.parentOrderAcceptanceId]
                val parentEvent = knownEvents[row.parentOrderAcceptanceId]
                val realtimeEvent = parentEvent?.eventType
                val event = realtimeEvent?.takeUnless { it == "ORDER" } ?: cached?.event
                val parent = row.copy(executedSize = maxOf(row.executedSize, cached?.parent?.executedSize ?: 0.0))
                loadStop(client, parent, cached?.triggerPrice, refreshReads).concatMap { stop ->
                    val restWaitingConfirmed =
                        canConfirmWaitingFromRest && activeAndOutstanding && parent.isFullyOutstanding()
                    val updated = stop.copy(
                        event = event,
                        childTermination = cached?.childTermination,
                        waitingConfirmed = realtimeEvent == "ORDER" || restWaitingConfirmed,
                        restWaitingConfirmed = restWaitingConfirmed
                    )
                    val terminal = row.parentOrderState in terminalOrderStates
                    val verification = cached?.childVerification?.takeIf { terminal }
                    val needsReverification = verification != null ||
                        (terminal && cached?.childVerificationPending == true)
                    when {
                        verification != null && verificationGapCount != null &&
                            verification.channelGapCount == verificationGapCount && verification.parent == row &&
                            verification.parentEvent == parentEvent &&
                            verification.childEventEvictionCount == verificationEvictionCount &&
                            verification.childEventRevision == verification.childAcceptanceId?.let(childEventRevisions::get) ->
                            Observable.just(updated.copy(childVerification = verification))
                        needsReverification || updated.status == StopOrderStatus.TRIGGERED ||
                            updated.isPartiallyExecuted ||
                            (update >= Refresh.CHILD && updated.childTermination != null) ->
                            reconcileMarketChild(
                                client, updated.copy(childVerificationPending = needsReverification), refreshReads
                            ) { childId ->
                                val acceptanceId = childId?.takeIf(String::isNotBlank)
                                    ?: parentEvent?.childOrderAcceptanceId
                                StopChildVerification(
                                    row, parentEvent, acceptanceId, acceptanceId?.let(childEventRevisions::get),
                                    verificationGapCount, verificationEvictionCount
                                ).takeIf { terminal }
                            }
                        parent.parentOrderState == "ACTIVE" &&
                            updated.status in waitingOrUnknown &&
                            (cached?.triggerPrice == null || !cached.triggerVerified || !cached.waitingConfirmed ||
                                recover || !updated.waitingConfirmed) ->
                            reconcileMarketChild(client, updated, refreshReads).map { reconciled ->
                                reconciled.copy(recoveryAvailable = canOfferRecovery && activeAndOutstanding &&
                                    reconciled.parent.isFullyOutstanding())
                            }
                        else -> Observable.just(updated)
                    }
                }
            }
        }.doOnNext { refreshed[it.acceptanceId] = it }
            .subscribeOn(io).observeOn(main)
            .doOnNext { row -> if (isCurrentScan()) publishPacedRow(currentWaitingEvidence(row)) }
            .toList()
        request.doOnSubscribe { refreshRequest.set(it) }.subscribe({ rows ->
            if (isCurrentScan()) {
                val received = rows.associateBy { it.acceptanceId }
                val retained = previous.values.filter {
                    it.acceptanceId !in received && it.parent.parentOrderState in failedHistoryStates
                }
                val latest = received.values + retained
                val historyFailed = failedHistoryStates.isNotEmpty()
                val incomplete = latest.any { it.triggerPrice == null || !it.triggerVerified }
                recoverOnRefresh = incomplete
                orders.value = latest.map { applyEvent(currentWaitingEvidence(it)) }
                if (!isCurrentScan()) return@subscribe
                scheduleFallbackRefresh(incomplete || historyFailed || latest.any { it.childVerificationPending })
                loadFailed.value = incomplete || historyFailed
                if (isCurrentScan()) finishRefresh()
            }
        }, {
            if (isCurrentScan()) {
                recoverOnRefresh = true
                scheduleFallbackRefresh(retry = true)
                invalidateWaitingOrders()
                if (!isCurrentScan()) return@subscribe
                loadFailed.value = true
                if (isCurrentScan()) finishRefresh()
            }
        })
    }

    private fun finishRefresh() {
        activeRefresh = null
        val next = pendingRefresh
        pendingRefresh = null
        if (next != null) requestRefresh(next)
    }

    private fun scheduleFallbackRefresh(retry: Boolean) {
        if (activeOrdersVisible && (privateChannelsUnavailable || retry)) {
            fallbackRefresh.set(
                Observable.timer(30, TimeUnit.SECONDS, io)
                    .observeOn(main)
                    .subscribeNext {
                        if (activeOrdersVisible) {
                            val update = if (privateChannelsUnavailable) Refresh.REGULAR else Refresh.CHILD
                            requestRefresh(update, fromFallback = true)
                        }
                    }
            )
        }
    }

    private fun publishPacedRow(row: StopOrder) {
        val updated = applyEvent(row)
        val existing = orders.value
        orders.value = if (existing.any { it.acceptanceId == row.acceptanceId }) {
            existing.map { if (it.acceptanceId == row.acceptanceId) updated else it }
        } else {
            existing + updated
        }
    }

    private fun invalidateCancellation(acceptanceId: String) {
        activeRefresh?.invalidatedCancellations?.add(acceptanceId)
        orders.value = orders.value.map {
            if (it.acceptanceId == acceptanceId) withoutCancellationEvidence(it) else it
        }
    }

    private fun withoutCancellationEvidence(order: StopOrder): StopOrder =
        order.copy(triggerVerified = false, restWaitingConfirmed = false, recoveryAvailable = false)

    private fun invalidateWaitingOrders() {
        orders.value = orders.value.map(::invalidateWaitingOrder)
    }

    private fun invalidateWaitingOrder(order: StopOrder): StopOrder =
        order.copy(
            triggerVerified = order.triggerVerified && order.status != StopOrderStatus.WAITING,
            restWaitingConfirmed = false,
            recoveryAvailable = false
        )

    private fun loadActiveParents(
        client: APIClientV1,
        before: Long? = null,
        reads: StopOrderFallbackReads? = null
    ): Observable<ParentOrder> {
        val pageSize = 100
        return stopOrderRead(reads) { client.getParentOrders(orderState = "ACTIVE", count = pageSize, before = before) }
            .concatMap { page ->
                val rows = Observable.fromIterable(page)
                if (page.size < pageSize) return@concatMap rows
                val next = page.minOf { it.id }
                check(next > 0 && (before == null || next < before)) {
                    "Active parent order cursor did not advance"
                }
                rows.concatWith(Observable.defer { loadActiveParents(client, next, reads) })
            }
    }

    private fun loadRecentParents(
        client: APIClientV1,
        failedStates: MutableSet<String>
    ): Observable<ParentOrder> {
        val unfilteredStates = setOf("EXPIRED", "REJECTED")
        fun read(state: String?) = refreshReads.read { client.getParentOrders(orderState = state) }
            .onErrorReturn {
                failedStates.addAll(state?.let(::setOf) ?: unfilteredStates)
                emptyList()
            }
            .flatMapIterable { it }

        val expiredOrRejected = read(null).filter { it.parentOrderState in unfilteredStates }
        return Observable.concat(read("COMPLETED"), read("CANCELED"), expiredOrRejected)
            .filter(::isCryptoCfdStop)
            .toList()
            .flatMapObservable { rows -> Observable.fromIterable(rows.sortedByDescending { it.id }.take(10)) }
    }

    // The child list can omit unfilled terminal orders whose events were missed.
    private val canUseRestWaitingEvidence get() = orderEventsReady && channelGapCount == 0

    private fun applyEvent(order: StopOrder): StopOrder {
        val event = events[order.acceptanceId]
        val childTermination = event?.childOrderAcceptanceId?.let(childTerminations::get)?.terminationStatus()
        return order.copy(
            event = event?.eventType?.takeUnless { it == "ORDER" } ?: order.event,
            waitingConfirmed = event?.eventType == "ORDER" || (canUseRestWaitingEvidence && order.restWaitingConfirmed),
            childTermination = childTermination ?: order.childTermination
        )
    }

    private fun ParentOrder.isFullyOutstanding(): Boolean =
        parentOrderState == "ACTIVE" && size > 0 && outstandingSize == size &&
            executedSize == 0.0 && cancelSize == 0.0

    private fun ChildOrderEvent.terminationStatus(): StopOrderStatus? = when (eventType) {
        "CANCEL" -> StopOrderStatus.CANCELED
        "EXPIRE" -> StopOrderStatus.EXPIRED
        "ORDER_FAILED" -> StopOrderStatus.REJECTED
        else -> null
    }

    private fun isCancellationEligible(order: StopOrder, confirmation: CancellationConfirmation): Boolean =
        if (confirmation.recoveryGap == null) order.canCancel
        else orderEventsReady && confirmation.recoveryGap == channelGapCount &&
            (order.canCancel || order.canConfirmRecovery)

    private fun verifyCancellation(
        client: APIClientV1,
        order: StopOrder,
        confirmation: CancellationConfirmation
    ): Completable =
        loadActiveParents(client)
            .filter { it.parentOrderAcceptanceId == order.acceptanceId && isCryptoCfdStop(it) }
            .take(1)
            .filter { it.isFullyOutstanding() }
            .concatMap { parent ->
                reconcileMarketChild(client, order.copy(parent = parent, restWaitingConfirmed = true))
            }
            .subscribeOn(io).observeOn(main)
            .map { verified ->
                isCancellationEligible(applyEvent(verified), confirmation) && orders.value.any {
                    it.acceptanceId == order.acceptanceId && isCancellationEligible(it, confirmation)
                }
            }
            .first(false)
            .flatMapCompletable { eligible ->
                if (eligible) Completable.complete() else Completable.error(IneligibleCancellation())
            }

    private class Scan(val update: Refresh, var fallbackOnly: Boolean) {
        val invalidatedCancellations = mutableSetOf<String>()
    }

    private data class ChildEventEvidence(
        val latestEvent: ChildOrderEvent,
        val lastExecution: ChildOrderEvent? = latestEvent.takeIf { it.isExecution() },
        val revision: Long = 1
    ) {
        fun record(event: ChildOrderEvent): ChildEventEvidence = when {
            event == latestEvent -> this
            event.isAtLeastAsRecentAs(latestEvent) ->
                ChildEventEvidence(event, event.takeIf { it.isExecution() } ?: lastExecution, revision + 1)
            event.isExecution() && event != lastExecution ->
                copy(lastExecution = event, revision = revision + 1)
            else -> this
        }

        private fun ChildOrderEvent.isAtLeastAsRecentAs(previous: ChildOrderEvent): Boolean {
            val dateOrder = eventDate.toEventInstantNanos().compareTo(previous.eventDate.toEventInstantNanos())
            if (dateOrder != 0) return dateOrder > 0
            return !isExecution() || !previous.isExecution() || compareValues(execId, previous.execId) >= 0
        }
    }

    private enum class Refresh { REGULAR, PARENT, CHILD, RECOVERY }

    private class IneligibleCancellation : RuntimeException()

    private fun reconcileMarketChild(
        client: APIClientV1,
        stop: StopOrder,
        reads: StopOrderFallbackReads? = null,
        verification: (String?) -> StopChildVerification? = { null }
    ): Observable<StopOrder> =
        stopOrderRead(reads) { client.getParentChildOrders(stop.parent.parentOrderId) }
            .map { children ->
                val marketOrder = children.firstOrNull { it.childOrderType == "MARKET" }
                val childVerification = marketOrder?.let { verification(it.childOrderAcceptanceId) }
                val childIsTerminal = marketOrder?.childOrderState in terminalOrderStates
                if (marketOrder == null) stop else stop.copy(
                    parent = stop.parent.copy(executedSize = maxOf(stop.parent.executedSize, marketOrder.executedSize)),
                    event = stop.event ?: "TRIGGER",
                    childVerification = childVerification.takeIf { childIsTerminal },
                    childVerificationPending = childVerification != null && !childIsTerminal,
                    childTermination = when (marketOrder.childOrderState) {
                        "CANCELED" -> StopOrderStatus.CANCELED
                        "EXPIRED" -> StopOrderStatus.EXPIRED
                        "REJECTED" -> StopOrderStatus.REJECTED
                        else -> stop.childTermination
                    }
                )
            }
            .onErrorReturnItem(stop.copy(triggerVerified = false))

    private fun loadStop(
        client: APIClientV1,
        order: ParentOrder,
        cachedPrice: Long?,
        reads: StopOrderFallbackReads
    ): Observable<StopOrder> {
        if (cachedPrice != null) return Observable.just(StopOrder(order, cachedPrice))
        return reads.read { client.getParentOrder(order.parentOrderId) }.flatMap { details ->
            val parameter = details.parameters.singleOrNull()
            if (details.orderMethod == "SIMPLE" && parameter?.conditionType == "STOP" &&
                parameter.productCode == "FX_BTC_JPY") {
                Observable.just(StopOrder(order, parameter.triggerPrice.takeIf { it > 0 }))
            } else {
                Observable.empty()
            }
        }.onErrorReturn { StopOrder(order, null) }
    }

    private fun <T : Any> stopOrderRead(
        reads: StopOrderFallbackReads?,
        request: () -> Observable<T>
    ): Observable<T> = reads?.read(request) ?: Observable.defer { request() }

    private fun isCryptoCfdStop(order: ParentOrder) =
        order.productCode == "FX_BTC_JPY" && order.parentOrderType == "STOP"

    enum class CancellationFailure { ACCOUNT_CHANGED, UNAVAILABLE, IN_PROGRESS, INELIGIBLE, REQUEST_FAILED }

    class CancellationConfirmation internal constructor(
        internal val account: Account,
        val acceptanceId: String,
        internal val recoveryGap: Int?
    )

    class Confirmation internal constructor(internal val account: Account, val order: StopOrderRequest)

    private data class SubmissionOutcome(val result: Result<String>?)

    class Account(val client: APIClientV1?, val guard: StopSubmissionGuard) {
        val ended = CompletableSubject.create()
    }

    private companion object {
        val terminalOrderStates = setOf("COMPLETED", "CANCELED", "EXPIRED", "REJECTED")
        val activeSubmissions = ConcurrentHashMap.newKeySet<String>()
    }
}
