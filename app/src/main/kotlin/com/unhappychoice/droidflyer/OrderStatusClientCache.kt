package com.unhappychoice.droidflyer

import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference

internal class OrderStatusClientCache(
    private val preference: APITokenPreference,
    private val createClient: (APITokenPreference.Snapshot) -> APIClientV1?
) {
    @Synchronized
    fun client(): APIClientV1? {
        if (closed) return null
        val cached = entry
        if (cached != null && cached.generation == preference.realtimeGeneration) return cached.client

        entry = null
        val snapshot = preference.readRealtimeSnapshot()
        val client = createClient(snapshot)
        if (snapshot.generation != preference.realtimeGeneration) return null
        entry = Entry(snapshot.generation, client)
        return client
    }

    @Synchronized
    fun close() {
        closed = true
        entry = null
        changes.dispose()
    }

    private var entry: Entry? = null
    private var closed = false
    private val changes = preference.savedCredentialsChanged.subscribe { invalidateStaleEntry() }

    @Synchronized
    private fun invalidateStaleEntry() {
        if (entry?.generation != preference.realtimeGeneration) entry = null
    }

    private data class Entry(val generation: Long, val client: APIClientV1?)
}
