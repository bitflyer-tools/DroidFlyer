package com.unhappychoice.droidflyer.presentation.view

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import android.os.Parcelable
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.google.gson.Gson
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.databinding.SettingsViewBinding
import com.unhappychoice.droidflyer.extension.Variable
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.CryptoCfdAccountPreference
import com.unhappychoice.droidflyer.infrastructure.preference.testAPITokenPreference
import com.unhappychoice.droidflyer.presentation.presenter.SettingsPresenter
import com.unhappychoice.droidflyer.presentation.screen.SettingsScreen
import flow.State
import io.reactivex.rxjava3.android.plugins.RxAndroidPlugins
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import mortar.MortarScope
import mortar.bundler.BundleServiceRunner
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kodein.di.DI
import org.kodein.di.bindInstance
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsViewTest {
    @Before
    fun setSchedulers() {
        // The Material queue can retain callbacks from activities closed by earlier tests.
        ReflectionHelpers.setStaticField(
            Class.forName("com.google.android.material.snackbar.SnackbarManager"), "snackbarManager", null
        )
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxAndroidPlugins.setMainThreadSchedulerHandler { Schedulers.trampoline() }
    }

    @After
    fun resetSchedulers() {
        RxAndroidPlugins.reset()
        RxJavaPlugins.reset()
    }

    @Test
    fun credentialEditorsRequestNoLearningAndAcceptTypingAndPaste() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            val clipboard = requireNotNull(host.getSystemService(ClipboardManager::class.java))

            listOf(settings.apiTokenTextView, settings.apiSecretTextView).forEach { editor ->
                assertTrue(editor.requestFocus())
                val info = EditorInfo()
                val connection = requireNotNull(editor.onCreateInputConnection(info))
                assertEquals(
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    info.inputType and InputType.TYPE_MASK_VARIATION
                )
                val noLearning = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                assertEquals(noLearning, info.imeOptions and noLearning)

                editor.selectAll()
                assertTrue(connection.commitText("typed-", 1))
                assertEquals("typed-", editor.text.toString())
                clipboard.setPrimaryClip(ClipData.newPlainText("Test credential", "pasted"))
                assertTrue(editor.onTextContextMenuItem(android.R.id.paste))
                assertEquals("typed-pasted", editor.text.toString())
            }
        }
    }

    @Test
    fun reattachingSettingsRestoresFieldAndApplySubscriptionsExactlyOnce() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            repeat(3) { cycle -> assertSettingsReattachment(host, settings, cycle) }
        }
    }

    @Test
    fun fillsFieldsOnMainOnlyWhileAttached() {
        val io = TestScheduler()
        val main = TestScheduler()
        RxJavaPlugins.setIoSchedulerHandler { io }
        RxAndroidPlugins.setMainThreadSchedulerHandler { main }

        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val detached = host.openSettings()
            assertFalse(detached.saveButton.isEnabled)
            io.triggerActions()
            assertEquals("", detached.apiTokenTextView.text.toString())
            host.setContentView(LinearLayout(host))
            main.triggerActions()
            assertEquals("", detached.apiTokenTextView.text.toString())

            val attached = host.openSettings()
            io.triggerActions()
            main.triggerActions()
            assertEquals("stored-key", attached.apiTokenTextView.text.toString())
            assertEquals("stored-secret", attached.apiSecretTextView.text.toString())
            assertTrue(attached.saveButton.isEnabled)
        }
    }

    @Test
    fun linkedAccountCanRequestNotificationPermissionOrOpenSystemSettings() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val application = shadowOf(RuntimeEnvironment.getApplication())
            application.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val settings = host.openSettings()

            assertEquals(View.VISIBLE, settings.enableNotificationsButton.visibility)
            assertEquals(0, host.notificationPermissionRequests)
            settings.enableNotificationsButton.performClick()

            assertEquals(1, host.notificationPermissionRequests)
            assertEquals(0, host.applyRequests)

            assertEquals(View.VISIBLE, settings.notificationSettingsButton.visibility)
            settings.notificationSettingsButton.performClick()
            val intent = shadowOf(host).nextStartedActivity
            assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
            assertEquals(host.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
            assertEquals(1, host.notificationPermissionRequests)

            application.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.root.onWindowFocusChanged(true)
            assertEquals(View.GONE, settings.notificationSettingsButton.visibility)
            assertEquals(View.VISIBLE, settings.enableNotificationsButton.visibility)
            assertEquals(host.getString(R.string.start_order_monitoring), settings.enableNotificationsButton.text)
            settings.enableNotificationsButton.performClick()
            assertEquals(host.getString(R.string.stop_order_monitoring_connecting), settings.enableNotificationsButton.text)
            host.subscriptionsReady.value = true
            assertEquals(host.getString(R.string.stop_order_monitoring), settings.enableNotificationsButton.text)
            host.subscriptionsReady.value = false
            assertEquals(host.getString(R.string.stop_order_monitoring_connecting), settings.enableNotificationsButton.text)
            host.subscriptionsReady.value = true
            assertEquals(host.getString(R.string.stop_order_monitoring), settings.enableNotificationsButton.text)
            settings.enableNotificationsButton.performClick()
            assertEquals(host.getString(R.string.start_order_monitoring), settings.enableNotificationsButton.text)
        }
    }

    @Test
    fun firstValidatedLinkRequestsNotificationPermissionOnce() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.startLinked = false
            val settings = host.openSettings()

            settings.applyCredentials("first-key")
            assertEquals(1, host.notificationPermissionRequests)

            settings.applyCredentials("replacement-key")
            assertEquals(2, host.applyRequests)
            assertEquals(1, host.notificationPermissionRequests)
        }
    }

    @Test
    fun failedFirstLinkDoesNotRequestNotificationPermission() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.startLinked = false
            host.failNextApply = true
            val settings = host.openSettings()

            settings.applyCredentials("first-key")
            assertEquals(1, host.applyRequests)
            assertEquals(0, host.notificationPermissionRequests)
        }
    }

    @Test
    fun applyingValidatedCredentialsShowsSavedConfirmation() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.AppTheme)
            val settings = host.openSettings()
            val saveIo = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { saveIo }
            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")

            settings.saveButton.performClick()
            saveIo.triggerActions()
            shadowOf(Looper.getMainLooper()).idle()

            val saved = testAPITokenPreference(host).read()
            assertEquals("new-key", saved.key)
            assertEquals("new-secret", saved.secret)
            val message = host.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
            assertEquals(host.getString(R.string.api_key_saved), message?.text?.toString())
        }
    }

    @Test
    fun revalidatingSavedCredentialsShowsSavedConfirmation() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.AppTheme)
            val settings = host.openSettings()

            assertTrue(settings.saveButton.performClick())
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, host.applyRequests)
            val message = host.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)
            assertEquals(host.getString(R.string.api_key_saved), message?.text?.toString())
        }
    }

    @Test
    fun unlinkInAnotherSettingsPresenterDuringValidationSuppressesSavedConfirmation() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            host.setTheme(R.style.AppTheme)
            val settings = host.openSettings()
            val otherPresenter = host.createPresenter()
            host.beforeValidationResponse = { assertTrue(otherPresenter.unlink()) }
            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")

            assertTrue(settings.saveButton.performClick())
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(1, host.applyRequests)
            assertTrue(host.getSharedPreferences("api_token", Activity.MODE_PRIVATE).all.isEmpty())
            assertNull(host.findViewById<TextView>(com.google.android.material.R.id.snackbar_text))
        }
    }

    @Test
    fun applyCompletesAfterLeavingSettings() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            val io = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { io }

            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")
            settings.saveButton.performClick()
            settings.saveButton.performClick()
            host.setContentView(LinearLayout(host))

            io.triggerActions()

            val saved = testAPITokenPreference(host).read()
            assertEquals("new-key", saved.key)
            assertEquals("new-secret", saved.secret)
            assertEquals(1, host.applyRequests)
        }
    }

    @Test
    fun reopeningDuringApplyWaitsForTheSavedCredentials() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            val saveIo = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { saveIo }

            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")
            settings.saveButton.performClick()
            host.setContentView(LinearLayout(host))

            val loadIo = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { loadIo }
            val reopened = host.openSettings()
            loadIo.triggerActions()
            assertFalse(reopened.apiTokenTextView.isEnabled)
            assertFalse(reopened.apiSecretTextView.isEnabled)
            assertFalse(reopened.saveButton.isEnabled)
            assertEquals("", reopened.apiTokenTextView.text.toString())

            saveIo.triggerActions()
            loadIo.triggerActions()

            assertEquals("new-key", reopened.apiTokenTextView.text.toString())
            assertEquals("new-secret", reopened.apiSecretTextView.text.toString())
            assertTrue(reopened.apiTokenTextView.isEnabled)
            assertTrue(reopened.apiSecretTextView.isEnabled)
            assertTrue(reopened.saveButton.isEnabled)
            assertEquals(1, host.applyRequests)
        }
    }

    private fun assertSettingsReattachment(host: SettingsHost, settings: SettingsViewBinding, cycle: Int) {
        val presenter = settings.root.presenter
        val parent = settings.root.parent as ViewGroup
        val previousKey = presenter.key.value
        val previousSecret = presenter.secret.value
        parent.removeView(settings.root)
        settings.apiTokenTextView.setText("detached-key")
        settings.apiSecretTextView.setText("detached-secret")
        settings.saveButton.performClick()
        assertEquals(previousKey, presenter.key.value)
        assertEquals(previousSecret, presenter.secret.value)
        assertEquals(cycle, host.applyRequests)
        parent.addView(settings.root)

        val key = "key-$cycle"
        val secret = "secret-$cycle"
        val keys = presenter.key.asObservable().skip(1).test()
        val secrets = presenter.secret.asObservable().skip(1).test()
        settings.apiTokenTextView.setText(key)
        settings.apiSecretTextView.setText(secret)
        keys.assertValues(key).dispose()
        secrets.assertValues(secret).dispose()

        settings.saveButton.performClick()
        assertEquals(cycle + 1, host.applyRequests)
        val saved = testAPITokenPreference(host).read()
        assertEquals(key, saved.key)
        assertEquals(secret, saved.secret)
    }

    @Test
    fun corporateOrderLimitsAreOptInAndPersistedWithoutApplyingApiCredentials() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            assertFalse(settings.corporateAccount.isChecked)
            val preference = settings.root.presenter.accountPreference
            assertEquals(10.0, preference.maximumOrderSize.value, 0.0)

            settings.corporateAccount.performClick()
            assertEquals(40.0, preference.maximumOrderSize.value, 0.0)
            assertTrue(CryptoCfdAccountPreference(host).isCorporate)
            assertTrue(host.openSettings().corporateAccount.isChecked)

            host.openSettings().corporateAccount.performClick()
            assertEquals(10.0, preference.maximumOrderSize.value, 0.0)
            assertFalse(CryptoCfdAccountPreference(host).isCorporate)
            assertEquals(0, host.applyRequests)
        }
    }

    @Test
    fun credentialsAreOmittedFromActivityAndFlowStateAndReloadedOnReopen() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val activity = controller.get()
            val settings = activity.openSettings()
            val flowState = State.empty(SettingsScreen())
            assertEquals("stored-key", settings.apiTokenTextView.text.toString())
            assertEquals("stored-secret", settings.apiSecretTextView.text.toString())
            assertCredentialsOmitted(settings, Bundle().also { controller.saveInstanceState(it) }, flowState)

            settings.apiTokenTextView.setText("draft-key")
            settings.apiSecretTextView.setText("draft-secret")
            assertCredentialsOmitted(settings, Bundle().also { controller.saveInstanceState(it) }, flowState)

            activity.setContentView(LinearLayout(activity))
            testAPITokenPreference(activity).save(APICredentials("updated-key", "updated-secret"))
            val reopened = activity.openSettings()
            flowState.restore(reopened.root)
            assertEquals("updated-key", reopened.apiTokenTextView.text.toString())
            assertEquals("updated-secret", reopened.apiSecretTextView.text.toString())
        }
    }

    @Test
    fun unlinkButtonClearsBothFieldsAndSavedCredentials() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val activity = controller.get()
            val settings = activity.openSettings()

            assertTrue(settings.unlinkButton.performClick())
            assertEquals("", settings.apiTokenTextView.text.toString())
            assertEquals("", settings.apiSecretTextView.text.toString())
            val values = activity.getSharedPreferences("api_token", Activity.MODE_PRIVATE).all
            assertTrue(values.isEmpty())

            activity.setContentView(LinearLayout(activity))
            val reopened = activity.openSettings()
            assertEquals("", reopened.apiTokenTextView.text.toString())
            assertEquals("", reopened.apiSecretTextView.text.toString())
        }
    }

    @Test
    fun unlinkCancelsApplyBeforeValidationStarts() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            val io = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { io }
            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")

            settings.saveButton.performClick()
            settings.unlinkButton.performClick()
            io.triggerActions()

            assertEquals(0, host.applyRequests)
            assertEquals("", settings.apiTokenTextView.text.toString())
            assertEquals("", settings.apiSecretTextView.text.toString())
            assertTrue(settings.saveButton.isEnabled)
        }
    }

    @Test
    fun unlinkReloadsCredentialsOnceAndKeepsEditedValuesAfterFieldsAreEnabled() {
        Robolectric.buildActivity(SettingsHost::class.java).setup().use { controller ->
            val host = controller.get()
            val settings = host.openSettings()
            val readsBeforeUnlink = host.credentialReads
            val io = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { io }

            settings.unlinkButton.performClick()
            assertFalse(settings.apiTokenTextView.isEnabled)

            io.triggerActions()
            assertEquals(readsBeforeUnlink + 1, host.credentialReads)
            assertTrue(settings.apiTokenTextView.isEnabled)
            assertEquals("", settings.apiTokenTextView.text.toString())
            assertEquals("", settings.apiSecretTextView.text.toString())

            settings.apiTokenTextView.setText("new-key")
            settings.apiSecretTextView.setText("new-secret")

            // Any leftover scheduled work from the unlink must not revert the edited pair.
            io.triggerActions()
            assertEquals(readsBeforeUnlink + 1, host.credentialReads)
            assertEquals("new-key", settings.apiTokenTextView.text.toString())
            assertEquals("new-secret", settings.apiSecretTextView.text.toString())

            val saveIo = TestScheduler()
            RxJavaPlugins.setIoSchedulerHandler { saveIo }
            settings.saveButton.performClick()
            saveIo.triggerActions()

            val saved = testAPITokenPreference(host).read()
            assertEquals("new-key", saved.key)
            assertEquals("new-secret", saved.secret)
        }
    }

    @Suppress("DEPRECATION")
    private fun assertCredentialsOmitted(settings: SettingsViewBinding, activityState: Bundle, flowState: State) {
        val hierarchy = activityState.getBundle("android:viewHierarchyState")
            ?.getSparseParcelableArray<Parcelable>("android:views")
        assertNotNull(hierarchy?.get(R.id.saveButton))
        assertNull(hierarchy?.get(R.id.apiTokenTextView))
        assertNull(hierarchy?.get(R.id.apiSecretTextView))

        val probe = LinearLayout(settings.root.context).apply { id = settings.root.id }
        val key = EditText(probe.context).apply { id = R.id.apiTokenTextView }
        val secret = EditText(probe.context).apply { id = R.id.apiSecretTextView }
        probe.addView(key)
        probe.addView(secret)
        flowState.save(settings.root)
        flowState.restore(probe)
        assertEquals("", key.text.toString())
        assertEquals("", secret.text.toString())
    }

    private fun SettingsViewBinding.applyCredentials(key: String) {
        apiTokenTextView.setText(key)
        apiSecretTextView.setText("new-secret")
        saveButton.performClick()
    }

    class SettingsHost : Activity() {
        var applyRequests = 0
            private set
        var credentialReads = 0
            private set
        var notificationPermissionRequests = 0
            private set
        var startLinked = true
        var failNextApply = false

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val preferences = super.getSharedPreferences(name, mode)
            if (name != "api_token") return preferences
            return object : SharedPreferences by preferences {
                override fun getAll(): MutableMap<String, *> {
                    credentialReads++
                    return preferences.all
                }
            }
        }

        private val scope by lazy {
            MortarScope.buildRootScope()
                .withService(BundleServiceRunner.SERVICE_NAME, BundleServiceRunner())
                .build("settings_test")
        }
        val subscriptionsReady = Variable(false)
        var beforeValidationResponse: () -> Unit = {}

        private val preference by lazy {
            testAPITokenPreference(this).apply {
                if (startLinked) save(APICredentials("stored-key", "stored-secret"))
            }
        }
        private val di by lazy {
            val presenter = createPresenter()
            DI { bindInstance { presenter } }
        }

        fun createPresenter(): SettingsPresenter {
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                applyRequests++
                val failed = failNextApply
                failNextApply = false
                beforeValidationResponse()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (failed) 401 else 200)
                    .message("Test response")
                    .body("[]".toResponseBody())
                    .build()
            }.build()
            val monitoring = Variable(false)
            return SettingsPresenter(
                APIClient(Gson(), preference, transport),
                preference,
                accountPreference = CryptoCfdAccountPreference(this),
                requestNotificationPermission = { notificationPermissionRequests++ },
                monitoring = monitoring,
                subscriptionsReady = subscriptionsReady,
                toggleMonitoring = { monitoring.value = !monitoring.value }
            )
        }

        override fun getSystemService(name: String): Any? =
            if (scope.hasService(name)) scope.getService(name) else super.getSystemService(name)

        fun openSettings(): SettingsViewBinding = SettingsViewBinding.inflate(layoutInflater).also {
            it.root.inject(di)
            setContentView(it.root)
        }
    }
}
