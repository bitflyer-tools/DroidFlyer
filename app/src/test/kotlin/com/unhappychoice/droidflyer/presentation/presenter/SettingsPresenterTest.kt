package com.unhappychoice.droidflyer.presentation.presenter

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.google.gson.Gson
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.domain.service.CurrentStatusService
import com.unhappychoice.droidflyer.domain.service.StopSubmissionGuard
import com.unhappychoice.droidflyer.domain.service.StopSubmissionState
import com.unhappychoice.droidflyer.extension.subscribeNext
import com.unhappychoice.droidflyer.extension.toHmacSHA256
import com.unhappychoice.droidflyer.infrastructure.bitflyer.PrivateEvent
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentialCipher
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.CryptoCfdAccountPreference
import com.unhappychoice.droidflyer.infrastructure.preference.testCredentialKey
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.android.plugins.RxAndroidPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SettingsPresenterTest {
    private val context = RuntimeEnvironment.getApplication()
    private var credentialKey: SecretKeySpec? = testCredentialKey
    private val replacementKey = SecretKeySpec(ByteArray(32) { 1 }, "AES")
    private var failNextCommit = false
    private val storage = object : ContextWrapper(context) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val preferences = super.getSharedPreferences(name, mode)
            return object : SharedPreferences by preferences {
                override fun edit(): SharedPreferences.Editor {
                    val editor = preferences.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?) = apply {
                            editor.putString(key, value)
                        }

                        override fun commit(): Boolean {
                            val saved = editor.commit()
                            val failed = failNextCommit
                            failNextCommit = false
                            return saved && !failed
                        }
                    }
                }
            }
        }
    }
    private val preference = APITokenPreference(storage, APICredentialCipher { create ->
        credentialKey ?: if (create) replacementKey.also { credentialKey = it }
        else error("API credential encryption key is missing")
    })
    private val requests = mutableListOf<Request>()
    private val credentialsDuringValidation = mutableListOf<Pair<String, String>>()
    private var validationStatus = 200
    private var validationFailure: IOException? = null
    private var expectedSavedCredentials = "saved-key" to "saved-secret"

    private val api = APIClient(Gson(), preference, OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val validating = request.url.encodedPath.endsWith("/getbalance")
            if (validating) {
                credentialsDuringValidation.add(savedCredentials())
                assertEquals(expectedSavedCredentials, savedCredentials())
                validationFailure?.let { throw it }
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (validating) validationStatus else 200)
                .message("Test response")
                .body(when (request.url.encodedPath) {
                    "/v1/board" -> """{"midPrice":100.0,"bids":[],"asks":[]}"""
                    "/v1/me/getcollateral" -> """{"collateral":250.0}"""
                    else -> "[]"
                }.toResponseBody())
                .build()
        }.build())
    private val accountPreference = CryptoCfdAccountPreference(context)
    private val presenter = SettingsPresenter(api, preference, accountPreference)

    @Before
    fun setUp() {
        context.getSharedPreferences("api_token", Context.MODE_PRIVATE).edit()
            .putString("key", "saved-key")
            .putString("secret", "saved-secret")
            .apply()
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { Schedulers.trampoline() }
        presenter.key.value = "submitted-key"
        presenter.secret.value = "submitted-secret"
    }

    @After
    fun resetSchedulers() {
        RxAndroidPlugins.reset()
        RxJavaPlugins.reset()
    }

    @Test
    fun rejectedCredentialsKeepTheSavedPair() {
        validationStatus = 401
        assertSaveFailure(R.string.api_key_rejected) { it.cause is HttpException }
        assertSavedPairStillActive()
    }

    @Test
    fun forbiddenBalanceRequestReportsCredentialRejection() {
        validationStatus = 403
        assertSaveFailure(R.string.api_key_rejected) { it.cause is HttpException }
        assertSavedPairStillActive()
    }

    @Test
    fun failedValidationRequestKeepsTheSavedPair() {
        val failure = IOException("Connection failed")
        validationFailure = failure
        assertSaveFailure(R.string.api_key_validation_failed) { it.cause === failure }
        assertSavedPairStillActive()
    }

    @Test
    fun serverFailureDoesNotReportCredentialRejection() {
        validationStatus = 503
        assertSaveFailure(R.string.api_key_validation_failed) { it.cause is HttpException }
        assertSavedPairStillActive()
    }

    @Test
    fun successfulValidationSavesAndAuthenticatesWithTheSubmittedPair() {
        val save = presenter.saveCredentials()
        presenter.key.value = "edited-key"
        presenter.secret.value = "edited-secret"

        save.test().assertValueCount(1).assertComplete()
        api.client().getPermissions().blockingFirst()

        assertEquals("submitted-key" to "submitted-secret", savedCredentials())
        assertEquals(listOf("saved-key" to "saved-secret"), credentialsDuringValidation)
        assertSignedWith(requests[0], "submitted-key", "submitted-secret")
        assertSignedWith(requests[1], "submitted-key", "submitted-secret")
    }

    @Test
    fun savesOnIoBeforeEmittingSuccessOnMain() {
        val io = TestScheduler()
        val main = TestScheduler()
        RxJavaPlugins.setIoSchedulerHandler { io }
        RxAndroidPlugins.setMainThreadSchedulerHandler { main }
        val result = presenter.saveCredentials().test()

        assertEquals(emptyList<String>(), requestPaths())
        val stored = context.getSharedPreferences("api_token", Context.MODE_PRIVATE)
        assertEquals("saved-key", stored.getString("key", null))

        io.triggerActions()
        assertEquals(listOf("/v1/me/getbalance"), requestPaths())
        assertFalse(stored.contains("key"))
        assertEquals("submitted-key" to "submitted-secret", savedCredentials())
        result.assertNoValues().assertNotComplete()

        main.triggerActions()
        result.assertValueCount(1).assertComplete()
    }

    @Test
    fun failedPersistenceKeepsTheCurrentAccountAndDoesNotEmitSuccess() {
        preference.read() // Migrate the old pair before simulating a failed write.
        failNextCommit = true

        assertSaveFailure(R.string.api_key_not_saved) { it is IOException }
        assertSavedPairStillActive()
    }

    @Test
    fun restoresPendingStopAndRealtimeReadinessWhenLoadingStartupCredentials() {
        val status = CurrentStatusService(
            api.client(), Observable.empty(), Observable.empty(), Observable.empty(), null,
            privateChannelAvailability = Observable.just(PrivateEvent(true) { true })
        )
        try {
            val guard = StopSubmissionGuard(StopSubmissionGuard.Reservation("pending-stop")) { true }
            status.initializeAccount(preference) {
                api.privateStatusClient(it)?.let { client -> client to guard }
            }

            val stopOrders = status.privateState.stopOrders
            assertEquals(StopSubmissionState.RECOVERY_REQUIRED, stopOrders.submissionState.value)
            assertTrue(stopOrders.orderEventsReady)
        } finally {
            status.dispose()
        }
    }

    @Test
    fun ignoresStartupCredentialsWhenAnAccountHasAlreadyBeenApplied() {
        val io = TestScheduler()
        val main = TestScheduler()
        RxJavaPlugins.setIoSchedulerHandler { io }
        RxAndroidPlugins.setMainThreadSchedulerHandler { main }
        val status = CurrentStatusService(api.client(), Observable.empty(), Observable.empty(), Observable.empty(), null)
        try {
            val stored = context.getSharedPreferences("api_token", Context.MODE_PRIVATE)
            val startupGuard = StopSubmissionGuard(StopSubmissionGuard.Reservation("pending-stop")) { true }
            status.initializeAccount(preference) {
                api.privateStatusClient(it)?.let { client -> client to startupGuard }
            }
            assertEquals("saved-key", stored.getString("key", null))

            io.triggerActions()
            assertFalse(stored.contains("key"))
            assertEquals(listOf("/v1/board"), requestPaths())

            status.switchAccount(api.client(APICredentials("new-key", "new-secret")))
            main.triggerActions()
            io.triggerActions()
            val privateRequests = requests.filter { it.url.encodedPath.startsWith("/v1/me/") }
            assertEquals(3, privateRequests.size)
            assertEquals(StopSubmissionState.IDLE, status.privateState.stopOrders.submissionState.value)
            privateRequests.forEach { assertSignedWith(it, "new-key", "new-secret") }
        } finally {
            status.dispose()
        }
    }

    @Test
    fun missingEncryptionKeyAllowsCredentialsToBeRegisteredAgain() {
        preference.save(APICredentials("saved-key", "saved-secret"))
        val stored = context.getSharedPreferences("api_token", Context.MODE_PRIVATE)
        val originalEntries = stored.all
        credentialKey = null
        expectedSavedCredentials = "" to ""

        presenter.loadCredentials()
        assertEquals("", presenter.key.value)
        assertEquals("", presenter.secret.value)
        presenter.key.value = "submitted-key"
        presenter.secret.value = "submitted-secret"

        validationStatus = 401
        assertSaveFailure(R.string.api_key_rejected) { it.cause is HttpException }
        assertEquals(originalEntries, stored.all)

        validationStatus = 200
        presenter.saveCredentials().test().assertValueCount(1).assertComplete()
        assertEquals("submitted-key" to "submitted-secret", savedCredentials())
    }

    @Test
    fun savingDifferentCredentialsNotifiesOtherLiveSessionsAndBumpsTheGeneration() {
        val generation = preference.credentialsGeneration
        val changes = preference.accountChanged.test()

        presenter.saveCredentials().test().assertValueCount(1).assertComplete()

        changes.assertValue(Unit)
        assertEquals(generation + 1, preference.credentialsGeneration)
    }

    @Test
    fun savingTheSameCredentialsKeepsTheCurrentSessionAndNeverNotifies() {
        presenter.key.value = "saved-key"
        presenter.secret.value = "saved-secret"
        val generation = preference.credentialsGeneration
        val changes = preference.accountChanged.test()

        presenter.saveCredentials().test().assertValue(generation).assertComplete()

        changes.assertNoValues()
        assertEquals(generation, preference.credentialsGeneration)
    }

    @Test
    fun unlinkWorksOfflineAndDropsValidationAlreadyWaitingForTheMainThread() {
        val main = TestScheduler()
        RxAndroidPlugins.setMainThreadSchedulerHandler { main }
        val changes = preference.accountChanged.test()
        val pendingSave = presenter.saveCredentials().test()
        assertEquals(1, requests.size)
        assertEquals("submitted-key" to "submitted-secret", savedCredentials())

        assertTrue(presenter.unlink())
        main.triggerActions()

        pendingSave.assertNoValues().assertComplete()
        assertEquals(1, requests.size)
        // One emission for the save that just applied, one for the unlink that followed it.
        changes.assertValueCount(2)
        assertEquals("" to "", savedCredentials())
        assertEquals("" to "", presenter.key.value to presenter.secret.value)

        presenter.key.value = "new-key"
        presenter.secret.value = "new-secret"
        expectedSavedCredentials = "" to ""
        val relink = presenter.saveCredentials().test()
        main.triggerActions()

        relink.assertValueCount(1).assertComplete()
        assertEquals("new-key" to "new-secret", savedCredentials())
        changes.assertValueCount(3)
    }

    @Test
    fun privateStatusStartsAfterValidationWhilePublicBoardLoadsBeforeSetup() {
        context.getSharedPreferences("api_token", Context.MODE_PRIVATE).edit().clear().apply()
        expectedSavedCredentials = "" to ""
        val timer = TestScheduler()
        RxJavaPlugins.setComputationSchedulerHandler { timer }
        RxJavaPlugins.setSingleSchedulerHandler { timer }
        RxAndroidPlugins.setMainThreadSchedulerHandler { timer }
        val status = createStatus()
        timer.triggerActions()
        assertEquals(listOf("/v1/board"), requestPaths())
        val order = OrderPresenter(status)
        try {
            order.startPolling()
            timer.triggerActions()
            assertEquals(List(2) { "/v1/board" }, requestPaths())

            timer.advanceTimeBy(18, TimeUnit.SECONDS)
            val publicReads = List(5) { "/v1/board" }
            assertEquals(publicReads, requestPaths())
            assertEquals(100.0, status.boardView.value.board.midPrice, 0.0)

            val settings = SettingsPresenter(api, preference, accountPreference)
            settings.key.value = "submitted-key"
            settings.secret.value = "submitted-secret"
            // Mirrors how RealtimeSession reacts to a credential replacement in a live activity.
            val wiring = preference.accountChanged.subscribeNext {
                status.applyAccountChange(preference) {
                    api.privateStatusClient(it)?.let { client -> client to StopSubmissionGuard.inMemory() }
                }
            }
            val saved = settings.saveCredentials().test()
            timer.triggerActions()
            saved.assertValueCount(1).assertComplete()
            wiring.dispose()

            assertEquals(
                listOf(
                    "/v1/me/getbalance", "/v1/me/getpositions",
                    "/v1/me/getcollateral", "/v1/me/getchildorders", "/v1/board"
                ),
                requestPaths().drop(publicReads.size)
            )
            val privateRequests = requests.drop(publicReads.size).filter { it.url.encodedPath.startsWith("/v1/me/") }
            privateRequests.forEach { assertSignedWith(it, "submitted-key", "submitted-secret") }
            assertEquals("ACTIVE", privateRequests.last().url.queryParameter("child_order_state"))
            assertEquals(250L, status.tradingTotals.blockingFirst().balance)
        } finally {
            order.stopPolling()
            status.dispose()
        }
    }

    @Test
    fun applyAccountChangeSwitchesToNoAccountWhenLoadedClientIsNull() {
        val status = createStatus()
        try {
            assertTrue(status.privateState.hasPrivateClient)
            status.applyAccountChange(preference) { null }
            assertFalse(status.privateState.hasPrivateClient)
        } finally {
            status.dispose()
        }
    }

    @Test
    fun applyAccountChangeIgnoresALoadThatResolvesAfterAnExplicitSwitch() {
        val main = TestScheduler()
        RxAndroidPlugins.setMainThreadSchedulerHandler { main }
        val status = createStatus()
        try {
            status.applyAccountChange(preference) { null }
            status.switchAccount(api.client(APICredentials("new-key", "new-secret")))
            main.triggerActions()
            assertTrue(status.privateState.hasPrivateClient)
        } finally {
            status.dispose()
        }
    }

    @Test
    fun privateStatusRequiresBothPartsOfTheSavedCredentials() {
        listOf(APICredentials("key", ""), APICredentials("", "secret")).forEach {
            preference.save(it)
            createStatus().dispose()
        }
        assertEquals(List(2) { "/v1/board" }, requestPaths())
    }

    private fun assertSaveFailure(message: Int, matchesError: (Throwable) -> Boolean) {
        presenter.saveCredentials().test().assertNoValues().assertError {
            matchesError(it) && credentialSaveErrorMessage(it) == message
        }
    }

    private fun createStatus() = CurrentStatusService(
        api.client(), Observable.empty(), Observable.empty(), Observable.empty(),
        api.privateStatusClient(preference.readSnapshot())
    )

    private fun requestPaths() = requests.map { it.url.encodedPath }

    private fun assertSavedPairStillActive() {
        api.client().getPermissions().blockingFirst()
        assertEquals("saved-key" to "saved-secret", savedCredentials())
        assertSignedWith(requests[0], "submitted-key", "submitted-secret")
        assertSignedWith(requests[1], "saved-key", "saved-secret")
    }

    private fun savedCredentials() = preference.read().let { it.key to it.secret }

    private fun assertSignedWith(request: Request, key: String, secret: String) {
        assertEquals(key, request.header("Access-Key"))
        val path = request.url.encodedPath + (request.url.query?.let { "?$it" } ?: "")
        val signed = request.header("Access-Timestamp") + request.method + path
        assertEquals(signed.toHmacSHA256(secret), request.header("Access-Sign"))
    }
}
