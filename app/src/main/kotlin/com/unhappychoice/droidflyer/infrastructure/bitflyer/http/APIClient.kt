package com.unhappychoice.droidflyer.infrastructure.bitflyer.http

import com.google.gson.Gson
import com.unhappychoice.droidflyer.BuildConfig
import com.unhappychoice.droidflyer.extension.toHmacSHA256
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.logging.HttpLoggingInterceptor
import okio.Buffer
import retrofit2.Retrofit
import retrofit2.adapter.rxjava3.RxJava3CallAdapterFactory
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException

class APIClient internal constructor(
    val gson: Gson,
    val preference: APITokenPreference,
    transport: OkHttpClient,
    private val baseUrl: String = "https://api.bitflyer.jp/v1/",
    logger: HttpLoggingInterceptor.Logger = HttpLoggingInterceptor.Logger.DEFAULT
) {
    constructor(gson: Gson, preference: APITokenPreference) : this(gson, preference, OkHttpClient())

    fun client(): APIClientV1 = defaultClient

    fun client(credentials: APICredentials): APIClientV1 = createClient(credentials)

    internal fun client(credentials: APICredentials, generation: Long): APIClientV1 =
        createClient(credentials, generation)

    internal fun privateStatusClient(snapshot: APITokenPreference.Snapshot): APIClientV1? =
        snapshot.credentials.takeIf { it.isConfigured }?.let { client(it, snapshot.generation) }

    /** Uses the same generation as the private monitoring socket, including direct credential saves. */
    internal fun monitoringStatusClient(snapshot: APITokenPreference.Snapshot): APIClientV1? =
        snapshot.credentials.takeIf { it.isConfigured }?.let {
            createClient(it, snapshot.generation) { preference.realtimeGeneration }
        }

    private val okHttp = transport.newBuilder()
        .followRedirects(false)
        .apply {
            if (BuildConfig.DEBUG) {
                addInterceptor(HttpLoggingInterceptor(logger).apply {
                    level = HttpLoggingInterceptor.Level.BASIC
                    redactQueryParams("child_order_acceptance_id", "parent_order_id")
                })
            }
        }
        .build()

    private val privatePathPrefix = checkNotNull(baseUrl.toHttpUrl().resolve("me/")).encodedPath

    private val defaultClient by lazy { createClient(null) }

    private fun authenticatedTransport(
        credentials: APICredentials?,
        generation: Long,
        currentGeneration: () -> Long
    ): OkHttpClient =
        okHttp.newBuilder()
            .apply {
                interceptors().add(0, Interceptor { chain ->
                    if (credentials != null && generation != currentGeneration()) {
                        throw IOException("bitFlyer account credentials were unlinked or replaced")
                    }
                    chain.proceed(authenticatedRequest(chain.request(), credentials))
                })
            }
            .build()

    private fun authenticatedRequest(request: Request, pinned: APICredentials?): Request {
        val builder = request.newBuilder()
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
        if (!request.url.encodedPath.startsWith(privatePathPrefix)) return builder.build()

        val credentials = pinned ?: request.tag(APICredentials::class.java) ?: preference.read()
        if (!credentials.isConfigured) return builder.build()

        val timestamp = (System.currentTimeMillis() / 1000L).toString()
        return builder
            .addHeader("Access-Key", credentials.key)
            .addHeader("Access-Timestamp", timestamp)
            .addHeader("Access-Sign", sign(request, timestamp, credentials.secret))
            .build()
    }

    private fun createClient(
        credentials: APICredentials?,
        generation: Long = preference.credentialsGeneration,
        currentGeneration: () -> Long = { preference.credentialsGeneration }
    ): APIClientV1 = Retrofit.Builder()
        .client(authenticatedTransport(credentials, generation, currentGeneration))
        .baseUrl(baseUrl)
        .addConverterFactory(OrderRequestBodyConverterFactory())
        .addConverterFactory(GsonConverterFactory.create(gson))
        // Run each HTTP call on the scheduler chosen by its subscriber.
        .addCallAdapterFactory(RxJava3CallAdapterFactory.createSynchronous())
        .build()
        .create(APIClientV1::class.java)

    private fun sign(request: Request, timestamp: String, secret: String): String {
        val body = Buffer().apply { request.body?.writeTo(this) }.readUtf8()
        val method = request.method
        val query = if (request.url.query != null) "?${request.url.query}" else ""
        val path = request.url.encodedPath + query
        return (timestamp + method + path + body).toHmacSHA256(secret)
    }
}
