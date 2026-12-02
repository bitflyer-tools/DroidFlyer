package com.unhappychoice.droidflyer.presentation.view

import android.content.Context
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import com.google.android.material.snackbar.Snackbar
import com.unhappychoice.droidflyer.R
import com.unhappychoice.droidflyer.domain.service.CryptoCfdOrderSize
import com.unhappychoice.droidflyer.domain.service.CurrentStatusService
import com.unhappychoice.droidflyer.domain.service.StopOrderService
import com.unhappychoice.droidflyer.domain.service.StopSubmissionState
import com.unhappychoice.droidflyer.extension.subscribeNext
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.StopOrderRequest
import com.unhappychoice.droidflyer.infrastructure.bitflyer.http.request.StopSide
import com.unhappychoice.droidflyer.presentation.presenter.StopOrderPresenter
import com.unhappychoice.droidflyer.presentation.style.DefaultStyle
import com.unhappychoice.droidflyer.presentation.view.core.BaseView
import com.unhappychoice.droidflyer.presentation.view.core.showTradingConfirmation
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.kotlin.addTo
import org.kodein.di.instance

class StopOrderView(context: Context) : BaseView(context, null) {
    private val presenter: StopOrderPresenter by instance()
    private val status: CurrentStatusService by instance()
    private val stops get() = status.privateState.stopOrders
    private val quantity = EditText(context).apply {
        setHint(R.string.stop_quantity)
        setTextColor(DefaultStyle.accentColor)
        setHintTextColor(DefaultStyle.darkerAccentColor)
    }
    private val quantitySymbols = quantity.configureDecimalAmountInput()
    private val price = EditText(context).apply {
        setHint(R.string.stop_trigger_price)
        setTextColor(DefaultStyle.accentColor)
        setHintTextColor(DefaultStyle.darkerAccentColor)
        inputType = InputType.TYPE_CLASS_NUMBER
    }
    private val buy = RadioButton(context).apply {
        id = generateViewId()
        setText(R.string.buy)
        setTextColor(DefaultStyle.accentColor)
    }
    private val sell = RadioButton(context).apply {
        id = generateViewId()
        setText(R.string.sell)
        setTextColor(DefaultStyle.accentColor)
    }
    private val sides = RadioGroup(context).apply {
        orientation = HORIZONTAL
        addView(buy)
        addView(sell)
    }
    private val review = Button(context).apply {
        setText(R.string.stop_review)
        setOnClickListener { reviewOrder() }
    }
    private val submissionStatus = TextView(context).apply {
        setTextColor(DefaultStyle.accentColor)
        isVisible = false
    }
    private val recoverSubmission = Button(context).apply {
        setText(R.string.stop_submit_recovery)
        setOnClickListener { reviewSubmissionRecovery() }
        isVisible = false
    }
    private var dialog: AlertDialog? = null

    init {
        orientation = VERTICAL
        val form = LinearLayout(context).apply {
            orientation = VERTICAL
            val padding = resources.getDimensionPixelSize(R.dimen.horizontal_margin)
            setPadding(padding, padding, padding, padding)
            addView(sides)
            addView(quantity)
            addView(price)
            addView(review)
            addView(submissionStatus)
            addView(recoverSubmission)
        }
        addView(
            ScrollView(context).apply { addView(form) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Observable.combineLatest(stops.submissionState.asObservable(), stops.submitting.asObservable(), ::Pair)
            .subscribeNext { (state, busy) ->
                val message = state.statusMessage() ?: R.string.stop_submit_in_progress.takeIf { busy }
                review.isEnabled = state == StopSubmissionState.IDLE && !busy
                submissionStatus.isVisible = message != null
                message?.let(submissionStatus::setText)
                recoverSubmission.isVisible = state == StopSubmissionState.RECOVERY_REQUIRED
                recoverSubmission.isEnabled = !busy
            }.addTo(bag)
    }

    override fun onDetachedFromWindow() {
        dialog?.dismiss()
        dialog = null
        super.onDetachedFromWindow()
    }

    private fun reviewOrder() {
        if (!stops.orderEventsReady) return showOrderEventsHelp()

        val side = when (sides.checkedRadioButtonId) {
            buy.id -> StopSide.BUY
            sell.id -> StopSide.SELL
            else -> return showMessage(context.getString(R.string.stop_choose_side))
        }
        val normalizedQuantity = quantity.text.normalizeDecimalAmount(quantitySymbols)
            ?: return showMessage(context.getString(R.string.stop_invalid_input))
        val order = StopOrderRequest.fromInput(side, normalizedQuantity, price.text.toString())
            ?: return showMessage(context.getString(R.string.stop_invalid_input))
        orderSizeError(order)?.let { return showMessage(it) }
        val sideLabel = context.getString(if (side == StopSide.BUY) R.string.buy else R.string.sell)
        val summary = context.getString(R.string.stop_review_summary, sideLabel, order.size.toPlainString(), order.triggerPrice)
        val confirmation = stops.confirmation(order)
        dialog = AlertDialog.Builder(context, R.style.DialogStyle)
            .setTitle(R.string.stop_review)
            .setMessage(summary)
            .setPositiveButton(R.string.stop_submit) { _, _ -> submit(confirmation) }
            .setNegativeButton(R.string.cancel, null)
            .showTradingConfirmation()
    }

    private fun orderSizeError(order: StopOrderRequest): String? {
        val maximum = stops.maximumOrderSize
        return when {
            !CryptoCfdOrderSize.meetsMinimum(order.size) ->
                context.getString(R.string.minimum_order_size, CryptoCfdOrderSize.MINIMUM.toString())
            !CryptoCfdOrderSize.isValid(order.size, maximum) ->
                context.getString(R.string.maximum_order_size, maximum.toInt())
            else -> null
        }
    }

    private fun submit(confirmation: StopOrderService.Confirmation) {
        orderSizeError(confirmation.order)?.let { return showMessage(it) }
        val started = stops.submit(confirmation) { result ->
            presenter.showSubmissionResult(result)
            if (result.isSuccess && isAttachedToWindow) {
                quantity.text.clear()
                price.text.clear()
                sides.clearCheck()
            }
            if (result.exceptionOrNull() is StopOrderService.ReservationFailed) {
                val message = stops.submissionState.value.statusMessage() ?: R.string.stop_review_again
                showMessage(context.getString(message))
            }
        }
        if (!started) {
            val message = stops.submissionState.value.statusMessage()
            when {
                message != null -> showMessage(context.getString(message))
                stops.orderEventsReady -> showMessage(context.getString(R.string.stop_review_again))
                else -> showOrderEventsHelp()
            }
        }
    }

    private fun StopSubmissionState.statusMessage(): Int? = when (this) {
        StopSubmissionState.IDLE -> null
        StopSubmissionState.IN_FLIGHT -> R.string.stop_submit_in_progress
        StopSubmissionState.RECOVERY_REQUIRED -> R.string.stop_submit_reconciling
    }

    private fun reviewSubmissionRecovery() {
        val confirmRecovery = stops.confirmSubmissionRecovery() ?: return
        dialog = AlertDialog.Builder(context, R.style.DialogStyle)
            .setTitle(R.string.stop_submit_recovery)
            .setMessage(R.string.stop_submit_recovery_warning)
            .setPositiveButton(R.string.stop_submit_recovery_confirm) { _, _ ->
                if (!confirmRecovery()) showMessage(context.getString(R.string.stop_submit_recovery_unavailable))
            }
            .setNegativeButton(R.string.cancel, null)
            .showTradingConfirmation()
    }

    private fun showOrderEventsHelp() {
        dialog = AlertDialog.Builder(context, R.style.DialogStyle)
            .setTitle(R.string.stop_order_events_unavailable)
            .setMessage(R.string.stop_order_events_setup)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showMessage(message: String) {
        if (isAttachedToWindow) Snackbar.make(this, message, Snackbar.LENGTH_LONG).show()
    }
}
