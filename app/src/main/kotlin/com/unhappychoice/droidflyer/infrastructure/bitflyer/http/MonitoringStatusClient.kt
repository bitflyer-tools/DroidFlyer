package com.unhappychoice.droidflyer.infrastructure.bitflyer.http

internal class MonitoringStatusClient(private val api: APIClient) {
    private val preference = api.preference
    private var cached: CachedClient? = null
    private var closed = false
    private val changes = preference.savedCredentialsChanged.subscribe { invalidate() }

    @Synchronized
    fun get(): APIClientV1? {
        if (closed) return null
        cached?.takeIf { it.generation == preference.realtimeGeneration }?.let { return it.client }

        val snapshot = preference.readRealtimeSnapshot()
        val client = api.monitoringStatusClient(snapshot) ?: return null
        cached = CachedClient(snapshot.generation, client)
        return client
    }

    @Synchronized
    fun close() {
        closed = true
        changes.dispose()
        cached = null
    }

    @Synchronized
    private fun invalidate() {
        if (cached?.generation != preference.realtimeGeneration) cached = null
    }

    private data class CachedClient(val generation: Long, val client: APIClientV1)
}
