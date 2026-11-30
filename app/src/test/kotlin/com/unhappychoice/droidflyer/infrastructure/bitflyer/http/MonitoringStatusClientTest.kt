package com.unhappychoice.droidflyer.infrastructure.bitflyer.http

import com.google.gson.Gson
import com.unhappychoice.droidflyer.OrderFillNotificationService
import com.unhappychoice.droidflyer.OrderFillNotificationService.OrderStatus
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentialCipher
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.testAPITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.testCredentialKey
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class MonitoringStatusClientTest {
    @Test
    fun reusesClientWithoutDecryptingUntilCredentialsChangeOrMonitoringCloses() {
        var decryptions = 0
        val cipher = APICredentialCipher { create ->
            if (!create) decryptions++
            testCredentialKey
        }
        val preference = APITokenPreference(RuntimeEnvironment.getApplication(), cipher)
        preference.save(APICredentials("first", "secret"))
        val monitoring = MonitoringStatusClient(APIClient(Gson(), preference))
        try {
            val first = checkNotNull(monitoring.get())
            repeat(3) { assertSame(first, monitoring.get()) }
            assertEquals(1, decryptions)

            preference.applyValidatedCredentials(APICredentials("second", "secret"), preference.credentialsGeneration)
            val replacement = checkNotNull(monitoring.get())
            assertNotSame(first, replacement)
            assertSame(replacement, monitoring.get())
            assertEquals(3, decryptions)

            monitoring.close()
            assertNull(monitoring.get())
            assertEquals(3, decryptions)
        } finally {
            monitoring.close()
        }
    }

    @Test
    fun findsActiveOrdersOnTheNextCheckAfterTransientDecryptionFailure() {
        var decryptions = 0
        val cipher = APICredentialCipher { create ->
            if (!create && ++decryptions == 1) throw IOException("Temporary credential read failure")
            testCredentialKey
        }
        val preference = APITokenPreference(RuntimeEnvironment.getApplication(), cipher)
        preference.save(APICredentials("key", "secret"))
        val generation = preference.realtimeGeneration

        MockWebServer().use { origin ->
            origin.start()
            val api = APIClient(Gson(), preference, OkHttpClient(), origin.url("/v1/").toString())
            val monitoring = MonitoringStatusClient(api)
            try {
                assertNull(monitoring.get())
                origin.enqueue(MockResponse.Builder().body("[{}]").build())
                origin.enqueue(MockResponse.Builder().body("[]").build())

                val recovered = checkNotNull(monitoring.get())
                OrderFillNotificationService.checkOrderStatus(recovered).test()
                    .awaitDone(5, TimeUnit.SECONDS).assertResult(OrderStatus.ACTIVE)
                assertSame(recovered, monitoring.get())
                assertEquals(generation, preference.realtimeGeneration)
                assertEquals(2, decryptions)
            } finally {
                monitoring.close()
            }
        }
    }

    @Test
    fun rejectsRequestsFromPreviousClientsAfterDirectSaveAndUnlink() {
        val preference = testAPITokenPreference(RuntimeEnvironment.getApplication())
        preference.save(APICredentials("first", "secret"))
        MockWebServer().use { origin ->
            origin.start()
            val api = APIClient(Gson(), preference, OkHttpClient(), origin.url("/v1/").toString())
            val monitoring = MonitoringStatusClient(api)
            try {
                val first = checkNotNull(monitoring.get())
                preference.save(APICredentials("second", "secret"))
                first.getChildOrders("FX_BTC_JPY", count = 1).test().assertError(IOException::class.java)
                assertEquals(0, origin.requestCount)

                val replacement = checkNotNull(monitoring.get())
                origin.enqueue(MockResponse.Builder().body("[]").build())
                replacement.getChildOrders("FX_BTC_JPY", count = 1).test().assertResult(emptyList())
                val request = checkNotNull(origin.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("second", request.headers["Access-Key"])

                preference.clear()
                assertNull(monitoring.get())
                replacement.getChildOrders("FX_BTC_JPY", count = 1).test().assertError(IOException::class.java)
                assertEquals(1, origin.requestCount)
            } finally {
                monitoring.close()
            }
        }
    }
}
