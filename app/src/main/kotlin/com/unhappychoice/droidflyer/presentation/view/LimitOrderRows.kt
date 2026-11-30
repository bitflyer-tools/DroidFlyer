package com.unhappychoice.droidflyer.presentation.view

import com.unhappychoice.droidflyer.domain.service.ORDER_BOOK_DISPLAY_DEPTH
import com.unhappychoice.droidflyer.domain.service.OrderBookEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrder
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Order
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.schedulers.Schedulers

internal data class LimitOrderRows(val asks: List<Order>, val bids: List<Order>, val groupingSize: Long)

/** Expects order-book snapshots with ascending asks and descending bids. */
internal fun observeLimitOrderRows(
    selected: Observable<Boolean>,
    boards: Observable<OrderBookEvent.View>,
    orders: Observable<List<ChildOrder>>,
    renderScheduler: Scheduler,
    preparationScheduler: Scheduler = Schedulers.computation()
): Observable<Pair<LimitOrderRows, List<ChildOrder>>> = selected.distinctUntilChanged().switchMap { isSelected ->
    if (!isSelected) return@switchMap Observable.empty()
    Observable.combineLatest(
        prepareLimitOrderRows(boards, preparationScheduler),
        orders
    ) { rows, activeOrders -> rows to activeOrders }
        .observeOn(renderScheduler)
}

private fun prepareLimitOrderRows(
    boards: Observable<OrderBookEvent.View>,
    scheduler: Scheduler
): Observable<LimitOrderRows> =
    boards.observeOn(scheduler)
        .map { (board, size) ->
            LimitOrderRows(
                asks = board.asks.groupVisibleLevels { it.ceiledPrice(size) },
                bids = board.bids.groupVisibleLevels { it.flooredPrice(size) },
                groupingSize = size
            )
        }

private inline fun List<Order>.groupVisibleLevels(bucketPrice: (Order) -> Long): List<Order> {
    val levels = iterator()
    if (!levels.hasNext()) return emptyList()

    val first = levels.next()
    val rows = ArrayList<Order>(ORDER_BOOK_DISPLAY_DEPTH)
    var price = bucketPrice(first)
    var quantity = 0.0 + first.size
    while (levels.hasNext()) {
        val level = levels.next()
        val nextPrice = bucketPrice(level)
        if (nextPrice != price) {
            rows.add(Order(price, quantity))
            if (rows.size == ORDER_BOOK_DISPLAY_DEPTH) return rows
            price = nextPrice
            quantity = 0.0
        }
        quantity += level.size
    }
    rows.add(Order(price, quantity))
    return rows
}
