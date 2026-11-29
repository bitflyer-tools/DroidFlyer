package com.unhappychoice.droidflyer.infrastructure.preference

import android.content.Context
import android.content.SharedPreferences
import com.unhappychoice.droidflyer.domain.service.StopSubmissionGuard
import java.security.MessageDigest
import java.util.WeakHashMap

internal class StopSubmissionPreference(context: Context) {
    private val preferences = context.getSharedPreferences("stop_submissions", Context.MODE_PRIVATE)

    fun forApiKey(apiKey: String): StopSubmissionGuard {
        val key = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val reservation = synchronized(lock) {
            states.getOrPut(preferences) { mutableMapOf() }.getOrPut(key) {
                StopSubmissionGuard.Reservation(preferences.getString(key, null))
            }
        }
        return StopSubmissionGuard(reservation) { id ->
            val previous = preferences.getString(key, null)
            val saved = preferences.edit().putString(key, id).commit()
            if (id == null && !saved) {
                // SharedPreferences updates its in-memory state even when a disk write fails.
                preferences.edit().putString(key, previous).commit()
            }
            saved
        }
    }

    private companion object {
        val lock = Any()
        val states = WeakHashMap<SharedPreferences, MutableMap<String, StopSubmissionGuard.Reservation>>()
    }
}
