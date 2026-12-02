# Using DroidFlyer

DroidFlyer displays and trades bitFlyer Crypto CFD (BTC-CFD/JPY, product
code `FX_BTC_JPY`). Follow the [quick start](../README.md#quick-start) to
connect a bitFlyer account. You can open **Chart** or view the order book
under **Order** → **Limit** before connecting an account.

## Screens and controls

- **Chart** displays recent Crypto CFD trades as 1-minute or 5-minute candlesticks
  in JPY. Select a candle to see its time range and open, high, low, and close
  prices. The oldest candle may be incomplete.
- **Order** → **Market** submits a buy or sell market order. **Clear all
  positions** reads your open positions and submits a closing market order.
  The app checks how much each order filled by its acceptance ID, then
  refreshes your position. A single confirmation can submit additional
  market orders if a position exceeds the per-order cap or an order fills
  only partially, provided the remaining position is large enough to place
  another order. For example, a 12 BTC-CFD long can close with a 10 BTC-CFD
  sell followed by a 2 BTC-CFD sell if both orders fill in full.
  **Limit** shows the live order book and lets you select a price level for
  a limit order. Use **Grouping** to change how the book combines price levels.
- **Order** → **Stop** is unavailable in v2.2.0 and requires a
  [build from source](../README.md#installation). To place a Crypto CFD stop
  order, choose Buy or Sell, a quantity, and a trigger price, then review and
  submit. When the trigger price is reached, bitFlyer submits a market order;
  the execution price may differ from the trigger price. To review or cancel
  stop orders, enable **Receive order events**. See the
  [Stop orders troubleshooting guide](troubleshooting.md#stop-orders) for
  help with order events.
- **Order** → **Orders** → **Active** lists active child orders and stop
  orders waiting to trigger, and lets you cancel them. Look in **Active**
  for recent stop-order outcomes too, including stops marked **Canceled**.
  For your account's execution history, open **Fills**. Tap **Refresh** to
  reload recent executions or **Load older fills** to see earlier executions.

## Account settings

Enter your **API key** and **API secret** under **Setting**. Tap **Apply**
to verify and save the credentials. The app limits market, limit, and stop
order quantities to 10 BTC-CFD under individual account limits. Enable
**Use corporate Crypto CFD account limits** to raise that maximum to
40 BTC-CFD. This setting is saved when toggled and does not change your
account type at bitFlyer.

## Order fill notifications

With an account linked and an open Crypto CFD order, open **Setting** and tap
**Start order monitoring**. On Android 13 and later, DroidFlyer requests notification
permission when you first link your account. If Android notifications are disabled, tap
**Enable order notifications** first. If Android does not show a permission prompt,
tap **Open notification settings** and allow notifications for DroidFlyer. Return to
**Setting** and tap **Start order monitoring**. DroidFlyer posts system notifications for fills,
rejections, and cancellations received while monitoring, including when the app is
in the background or the screen is off.

Tap **Stop order monitoring** in **Setting** to disconnect. DroidFlyer checks for
active child and parent orders once the realtime subscriptions are ready and then
approximately every 15 seconds. Two consecutive checks with no active orders end
monitoring. If the API key cannot view parent orders, DroidFlyer posts a warning
once per monitoring session and stops after two consecutive checks find no active
child orders. Monitoring also ends if notification access is lost, the account is
unlinked, or the app cannot verify active orders or establish the realtime subscriptions.
The realtime connection and order checks use extra battery and data.

Android 15 and later also limit background monitoring to six hours in a 24-hour
period. DroidFlyer posts a notification when monitoring stops at this limit. Bring
DroidFlyer to the foreground to reset the allowance and start monitoring again
in **Setting**. Notifications cover events received during monitoring.
See [Android's foreground service time limits](https://developer.android.com/develop/background-work/services/fgs/timeout)
and [FAQ and troubleshooting](troubleshooting.md#order-fill-notifications).

## Price alerts

Under **Setting** → **Price Alerts**, enter a target price in JPY, choose
**Above** or **Below**, and tap **Add alert** to watch the Crypto CFD
(BTC-CFD/JPY) market price. You can have up to 10 alerts at a time.

An alert posts a system notification when the market crosses the target
price and is then removed automatically. If DroidFlyer or the Price
Alerts notification channel is blocked, the alert stays saved and can
notify you on a later crossing after notifications are enabled. Open
DroidFlyer to resume monitoring saved alerts after the app has been
stopped. While the foreground service is running, monitoring continues
in the background with the screen off.

## Private REST API permissions

Enable the permissions for the features you use on your bitFlyer API key.
The stop-order permissions apply to a [build from source](../README.md#installation)
with the **Stop** tab. The endpoint paths identify the corresponding operations
in the bitFlyer Lightning API.

| Feature | Endpoint |
| --- | --- |
| Verify credentials when tapping **Apply** | `GET /v1/me/getbalance` |
| Show collateral | `GET /v1/me/getcollateral` |
| Show open positions | `GET /v1/me/getpositions` |
| List active orders | `GET /v1/me/getchildorders` |
| Monitor order fills | `GET /v1/me/getchildorders`; enable `GET /v1/me/getparentorders` to monitor orders waiting to trigger |
| List fills | `GET /v1/me/getexecutions` |
| Submit a market or limit order | `POST /v1/me/sendchildorder` |
| Cancel an active order | `POST /v1/me/cancelchildorder` |
| Clear all positions | `GET /v1/me/getpositions`, `POST /v1/me/sendchildorder`, `GET /v1/me/getchildorders` |
| Submit or track a stop order | `POST /v1/me/sendparentorder`, `GET /v1/me/getparentorders`, `GET /v1/me/getparentorder`, `GET /v1/me/getchildorders` |
| Cancel a stop order | `GET /v1/me/getparentorders`, `GET /v1/me/getchildorders`, `POST /v1/me/cancelparentorder` |

Before sending a cancellation request, DroidFlyer reads active parent orders and
checks for a triggered child order to verify that the stop order is still waiting
to trigger.

Stop orders and order monitoring also need the **Receive order events** permission,
enabled separately from the REST permissions above, to receive updates over
bitFlyer's private realtime channels.

See [FAQ and troubleshooting](troubleshooting.md) for what each in-app error message means and how to fix it.
