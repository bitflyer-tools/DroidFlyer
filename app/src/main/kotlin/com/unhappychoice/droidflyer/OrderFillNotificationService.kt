package com.unhappychoice.droidflyer

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.unhappychoice.droidflyer.extension.androidMainThreadScheduler
import com.unhappychoice.droidflyer.infrastructure.bitflyer.PrivateEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.RealtimeClient
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.presentation.executionMessage
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import org.kodein.di.direct
import org.kodein.di.instance
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Watches for order outcomes while the account has open Crypto CFD orders. */
class OrderFillNotificationService : Service() {
    private var session: RealtimeSession? = null
    private var orderStatusClient: OrderStatusClient? = null
    private var orderChecks: Disposable? = null
    private var parentAccessWarningShown = false
    private var latestStartId = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action != ACTION_START) {
            stopWatching(startId)
            return START_NOT_STICKY
        }

        createNotificationChannels()
        val app = application as DroidFlyerApplication
        val notifications = app.orderFillNotifications
        // A foreground start must be promoted even if notification access was lost after the request.
        startForeground(SERVICE_NOTIFICATION_ID, monitoringNotification(notifications.subscriptionsReady.value))
        if (!notificationsAllowed(this)) {
            stopWatching(startId)
            return START_NOT_STICKY
        }
        if (orderChecks == null) {
            notifications.running.value = true
            watchOpenOrders(app)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopWatching(latestStartId)
        notifyOutcome(getString(R.string.order_fill_monitoring_runtime_limit))
    }

    override fun onDestroy() {
        clearMonitoring()
        (application as DroidFlyerApplication).orderFillNotifications.running.value = false
        super.onDestroy()
    }

    private fun stopWatching(startId: Int) {
        clearMonitoring()
        // Android keeps the service alive when a newer start is already queued.
        stopSelf(startId)
    }

    private fun clearMonitoring() {
        orderChecks?.dispose()
        orderChecks = null
        orderStatusClient?.close()
        orderStatusClient = null
        session?.close()
        session = null
        parentAccessWarningShown = false
        (application as DroidFlyerApplication).orderFillNotifications.subscriptionsReady.value = false
    }

    private fun watchOpenOrders(app: DroidFlyerApplication) {
        val realtime = sessionFactory(app)
        session = realtime
        val statusClient = OrderStatusClient(app.tokenPreference) { snapshot ->
            app.module.direct.instance<APIClient>().monitoringStatusClient(snapshot)
        }
        orderStatusClient = statusClient
        realtime.notifyOrderOutcomes {
            if (it.productCode == PRODUCT_CODE) {
                notifyOutcome(terminationMessage(it.eventType, it.productCode) ?: executionMessage(it))
            }
        }
        realtime.notifyParentOrderOutcomes {
            if (it.productCode == PRODUCT_CODE) {
                terminationMessage(it.eventType, it.productCode)?.let(::notifyOutcome)
            }
        }

        orderChecks = realtime.privateChannelAvailability
            .startWithItem(PrivateEvent(false) { true })
            .observeOn(androidMainThreadScheduler())
            .filter { it.isCurrent() }
            .distinctUntilChanged { it.value }
            .doOnNext { updateMonitoringStatus(app, it.value) }
            .switchMap { availability ->
                if (availability.value) checkUntilIdle(app, availability, statusClient)
                else waitForConnection()
            }
            .filter { it }
            .take(1)
            .subscribe({ stopWatching(latestStartId) }, { stopWatching(latestStartId) })
        realtime.watchSavedAccount()
    }

    private fun waitForConnection(): Observable<Boolean> {
        val scheduler = androidMainThreadScheduler()
        val timeout = Observable.timer(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS, scheduler)
            .doOnNext { notifyOutcome(getString(R.string.order_fill_monitoring_connection_timeout)) }
            .map { true }
        return Observable.interval(ORDER_CHECK_SECONDS, TimeUnit.SECONDS, scheduler)
            .map { !notificationsAllowed(this) }
            .mergeWith(timeout)
    }

    private fun checkUntilIdle(
        app: DroidFlyerApplication,
        availability: PrivateEvent<Boolean>,
        statusClient: OrderStatusClient
    ): Observable<Boolean> =
        Observable.defer {
            openOrdersCheck?.invoke(app) ?: statusClient.get()?.let(::checkOrderStatus)
                ?: Observable.just(OrderStatus.EMPTY)
        }
            .subscribeOn(Schedulers.io())
            .map { Result.success(it) }
            .onErrorReturn { Result.failure(it) }
            .repeatWhen { completed -> completed.delay(ORDER_CHECK_SECONDS, TimeUnit.SECONDS) }
            .scan(OrderChecks()) { checks, result -> checks.record(result) }
            .skip(1)
            .observeOn(androidMainThreadScheduler())
            .filter { availability.isCurrent() }
            .map { checks ->
                if (checks.parentAccessDenied && !parentAccessWarningShown) {
                    parentAccessWarningShown = true
                    notifyOutcome(getString(R.string.order_fill_monitoring_parent_permission_warning))
                }
                checks.stopMessage?.let { notifyOutcome(getString(it)) }
                checks.stopMessage != null || checks.empty >= 2 || !notificationsAllowed(this)
            }

    internal enum class OrderStatus(val hasActiveOrders: Boolean, val parentAccessDenied: Boolean = false) {
        ACTIVE(true),
        EMPTY(false),
        PARENT_ACCESS_DENIED(true, parentAccessDenied = true),
        PARENT_ACCESS_DENIED_NO_ACTIVE_CHILDREN(false, parentAccessDenied = true)
    }

    private data class OrderChecks(
        val empty: Int = 0,
        val failures: Int = 0,
        val stopMessage: Int? = null,
        val parentAccessDenied: Boolean = false
    ) {
        fun record(result: Result<OrderStatus>): OrderChecks = result.fold(
            onSuccess = { status ->
                OrderChecks(
                    empty = if (status.hasActiveOrders) 0 else empty + 1,
                    parentAccessDenied = status.parentAccessDenied
                )
            },
            onFailure = { error ->
                if (error is IOException || error is TimeoutException) return@fold OrderChecks()
                val message = when {
                    (error as? HttpException)?.code() in listOf(401, 403) ->
                        R.string.order_fill_monitoring_permission_error
                    failures + 1 >= MAX_CONSECUTIVE_FAILURES -> R.string.order_fill_monitoring_check_error
                    else -> null
                }
                OrderChecks(failures = failures + 1, stopMessage = message)
            }
        )
    }

    @SuppressLint("MissingPermission")
    private fun notifyOutcome(message: String) {
        if (!notificationsAllowed(this)) {
            stopWatching(latestStartId)
            return
        }
        val notification = NotificationCompat.Builder(this, FILL_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setContentIntent(openAppIntent())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(this).notify(nextFillNotificationId.incrementAndGet(), notification)
    }

    private fun terminationMessage(eventType: String, productCode: String): String? = when (eventType) {
        "ORDER_FAILED" -> getString(R.string.order_notification_rejected, productCode)
        "CANCEL" -> getString(R.string.order_notification_canceled, productCode)
        else -> null
    }

    private fun updateMonitoringStatus(app: DroidFlyerApplication, ready: Boolean) {
        app.orderFillNotifications.subscriptionsReady.value = ready
        if (notificationsAllowed(this)) {
            getSystemService(NotificationManager::class.java)
                .notify(SERVICE_NOTIFICATION_ID, monitoringNotification(ready))
        }
    }

    private fun monitoringNotification(ready: Boolean): Notification {
        val title = if (ready) R.string.order_fill_service_notification_title else R.string.order_fill_service_connecting
        return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(title))
            .setContentIntent(openAppIntent())
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(FILL_CHANNEL_ID, getString(R.string.order_fill_notification_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
                description = getString(R.string.order_fill_notification_channel_description)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(SERVICE_CHANNEL_ID, getString(R.string.order_fill_service_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        internal const val ACTION_START = "com.unhappychoice.droidflyer.action.START_ORDER_MONITORING"
        private const val ACTION_STOP = "com.unhappychoice.droidflyer.action.STOP_ORDER_MONITORING"
        private const val PRODUCT_CODE = "FX_BTC_JPY"
        private const val ORDER_CHECK_SECONDS = 15L
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val CONNECTION_TIMEOUT_SECONDS = 30L
        private const val FILL_CHANNEL_ID = "order_fills"
        private const val SERVICE_CHANNEL_ID = "order_fill_service"
        private const val SERVICE_NOTIFICATION_ID = 2
        private val nextFillNotificationId = AtomicInteger(SERVICE_NOTIFICATION_ID)

        /** Overridable by tests so they can supply a [RealtimeSession] backed by a fake socket. */
        internal var sessionFactory: (DroidFlyerApplication) -> RealtimeSession = ::defaultSession

        internal var openOrdersCheck: ((DroidFlyerApplication) -> Observable<OrderStatus>)? = null

        private fun defaultSession(application: DroidFlyerApplication): RealtimeSession {
            val client = RealtimeClient(application.module.direct.instance(), application.tokenPreference, publicFeed = false)
            return RealtimeSession(client)
        }

        internal fun checkOrderStatus(api: APIClientV1): Observable<OrderStatus> {
            val parents = api.getParentOrders(productCode = PRODUCT_CODE, orderState = "ACTIVE", count = 1)
                .map { if (it.isEmpty()) OrderStatus.EMPTY else OrderStatus.ACTIVE }
                .onErrorResumeNext { error: Throwable ->
                    if ((error as? HttpException)?.code() == 403) Observable.just(OrderStatus.PARENT_ACCESS_DENIED)
                    else Observable.error(error)
                }
                .subscribeOn(Schedulers.io())
            val children = api.getChildOrders(PRODUCT_CODE, count = 1)
                .map { it.isNotEmpty() }
                .subscribeOn(Schedulers.io())

            return Observable.zip(parents, children) { parentStatus, hasChildren ->
                when {
                    parentStatus.parentAccessDenied && !hasChildren -> OrderStatus.PARENT_ACCESS_DENIED_NO_ACTIVE_CHILDREN
                    hasChildren && !parentStatus.hasActiveOrders -> OrderStatus.ACTIVE
                    else -> parentStatus
                }
            }.timeout(ORDER_CHECK_SECONDS, TimeUnit.SECONDS)
        }

        internal fun notificationsAllowed(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) return false
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            val manager = context.getSystemService(NotificationManager::class.java)
            return listOf(FILL_CHANNEL_ID, SERVICE_CHANNEL_ID).none {
                manager.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, OrderFillNotificationService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, OrderFillNotificationService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
