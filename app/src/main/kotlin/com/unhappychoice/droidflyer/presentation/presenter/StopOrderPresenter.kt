package com.unhappychoice.droidflyer.presentation.presenter

import android.content.res.Resources
import com.google.android.material.snackbar.Snackbar
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.domain.service.StopOrderService

internal class StopOrderPresenter(
    private val resources: Resources,
    private val showSnackbar: (String, Int) -> Unit
) {
    fun showSubmissionResult(result: Result<String>) {
        result.onSuccess {
            showSnackbar(resources.getString(R.string.stop_accepted, it), Snackbar.LENGTH_LONG)
        }.onFailure {
            if (it is StopOrderService.SubmissionRejected) {
                showSnackbar(resources.getString(R.string.stop_submit_rejected), Snackbar.LENGTH_LONG)
            }
        }
    }
}
