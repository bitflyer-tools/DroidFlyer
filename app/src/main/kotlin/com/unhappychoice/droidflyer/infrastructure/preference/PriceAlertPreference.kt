package com.unhappychoice.droidflyer.infrastructure.preference

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.unhappychoice.droidflyer.domain.service.PriceAlert
import com.unhappychoice.droidflyer.domain.service.PriceAlertDirection
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.subjects.BehaviorSubject
import java.util.WeakHashMap

internal class PriceAlertPreference(
    context: Context,
    private val gson: Gson = Gson()
) {
    private val preferences = context.getSharedPreferences("price_alerts", Context.MODE_PRIVATE)
    private val listType = object : TypeToken<List<PriceAlert>>() {}.type

    private val state = synchronized(lock) {
        states.getOrPut(preferences) { AlertState(readPersisted()) }
    }

    val alerts: Observable<List<PriceAlert>> = state.updates

    val snapshot: List<PriceAlert>
        get() = state.current

    fun read(): List<PriceAlert> = snapshot

    fun add(targetPrice: Long, direction: PriceAlertDirection): PriceAlert? = synchronized(lock) {
        if (targetPrice <= 0) return@synchronized null
        val alerts = read()
        if (alerts.size >= MAX_ALERTS) return@synchronized null
        val alert = PriceAlert((alerts.maxOfOrNull { it.id } ?: 0L) + 1, targetPrice, direction)
        write(alerts + alert)
        alert
    }

    fun remove(id: Long) = synchronized(lock) {
        write(read().filterNot { it.id == id })
    }

    private fun readPersisted(): List<PriceAlert> {
        val json = preferences.getString(entryKey, null) ?: return emptyList()
        return try {
            gson.fromJson<List<PriceAlert>>(json, listType) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun write(alerts: List<PriceAlert>) {
        preferences.edit().putString(entryKey, gson.toJson(alerts)).apply()
        state.update(alerts)
    }

    private class AlertState(initial: List<PriceAlert>) {
        private val snapshots = BehaviorSubject.createDefault(initial).toSerialized()
        val updates = snapshots.hide()
        @Volatile
        var current = initial
            private set

        fun update(alerts: List<PriceAlert>) {
            current = alerts
            snapshots.onNext(alerts)
        }
    }

    companion object {
        const val MAX_ALERTS = 10
        private val lock = Any()
        private val states = WeakHashMap<SharedPreferences, AlertState>()
        private const val entryKey = "alerts"
    }
}
