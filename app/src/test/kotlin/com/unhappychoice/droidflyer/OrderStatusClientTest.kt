package com.unhappychoice.droidflyer

import android.app.Application
import com.google.gson.Gson
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentialCipher
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [30])
class OrderStatusClientTest {
    private var reads = 0
    private var failDecryption = false
    private var clients = 0
    private val requestedKeys = mutableListOf<String?>()
    private val preference = APITokenPreference(RuntimeEnvironment.getApplication(), APICredentialCipher { encrypting ->
        if (!encrypting) {
            reads++
            check(!failDecryption)
        }
        SecretKeySpec(ByteArray(32), "AES")
    })
    private val transport = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requestedKeys.add(request.header("Access-Key"))
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("[]".toResponseBody())
            .build()
    }.build()
    private val api = APIClient(Gson(), preference, transport)
    private val cache = OrderStatusClient(preference) { snapshot ->
        api.monitoringStatusClient(snapshot)?.also { clients++ }
    }

    @After
    fun close() {
        cache.close()
    }

    @Test
    fun unchangedCredentialsReuseClientWithoutDecryptingAgain() {
        preference.save(APICredentials("original", "secret"))

        val first = checkNotNull(cache.get())
        assertSame(first, cache.get())
        assertEquals(1, reads)
        assertEquals(1, clients)
    }

    @Test
    fun replacementDirectSaveAndUnlinkRejectRequestsFromPreviousClients() {
        preference.save(APICredentials("original", "secret"))
        val original = checkNotNull(cache.get())
        preference.applyValidatedCredentials(APICredentials("validated", "secret"), preference.credentialsGeneration)
        original.getPositions().test().assertError(IOException::class.java)
        val validated = checkNotNull(cache.get())
        validated.getPositions().test().assertComplete()

        preference.save(APICredentials("direct", "secret"))
        validated.getPositions().test().assertError(IOException::class.java)
        val direct = checkNotNull(cache.get())
        direct.getPositions().test().assertComplete()

        preference.clear()
        direct.getPositions().test().assertError(IOException::class.java)
        assertNull(cache.get())
        assertEquals(listOf("validated", "direct"), requestedKeys)
    }

    @Test
    fun decryptionFailureIsRetriedWithoutCredentialChanges() {
        preference.save(APICredentials("original", "secret"))
        failDecryption = true
        assertNull(cache.get())

        failDecryption = false
        val client = checkNotNull(cache.get())
        assertSame(client, cache.get())
        assertEquals(2, reads)
        assertEquals(1, clients)
    }

    @Test
    fun shutdownPreventsFurtherReadsAndClientCreation() {
        preference.save(APICredentials("original", "secret"))
        checkNotNull(cache.get())

        cache.close()

        assertNull(cache.get())
        assertEquals(1, reads)
        assertEquals(1, clients)
    }
}
