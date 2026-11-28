package com.unhappychoice.droidflyer.presentation.presenter

import android.view.View
import com.google.android.material.snackbar.Snackbar
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.extension.Variable
import com.unhappychoice.droidflyer.extension.subscribeNext
import com.unhappychoice.droidflyer.extension.subscribeOnIoObserveOnUI
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.APIClient
import com.unhappychoice.droidflyer.infrastructure.preference.APICredentials
import com.unhappychoice.droidflyer.infrastructure.preference.APITokenPreference
import com.unhappychoice.droidflyer.infrastructure.preference.CryptoCfdAccountPreference
import com.unhappychoice.droidflyer.presentation.view.SettingsView
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.kotlin.addTo
import io.reactivex.rxjava3.subjects.CompletableSubject
import mortar.ViewPresenter
import retrofit2.HttpException

class SettingsPresenter internal constructor(
    private val api: APIClient,
    private val preference: APITokenPreference,
    internal val accountPreference: CryptoCfdAccountPreference,
    internal val requestNotificationPermission: () -> Unit = {},
    internal val monitoring: Variable<Boolean> = Variable(false),
    internal val subscriptionsReady: Variable<Boolean> = Variable(false),
    internal val toggleMonitoring: () -> Unit = {}
) : ViewPresenter<SettingsView>() {
    val key: Variable<String> = Variable("")
    val secret: Variable<String> = Variable("")
    internal val accountLinked = Variable(false)
    private val bag = CompositeDisposable()
    private var pendingSave: CompletableSubject? = null

    fun loadCredentials(onLoaded: () -> Unit = {}): Disposable =
        (pendingSave ?: Completable.complete())
            .andThen(Observable.fromCallable(preference::read).subscribeOnIoObserveOnUI())
            .subscribeNext { credentials ->
                key.value = credentials.key
                secret.value = credentials.secret
                accountLinked.value = credentials.isConfigured
                onLoaded()
            }

    override fun onExitScope() {
        bag.dispose()
        super.onExitScope()
    }

    fun save() {
        if (pendingSave != null) return
        bag.clear()
        val snackbarAnchor = view.rootView.findViewById<View>(android.R.id.content) ?: view
        val wasLinked = accountLinked.value
        val completion = CompletableSubject.create()
        pendingSave = completion
        saveCredentials()
            .doFinally {
                pendingSave = null
                completion.onComplete()
            }
            .subscribe(
                {
                    Snackbar.make(snackbarAnchor, R.string.api_key_saved, Snackbar.LENGTH_SHORT).show()
                    if (!wasLinked && accountLinked.value) requestNotificationPermission()
                },
                { error ->
                    Snackbar.make(snackbarAnchor, credentialSaveErrorMessage(error), Snackbar.LENGTH_LONG).show()
                }
            )
            .addTo(bag)
    }

    fun unlink(onLoaded: () -> Unit = {}): Boolean {
        bag.clear()
        val cleared = preference.clear()
        accountLinked.value = false
        loadCredentials(onLoaded).addTo(bag)
        return cleared
    }

    internal fun saveCredentials(): Observable<List<Map<String, Any>>> {
        val submitted = APICredentials(key.value, secret.value)
        val generation = preference.credentialsGeneration
        return validateCredentials(submitted, generation)
            .filter { generation == preference.credentialsGeneration }
            .map { balance -> balance to preference.saveIfChanged(submitted, generation) }
            .subscribeOnIoObserveOnUI()
            // A successful save bumps the generation itself, so expect generation + 1 in that case.
            .filter { (_, changed) -> preference.credentialsGeneration == generation + if (changed) 1 else 0 }
            .map { (balance, _) ->
                accountLinked.value = submitted.isConfigured
                balance
            }
    }

    private fun validateCredentials(
        credentials: APICredentials,
        generation: Long
    ): Observable<List<Map<String, Any>>> =
        api.client(credentials, generation).getBalance().onErrorResumeNext { error: Throwable ->
            Observable.error(CredentialValidationFailure(error))
        }
}

internal fun credentialSaveErrorMessage(error: Throwable): Int = when {
    error !is CredentialValidationFailure -> R.string.api_key_not_saved
    (error.cause as? HttpException)?.code() in listOf(401, 403) -> R.string.api_key_rejected
    else -> R.string.api_key_validation_failed
}

private class CredentialValidationFailure(cause: Throwable) : RuntimeException(cause)
