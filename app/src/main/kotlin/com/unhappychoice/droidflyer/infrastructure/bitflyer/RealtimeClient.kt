package com.unhappychoice.droidflyer.infrastructure.bitflyer

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Board
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ChildOrderEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Execution
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.ParentOrderEvent
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.CompletableSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import io.socket.client.IO
import io.socket.client.Socket
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Type

/** A realtime connection owned by a single activity session. */
class RealtimeClient internal constructor(
    val gson: Gson,
    val preference: APITokenPreference,
    private val socket: Socket,
    private val publicFeed: Boolean = true,
    executionFeed: CryptoCfdExecutionFeed? = null,
    private val createPrivateSocket: () -> Socket
) {
    constructor(gson: Gson, preference: APITokenPreference) : this(gson, preference, CryptoCfdExecutionFeed(gson))

    internal constructor(gson: Gson, preference: APITokenPreference, executionFeed: CryptoCfdExecutionFeed) :
        this(gson, preference, newRealtimeSocket(), executionFeed = executionFeed, createPrivateSocket = ::newRealtimeSocket)

    internal constructor(gson: Gson, preference: APITokenPreference, publicFeed: Boolean) : this(
        gson,
        preference,
        newRealtimeSocket(),
        publicFeed,
        createPrivateSocket = ::newRealtimeSocket
    )

    val board: PublishSubject<Board> = PublishSubject.create<Board>()
    val boardSnapshot: PublishSubject<Board> = PublishSubject.create<Board>()
    private val closed = CompletableSubject.create()
    internal val executionEvents = executionFeed?.events?.takeUntil(closed.toObservable<Unit>()) ?: Observable.empty()
    val executions: Observable<List<Execution>> =
        executionEvents.ofType(CryptoCfdExecutionFeed.Event.Executions::class.java).map { it.batch }
    private val childEvents = PublishSubject.create<PrivateEvent<List<ChildOrderEvent>>>()
    private val parentEvents = PublishSubject.create<PrivateEvent<List<ParentOrderEvent>>>()
    internal val childOrderEvents = childEvents.hide()
    internal val parentOrderEvents = parentEvents.hide()

    private val availability = BehaviorSubject.create<PrivateEvent<Boolean>>()
    internal val privateChannelAvailability = availability.hide()
    private val publicDisconnects = PublishSubject.create<Unit>().toSerialized()
    internal val publicFeedDisconnects = publicDisconnects.hide()

    private val publicChannels = listOf(
        "lightning_board_FX_BTC_JPY",
        "lightning_board_snapshot_FX_BTC_JPY"
    )
    private val authenticationWorker = Schedulers.io().createWorker()
    private val credentialLock = Any()
    private val accountLock = Any()
    private var account: PrivateRealtimeConnection? = null
    @Volatile private var disconnected = false

    init {
        socket.on(Socket.EVENT_CONNECT) {
            publicChannels.forEach { channel -> socket.emit("subscribe", channel) }
        }
        publicChannels.forEach { channel ->
            socket.on(channel) { events -> events.forEach { publishEvent(channel, it) } }
        }
        socket.on(Socket.EVENT_DISCONNECT) {
            synchronized(accountLock) {
                if (!disconnected) publicDisconnects.onNext(Unit)
            }
        }
        if (publicFeed) {
            socket.connect()
            authenticationWorker.schedule {
                synchronized(credentialLock) {
                    val needsAccount = synchronized(accountLock) { !disconnected && account == null }
                    if (needsAccount) connectSavedAccount()
                }
            }
        }
    }

    internal fun updateAccount(save: () -> Unit) = synchronized(credentialLock) {
        save()
        if (!disconnected) connectSavedAccount()
    }

    internal fun refreshSavedAccount(): APICredentials = synchronized(credentialLock) {
        val (credentials, generation) = preference.readRealtimeSnapshot()
        synchronized(accountLock) {
            if (!disconnected && account?.matches(credentials, generation) != true) connectAccount(credentials, generation)
        }
        credentials
    }

    fun disconnect(): Unit = synchronized(accountLock) {
        if (disconnected) return@synchronized
        disconnected = true
        authenticationWorker.dispose()
        publicDisconnects.onNext(Unit)
        closed.onComplete()
        closeAccount()
        socket.off()
        socket.disconnect()
    }

    private fun connectSavedAccount() {
        val (credentials, generation) = preference.readRealtimeSnapshot()
        synchronized(accountLock) {
            if (!disconnected) connectAccount(credentials, generation)
        }
    }

    private fun connectAccount(credentials: APICredentials, generation: Long) {
        if (account?.canReuse(credentials, generation) == true) return

        closeAccount()
        if (!credentials.isConfigured) return
        // Private channel messages carry no account identity, so each account needs its own socket.
        val connection = PrivateRealtimeConnection(gson, credentials, generation, createPrivateSocket(), accountLock) {
            preference.realtimeGeneration == generation
        }
        account = connection
        connection.connect(childEvents::onNext, parentEvents::onNext, availability::onNext)
    }

    private fun closeAccount() {
        account?.close()
        account = null
    }

    private fun publishEvent(channel: String, event: Any?): Unit = synchronized(accountLock) {
        if (disconnected) return@synchronized
        when (event) {
            is JSONObject -> publish(channel, event.toString())
            is JSONArray -> publish(channel, event.toString())
            else -> Unit
        }
    }

    private fun publish(channel: String, body: String) {
        when (channel) {
            "lightning_board_FX_BTC_JPY" ->
                decodeAndPublish(body, Board::class.java, board)
            "lightning_board_snapshot_FX_BTC_JPY" ->
                decodeAndPublish(body, Board::class.java, boardSnapshot)
        }
    }

    private fun <T : Any> decodeAndPublish(body: String, type: Type, subject: PublishSubject<T>) {
        gson.decodeRealtimePayload<T>(body, type)?.let(subject::onNext)
    }
}

internal fun newRealtimeSocket(): Socket = IO.socket("https://io.lightstream.bitflyer.com", IO.Options().apply {
    transports = arrayOf("websocket")
    forceNew = true
})

internal fun <T : Any> Gson.decodeRealtimePayload(body: String, type: Type): T? = try {
    fromJson<T>(body, type)
} catch (_: JsonParseException) {
    null
}
