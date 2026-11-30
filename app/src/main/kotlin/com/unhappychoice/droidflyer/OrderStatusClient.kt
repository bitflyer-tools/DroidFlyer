package com.unhappychoice.droidflyer

import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClientV1
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference

internal class OrderStatusClient(
    private val preference: APITokenPreference,
    private val createClient: (APITokenPreference.Snapshot) -> APIClientV1?
) {
    private var cached: Entry? = null
    private var closed = false
    private val changes = preference.savedCredentialsChanged.subscribe { discardStaleClient() }

    @Synchronized
    fun get(): APIClientV1? {
        if (closed) return null
        discardStaleClient()
        cached?.let { return it.client }
        // Monitor the same saved-account generation as the realtime connection, including direct saves.
        val snapshot = preference.readRealtimeSnapshot()
        // Unavailable credentials can be a transient decryption failure.
        val client = createClient(snapshot) ?: return null
        if (snapshot.generation != preference.realtimeGeneration) return null
        cached = Entry(snapshot.generation, client)
        return client
    }

    @Synchronized
    fun close() {
        closed = true
        cached = null
        changes.dispose()
    }

    @Synchronized
    private fun discardStaleClient() {
        if (cached?.generation != preference.realtimeGeneration) cached = null
    }

    private data class Entry(val generation: Long, val client: APIClientV1)
}
