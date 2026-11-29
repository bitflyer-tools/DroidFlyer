package com.unhappychoice.droidflyer.infrastructure.bitflyer

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.unhappychoice.droidflyer.infrastructure.bitflyer.model.Execution
import io.reactivex.rxjava3.core.Observable
import io.socket.client.Socket
import org.json.JSONArray

internal const val CRYPTO_CFD_EXECUTIONS_CHANNEL = "lightning_executions_FX_BTC_JPY"

internal class CryptoCfdExecutionFeed(
    private val gson: Gson,
    private val createSocket: () -> Socket = ::newRealtimeSocket
) {
    sealed interface Event {
        data class Executions(val batch: List<Execution>) : Event
        data object Disconnected : Event
    }

    val events: Observable<Event> = Observable.create<Event> { emitter ->
        val socket = createSocket()
        val updates = emitter.serialize()
        socket.on(Socket.EVENT_CONNECT) {
            if (!updates.isDisposed) socket.emit("subscribe", CRYPTO_CFD_EXECUTIONS_CHANNEL)
        }
        socket.on(Socket.EVENT_DISCONNECT) { updates.onNext(Event.Disconnected) }
        socket.on(CRYPTO_CFD_EXECUTIONS_CHANNEL) { payloads ->
            payloads.filterIsInstance<JSONArray>().forEach { payload ->
                if (!updates.isDisposed) {
                    gson.decodeRealtimePayload<List<Execution>>(payload.toString(), executionsType)
                        ?.let { batch -> updates.onNext(Event.Executions(batch)) }
                }
            }
        }
        try {
            socket.connect()
        } finally {
            emitter.setCancellable {
                socket.off()
                socket.disconnect()
            }
        }
    }.share()

    private val executionsType = object : TypeToken<List<Execution>>() {}.type
}
