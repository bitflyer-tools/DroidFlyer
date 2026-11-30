# DroidFlyer architecture

DroidFlyer is a Kotlin Android app in the `app` Gradle module. See the
[contributing guide](../CONTRIBUTING.md) for development setup and test commands.

## App structure

- [MainActivity](../app/src/main/kotlin/com/unhappychoice/droidflyer/MainActivity.kt)
  uses Flow to navigate among Chart, Order, and Settings. It creates the
  [realtime session](../app/src/main/kotlin/com/unhappychoice/droidflyer/RealtimeSession.kt)
  for execution notifications and closes it when the activity is destroyed.
- The Kodein [activity module](../app/src/main/kotlin/com/unhappychoice/droidflyer/di/ActivityModule.kt)
  wires presenters to services and clients. Screens choose XML layouts, views
  bind widgets and observe state, and presenters handle interactions.
- [CurrentStatusService](../app/src/main/kotlin/com/unhappychoice/droidflyer/domain/service/CurrentStatusService.kt)
  maintains shared trading state for the order screen.
  [PrivateTradingState](../app/src/main/kotlin/com/unhappychoice/droidflyer/domain/service/PrivateTradingState.kt)
  tracks account-specific orders, positions, and balance.
- [APIClient](../app/src/main/kotlin/com/unhappychoice/droidflyer/infrastructure/bitflyer/http/APIClient.kt)
  builds the Retrofit REST client and signs private requests.
  [RealtimeClient](../app/src/main/kotlin/com/unhappychoice/droidflyer/infrastructure/bitflyer/RealtimeClient.kt)
  exposes Socket.IO market and order events as RxJava streams.

## Trace an order book update

1. Start in `CurrentStatusService`. It combines Crypto CFD snapshots and
   deltas from `RealtimeClient` with REST snapshots. REST fallback is
   enabled at startup and after each disconnect until a realtime snapshot
   arrives.
   [OrderBook.kt](../app/src/main/kotlin/com/unhappychoice/droidflyer/domain/service/OrderBook.kt)
   discards deltas until a REST or realtime snapshot initializes the
   book. A realtime snapshot replaces the book and makes pending REST
   snapshots obsolete. A disconnect clears the book.
2. [LimitOrderView](../app/src/main/kotlin/com/unhappychoice/droidflyer/presentation/view/LimitOrderView.kt)
   observes the shared book and the presenter's price grouping size. The
   service continues to update best bid and ask prices while the Limit tab
   is hidden. It samples ordinary book updates for display every 300 ms
   while the tab is visible. It publishes the current book immediately
   when the Limit tab becomes visible again and publishes the cleared
   book immediately if the connection drops while the tab is visible.
   The view uses those snapshots to pass grouped ask and bid rows to the
   adapters.
3. Read [BoardUpdatesTest](../app/src/test/kotlin/com/unhappychoice/droidflyer/domain/service/BoardUpdatesTest.kt)
   and [OrderBookVisibilityTest](../app/src/test/kotlin/com/unhappychoice/droidflyer/domain/service/OrderBookVisibilityTest.kt)
   for examples of book updates and visibility behavior. See
   [LimitOrderRowsTest](../app/src/test/kotlin/com/unhappychoice/droidflyer/presentation/view/LimitOrderRowsTest.kt)
   for examples of price grouping.
