package com.unhappychoice.droidflyer.infrastructure.preference

import android.content.Context
import android.content.SharedPreferences
import com.unhappychoice.droidflyer.domain.service.StopSubmissionGuard
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.Subject
import java.security.MessageDigest
import java.util.WeakHashMap

internal class StopSubmissionPreference(context: Context) {
    private val preferences = context.getSharedPreferences("stop_submissions", Context.MODE_PRIVATE)

    fun forApiKey(apiKey: String): StopSubmissionGuard {
        val key = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val changes = synchronized(states) {
            states.getOrPut(preferences) { mutableMapOf() }.getOrPut(key) {
                BehaviorSubject.createDefault(preferences.getString(key, null) != null).toSerialized()
            }
        }
        return object : StopSubmissionGuard {
            override val hasPendingSubmission = changes.hide()

            // Keep reads independent of the lock held during disk writes.
            override fun pending(): String? = preferences.getString(key, null)

            override fun reserve(id: String): Boolean = synchronized(lock) {
                if (pending() != null) return@synchronized false
                val saved = preferences.edit().putString(key, id).commit()
                changes.onNext(pending() != null)
                saved
            }

            override fun release(id: String): Boolean = synchronized(lock) {
                if (pending() != id) return@synchronized false
                if (preferences.edit().remove(key).commit()) {
                    changes.onNext(false)
                    return@synchronized true
                }
                // SharedPreferences updates its in-memory state even when a disk write fails.
                preferences.edit().putString(key, id).commit()
                false
            }
        }
    }

    private companion object {
        val lock = Any()
        val states = WeakHashMap<SharedPreferences, MutableMap<String, Subject<Boolean>>>()
    }
}
