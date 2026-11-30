package com.unhappychoice.droidflyer

import com.google.gson.Gson
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentialCipher
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.testCredentialKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class OrderStatusClientCacheTest {
    private var decryptions = 0
    private val preference = APITokenPreference(RuntimeEnvironment.getApplication(), APICredentialCipher { encrypting ->
        if (!encrypting) decryptions++
        testCredentialKey
    })
    private val sentKeys = mutableListOf<String?>()
    private val transport = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        sentKeys.add(request.header("Access-Key"))
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("[]".toResponseBody("application/json".toMediaType()))
            .build()
    }.build()
    private val api = APIClient(Gson(), preference, transport)
    private val cache = OrderStatusClientCache(preference, api::monitoringStatusClient)

    @After
    fun tearDown() = cache.close()

    @Test
    fun unchangedChecksReuseTheClientWithoutDecryptingAgain() {
        preference.save(APICredentials("first-key", "first-secret"))

        val first = checkNotNull(cache.client())
        first.getChildOrders("FX_BTC_JPY", count = 1).test().assertValue(emptyList())
        val second = checkNotNull(cache.client())
        second.getChildOrders("FX_BTC_JPY", count = 1).test().assertValue(emptyList())

        assertSame(first, second)
        assertEquals(1, decryptions)
        assertEquals(listOf("first-key", "first-key"), sentKeys)
    }

    @Test
    fun replacesClientsAfterCredentialChangesAndRejectsRequestsFromOldClients() {
        preference.save(APICredentials("first-key", "first-secret"))
        val first = checkNotNull(cache.client())

        preference.applyValidatedCredentials(APICredentials("second-key", "second-secret"), preference.credentialsGeneration)
        val second = checkNotNull(cache.client())
        assertNotSame(first, second)
        first.getChildOrders("FX_BTC_JPY", count = 1).test().assertError(IOException::class.java)
        second.getChildOrders("FX_BTC_JPY", count = 1).test().assertValue(emptyList())

        preference.save(APICredentials("third-key", "third-secret"))
        val third = checkNotNull(cache.client())
        second.getChildOrders("FX_BTC_JPY", count = 1).test().assertError(IOException::class.java)
        third.getChildOrders("FX_BTC_JPY", count = 1).test().assertValue(emptyList())

        preference.clear()
        assertNull(cache.client())
        third.getChildOrders("FX_BTC_JPY", count = 1).test().assertError(IOException::class.java)
        assertEquals(listOf("second-key", "third-key"), sentKeys)
    }

    @Test
    fun closedCacheCannotReloadAndNewSessionsBuildTheirOwnClient() {
        preference.save(APICredentials("first-key", "first-secret"))
        val first = checkNotNull(cache.client())

        cache.close()

        assertNull(cache.client())
        assertEquals(1, decryptions)
        val nextSession = OrderStatusClientCache(preference, api::monitoringStatusClient)
        assertNotSame(first, checkNotNull(nextSession.client()))
        assertEquals(2, decryptions)
        nextSession.close()
    }
}
